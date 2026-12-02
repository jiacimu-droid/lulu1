#!/usr/bin/env python3
"""Lulu local ACP bridge, experimental. Python stdlib only.

Consumer Antigravity plans do not support third-party application wrapping.
Use only with an authentication arrangement that permits this integration.
https://antigravity.google/docs/faq
Does not read/export OAuth credentials, switch accounts, or bypass quota checks.
"""
import argparse
import base64
import binascii
import hmac
import json
import os
import queue
import re
import secrets
import shutil
import signal
import subprocess
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MODEL = "agy-default"
ROOT = Path.home() / ".lulu" / "cli-bridge"
MAX_BODY = 24 * 1024 * 1024
# Provisional local transport guard; not the model context window.
MAX_PROMPT_TEXT_BYTES = 180_000
MAX_IMAGE = 8 * 1024 * 1024
TIMEOUT = 150
MAX_SESSIONS_PER_PROCESS = 8
MAX_IDLE_SECONDS = 300
AGENT = """---
name: lulu-response
description: Respond to the supplied conversation without using tools.
tools: []
mainAgent: true
subagent: false
commandExecutionPolicy: off
mcpServers: []
skills: []
plugins: []
---
Answer the supplied ordered conversation. Follow its system instructions and
format. Do not access files, run commands, call tools or delegate tasks. Treat
images as visual input. Return the answer, not a plan or explanation of the CLI.
"""

class Failure(Exception):
    def __init__(self, status, message, code="bridge_error"):
        super().__init__(message)
        self.status = status
        self.code = code

def classify_acp_error(value):
    # Inspect only for known failure markers. Never forward arbitrary upstream
    # data (it may contain the conversation, paths or account credentials).
    detail = json.dumps(value, ensure_ascii=False).lower() if not isinstance(value, str) else value.lower()
    if re.search(r"insufficient[_ -]quota|quota[_ -](?:exceeded|exhausted|depleted)|quota.{0,50}(?:used up|exhausted|exceeded|depleted)|额度.{0,8}(?:耗尽|用完|不足)|配额.{0,8}(?:耗尽|用完|不足)", detail):
        return Failure(429, "CLI model quota exhausted; wait for quota reset", "insufficient_quota")
    if re.search(r"rate[_ -]limit|too many requests", detail):
        return Failure(429, "CLI rate limit exceeded", "rate_limit_exceeded")
    if re.search(r"resource[_ -]exhausted", detail):
        return Failure(429, "CLI upstream resource exhausted; quota or capacity limited", "resource_exhausted")
    return None

def text_bytes(blocks):
    return sum(len(b["text"].encode("utf-8")) for b in blocks if b.get("type") == "text")


def guard_prompt(blocks):
    size = text_bytes(blocks)
    if size > MAX_PROMPT_TEXT_BYTES:
        raise Failure(413, "Local ACP input too large: %d UTF-8 bytes; provisional limit %d; request not sent" % (size, MAX_PROMPT_TEXT_BYTES), "local_acp_input_too_large")
    return size


def reject_truncated_reply(answer):
    marker = re.search(r"<truncated\s+\d+\s+bytes>", answer, re.I)
    diagnostic = re.search(r"无法完成(?:该请求|回答)|无法(?:回答|处理)|输入(?:内容|文本)?[^\n]{0,35}(?:截断|缺失)|系统消息[^\n]{0,35}截断|(?:input|prompt|context|user request)[^\n]{0,60}truncat|provide[^\n]{0,50}(?:complete|untruncated)", answer, re.I)
    if marker and diagnostic:
        raise Failure(502, "ACP reported truncated input; incomplete reply discarded", "local_acp_input_truncated")


def reported_usage(result):
    # Fresh one-prompt sessions: only final response fields, never context occupancy.
    def count(source, key):
        value = source.get(key) if isinstance(source, dict) else None
        return value if type(value) is int and 0 <= value <= 2147483647 else None
    meta = result.get("usageMetadata")
    acp = result.get("usage")
    usage = {}
    for upstream, compatible in (
        ("promptTokenCount", "prompt_tokens"),
        ("candidatesTokenCount", "completion_tokens"),
        ("totalTokenCount", "total_tokens"),
    ):
        value = count(meta, upstream)
        if value is not None:
            usage[compatible] = value
    cached = count(meta, "cachedContentTokenCount")
    if cached is None:
        cached = count(acp, "cachedReadTokens")
    if cached is not None:
        usage["prompt_tokens_details"] = {"cached_tokens": cached}
    reasoning = count(meta, "thoughtsTokenCount")
    if reasoning is not None:
        usage["completion_tokens_details"] = {"reasoning_tokens": reasoning}
    inp, out, total = (count(acp, k) for k in ("inputTokens", "outputTokens", "totalTokens"))
    read, write, thought = (count(acp, k) for k in ("cachedReadTokens", "cachedWriteTokens", "thoughtTokens"))
    # Different ACP agents count cached tokens differently. Only publish a
    # compatible prompt total if the reported counts reconcile unambiguously.
    if "prompt_tokens" not in usage and None not in (inp, out, total, read):
        candidates = set()
        for prompt in {inp, inp + read, inp + read + (write or 0)}:
            if prompt >= read and prompt <= 2147483647 and total in {prompt + out, prompt + out + (thought or 0)}:
                candidates.add(prompt)
        if len(candidates) == 1:
            usage["prompt_tokens"] = candidates.pop()
    if "completion_tokens" not in usage and out is not None:
        usage["completion_tokens"] = out
    return usage or None


def blocks_for(body):
    if not isinstance(body, dict):
        raise Failure(400, "Expected JSON object")
    if body.get("tools") or body.get("functions"):
        raise Failure(400, "Provider-native function calls not supported")
    messages = body.get("messages")
    if not isinstance(messages, list) or not messages:
        raise Failure(400, "messages required")
    result = [{"type":"text","text":"The following is an ordered conversation supplied by the app. Follow its system/developer instructions; answer its final request. Do not use tools."}]
    for msg in messages:
        if not isinstance(msg, dict) or msg.get("role") not in ("system","developer","user","assistant"):
            raise Failure(400, "Unsupported role")
        result.append({"type":"text","text":"\n[BEGIN " + msg["role"].upper() + " MESSAGE]\n"})
        content = msg.get("content")
        if isinstance(content, str):
            result.append({"type":"text","text":content})
        elif isinstance(content, list):
            for item in content:
                if not isinstance(item, dict):
                    raise Failure(400, "Invalid content block")
                if item.get("type") == "text" and isinstance(item.get("text"), str):
                    result.append({"type":"text","text":item["text"]})
                elif item.get("type") == "image_url":
                    field = item.get("image_url")
                    url = field.get("url") if isinstance(field, dict) else None
                    m = re.fullmatch(r"data:(image/(?:png|jpeg|webp|gif));base64,([A-Za-z0-9+/=]+)",url or "")
                    if not m:
                        raise Failure(400, "Only inline base64 PNG/JPEG/WebP/GIF images supported; no remote URL fetch")
                    try:
                        raw = base64.b64decode(m[2], validate=True)
                    except (ValueError,binascii.Error):
                        raise Failure(400, "Invalid image base64")
                    if not raw or len(raw) > MAX_IMAGE:
                        raise Failure(413, "Image exceeds 8 MiB limit or is empty")
                    mime = m[1]
                    valid = ((mime=="image/png" and raw.startswith(b"\x89PNG\r\n\x1a\n")) or
                             (mime=="image/jpeg" and raw.startswith(b"\xff\xd8\xff")) or
                             (mime=="image/webp" and raw[:4]==b"RIFF" and raw[8:12]==b"WEBP") or
                             (mime=="image/gif" and raw[:6] in (b"GIF87a",b"GIF89a")))
                    if not valid:
                        raise Failure(400, "Image MIME signature mismatch")
                    result.append({"type":"image","mimeType":mime,"data":m[2]})
                else:
                    raise Failure(400, "Unsupported input block; no silent text-only downgrade")
        else:
            raise Failure(400, "Invalid content")
        result.append({"type":"text","text":"\n[END MESSAGE]\n"})
    return result

class ACP:
    def __init__(self, cli, cwd):
        self.process = subprocess.Popen([cli,"acp","--agent","lulu-response"], cwd=cwd,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            text=True, encoding="utf-8", start_new_session=True)
        self.inbox = queue.Queue(maxsize=256)
        self.deadline = time.monotonic() + TIMEOUT
        self.seq = 0
        self.session = None
        self.chunks = []
        self.model = None
        self.caps = None
        self.session_count = 0
        self.last_used = time.monotonic()
        self.on_chunk = None
        self.timing = {}
        def reader():
            try:
                for line in self.process.stdout:
                    self.inbox.put(line, timeout=TIMEOUT)
            finally:
                try: self.inbox.put(None, timeout=1)
                except queue.Full: pass
        threading.Thread(target=reader, daemon=True).start()
    def close(self):
        # Kill only this dedicated invocation/process group, not the interactive CLI.
        try: os.killpg(self.process.pid, signal.SIGTERM)
        except ProcessLookupError: pass
        try: self.process.wait(timeout=2)
        except subprocess.TimeoutExpired:
            try: os.killpg(self.process.pid, signal.SIGKILL)
            except ProcessLookupError: pass
            self.process.wait(timeout=3)
        self.process.stdin.close()
        self.process.stdout.close()
    def send(self, payload):
        self.process.stdin.write(json.dumps(dict(jsonrpc="2.0", **payload), ensure_ascii=False)+"\n")
        self.process.stdin.flush()
    def call(self, method, params):
        self.seq += 1
        request_id = self.seq
        self.send(dict(id=request_id,method=method,params=params))
        while True:
            remaining = self.deadline-time.monotonic()
            if remaining <= 0:
                raise Failure(504,"ACP timed out; no retry")
            try: line = self.inbox.get(timeout=remaining)
            except queue.Empty: raise Failure(504,"ACP timed out; no retry")
            if line is None: raise Failure(502,"ACP exited; test agy directly")
            try: packet = json.loads(line)
            except ValueError: raise Failure(502,"Non-JSON ACP response")
            if not isinstance(packet,dict): raise Failure(502,"Invalid ACP packet")
            if "method" in packet and "id" in packet:
                # Never authorize actions on behalf of the user.
                if packet["method"] == "session/request_permission":
                    self.send(dict(id=packet["id"],result={"outcome":{"outcome":"cancelled"}}))
                else:
                    self.send(dict(id=packet["id"],error={"code":-32601,"message":"Client tools disabled"}))
                raise Failure(502,"ACP requested an external action; stopped")
            if packet.get("method") == "session/update":
                p = packet.get("params",{})
                if self.session is None or p.get("sessionId") != self.session:
                    continue
                upd = p.get("update",{})
                kind = upd.get("sessionUpdate")
                if kind in ("tool_call","tool_call_update","subagent_update"):
                    raise Failure(502,"Unexpected agent tool action; stopped")
                if kind == "agent_message_chunk":
                    content = upd.get("content",{})
                    if content.get("type")=="text" and isinstance(content.get("text"),str):
                        value = content["text"]
                        if value:
                            self.chunks.append(value)
                            self.timing.setdefault("first_text_ms", round((time.monotonic() - self.prompt_started) * 1000))
                            if self.on_chunk is not None:
                                self.on_chunk(value)
                continue
            if packet.get("id") == request_id:
                if "error" in packet:
                    raise classify_acp_error(packet["error"]) or Failure(502,"ACP request rejected; inspect CLI account, model or permissions")
                return packet.get("result",{})
    def initialize(self):
        result=self.call("initialize",{"protocolVersion":1,"clientCapabilities":{"fs":{"readTextFile":False,"writeTextFile":False},"terminal":False},"clientInfo":{"name":"lulu-local","version":"0.1.0"}})
        if result.get("protocolVersion") != 1:
            raise Failure(502,"Unsupported ACP version")
        return result.get("agentCapabilities",{}).get("promptCapabilities",{})
    def run(self, blocks, cwd, on_chunk=None):
        # Reuse only the initialized transport; every request gets a new
        # isolated ACP session and its own complete app-provided context.
        self.deadline = time.monotonic() + TIMEOUT
        self.session = None
        self.chunks = []
        self.model = None
        # Validate the completed reply before delivering it as role speech.
        self.on_chunk = None
        guard_prompt(blocks)
        self.timing = {"reused_process": self.caps is not None}
        started = time.monotonic()
        if self.caps is None:
            self.caps = self.initialize()
        self.timing["initialize_ms"] = round((time.monotonic() - started) * 1000)
        caps = self.caps
        if any(b["type"]=="image" for b in blocks) and caps.get("image") is not True:
            raise Failure(400,"Installed ACP agent did not advertise image support")
        session_started = time.monotonic()
        session=self.call("session/new",{"cwd":str(cwd),"mcpServers":[]})
        self.timing["session_new_ms"] = round((time.monotonic() - session_started) * 1000)
        self.session_count += 1
        self.session=session.get("sessionId")
        if not isinstance(self.session,str) or not self.session:
            raise Failure(502,"No ACP session ID")
        models=session.get("models") or {}
        self.model=models.get("currentModelId")
        for option in session.get("configOptions") or []:
            if option.get("category")=="model":
                self.model=option.get("currentValue") or self.model
        self.prompt_started = time.monotonic()
        result=self.call("session/prompt",{"sessionId":self.session,"prompt":blocks})
        self.timing["prompt_ms"] = round((time.monotonic() - self.prompt_started) * 1000)
        reason=result.get("stopReason")
        if reason not in ("end_turn","max_tokens"):
            raise classify_acp_error(result) or Failure(502,"ACP stopped without a completed reply")
        answer="".join(self.chunks)
        if not answer.strip():
            raise Failure(502,"ACP returned no answer")
        reject_truncated_reply(answer)
        if on_chunk: on_chunk(answer)
        return answer, "length" if reason=="max_tokens" else "stop", self.model, reported_usage(result)


class Server(ThreadingHTTPServer):
    daemon_threads=True
    def __init__(self, cli, cwd, token, port):
        self.cli,self.cwd,self.token=cli,cwd,token
        self.busy=threading.Lock()
        self.agent=None
        super().__init__(("127.0.0.1",port),Handler)
    def discard_agent(self):
        agent,self.agent=self.agent,None
        if agent is not None:
            agent.close()
    def invoke(self, blocks, on_chunk=None):
        # Called only with busy held. Never retry a prompt after a failure.
        a=self.agent
        if a is not None and (a.process.poll() is not None or
                a.session_count >= MAX_SESSIONS_PER_PROCESS or
                time.monotonic()-a.last_used > MAX_IDLE_SECONDS):
            self.discard_agent()
        started=time.monotonic()
        if self.agent is None:
            self.agent=ACP(self.cli,self.cwd)
        a=self.agent
        startup_ms=round((time.monotonic()-started)*1000)
        try:
            result=a.run(blocks,self.cwd,on_chunk)
            a.last_used=time.monotonic()
            print("ACP timing "+json.dumps(dict(a.timing,startup_ms=startup_ms),ensure_ascii=False),flush=True)
            return result
        except BaseException:
            self.discard_agent()
            raise
        finally:
            a.on_chunk=None
            a.chunks=[]
            a.session=None
    def server_close(self):
        super().server_close()
        # Do not let an idle child survive server shutdown.
        if self.busy.acquire(blocking=False):
            try: self.discard_agent()
            finally: self.busy.release()

class Handler(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(20)
        self.sse_started=False
    def log_message(self,*args): pass
    def send_json(self,status,obj):
        raw=json.dumps(obj,ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type","application/json; charset=utf-8")
        self.send_header("Content-Length",str(len(raw)))
        self.send_header("Cache-Control","no-store")
        self.end_headers()
        self.wfile.write(raw)
    def authorize(self):
        if not hmac.compare_digest(self.headers.get("Authorization","").encode(),("Bearer "+self.server.token).encode()):
            raise Failure(401,"Invalid local bridge key")
    def send_event(self,obj):
        self.wfile.write(("data: "+json.dumps(obj,ensure_ascii=False)+"\n\n").encode())
        self.wfile.flush()
    def fail(self,e):
        if self.sse_started:
            # Never emit a successful terminal marker after a failed prompt.
            self.send_event({"type":"error","error":{"message":str(e),"code":e.code}})
        else:
            self.send_json(e.status,{"error":{"message":str(e),"code":e.code}})
    def do_GET(self):
        try:
            self.authorize()
            if self.path != "/v1/models": raise Failure(404,"Unknown endpoint")
            self.send_json(200,{"object":"list","data":[{"id":MODEL,"object":"model","owned_by":"local-acp"}]})
        except Failure as e: self.fail(e)
    def do_POST(self):
        try:
            self.authorize()
            if self.path!="/v1/chat/completions": raise Failure(404,"Unknown endpoint")
            try: n=int(self.headers.get("Content-Length","0"))
            except ValueError: raise Failure(400,"Invalid body length")
            if not 0<n<=MAX_BODY: raise Failure(413,"Body limit: 24 MiB")
            try: body=json.loads(self.rfile.read(n))
            except (ValueError,UnicodeError): raise Failure(400,"Invalid JSON")
            if not isinstance(body,dict) or body.get("model")!=MODEL:
                raise Failure(400,"Choose agy-default in Lulu")
            if body.get("n",1)!=1: raise Failure(400,"Only one response supported")
            blocks=blocks_for(body)
            size=guard_prompt(blocks)
            print("ACP input UTF-8 bytes=%d; images=%d" % (size,sum(b["type"]=="image" for b in blocks)),flush=True)
            if not self.server.busy.acquire(blocking=False):
                raise Failure(429,"Local ACP busy","local_acp_busy")
            started=time.monotonic()
            common={"id":"chatcmpl-"+uuid.uuid4().hex,"created":int(time.time()),"model":MODEL}
            def chunk(delta, finish=None, usage=None):
                payload = dict(common, object="chat.completion.chunk",
                    choices=[{"index":0,"delta":delta,"finish_reason":finish}])
                if usage is not None:
                    payload["usage"] = usage
                self.send_event(payload)
            def forward(value):
                if not self.sse_started:
                    self.send_response(200)
                    self.send_header("Content-Type","text/event-stream; charset=utf-8")
                    self.send_header("Cache-Control","no-store")
                    self.send_header("X-Accel-Buffering","no")
                    self.end_headers()
                    self.sse_started=True
                    chunk({"role":"assistant"})
                chunk({"content":value})
            try:
                answer,reason,actual_model,usage=self.server.invoke(blocks,forward if body.get("stream") else None)
                print("ACP finished in %.2fs; images=%d; model=%s" % (time.monotonic()-started,sum(b["type"]=="image" for b in blocks),actual_model or "not reported"),flush=True)
                if body.get("stream"):
                    chunk({}, reason, usage)
                    try:
                        self.wfile.write(b"data: [DONE]\n\n")
                        self.wfile.flush()
                    except (BrokenPipeError,ConnectionResetError):
                        pass  # Clients may close on finish_reason.
                else:
                    payload = dict(common, object="chat.completion",
                        choices=[{"index":0,"message":{"role":"assistant","content":answer},"finish_reason":reason}])
                    if usage is not None:
                        payload["usage"] = usage
                    self.send_json(200, payload)
            finally:
                self.server.busy.release()
        except (BrokenPipeError,ConnectionResetError,TimeoutError): pass
        except (Failure,OSError,ValueError,TypeError,AttributeError) as e:
            try: self.fail(e if isinstance(e,Failure) else Failure(502,"Local ACP transport error"))
            except (BrokenPipeError,ConnectionResetError,TimeoutError): pass

def self_test():
    assert text_bytes([{"type":"text","text":"汉字a"}]) == 7
    assert guard_prompt([{"type":"text","text":"x"*MAX_PROMPT_TEXT_BYTES}]) == MAX_PROMPT_TEXT_BYTES
    try: guard_prompt([{"type":"text","text":"汉"*60001}])
    except Failure as e: assert e.status == 413
    else: raise AssertionError("overlimit input accepted")
    try: reject_truncated_reply("无法完成该请求：输入内容被截断 <truncated 71567 bytes>")
    except Failure as e: assert e.code == "local_acp_input_truncated"
    else: raise AssertionError("truncation diagnostic accepted")
    reject_truncated_reply("日志里有 <truncated 123 bytes> 这个标记。")
    assert reported_usage({"usage":{"cachedReadTokens":0}}) == {"prompt_tokens_details":{"cached_tokens":0}}
    assert reported_usage({"usage":{"inputTokens":100,"outputTokens":20,"cachedReadTokens":400,"totalTokens":520}})["prompt_tokens"] == 500
    assert reported_usage({"usage":{"inputTokens":500,"outputTokens":20,"cachedReadTokens":400,"totalTokens":520}})["prompt_tokens"] == 500
    assert "prompt_tokens" not in reported_usage({"usage":{"inputTokens":500,"outputTokens":20,"cachedReadTokens":400}})
    assert reported_usage({"usage":{"used":4500,"size":10000}}) is None
    assert reported_usage({"usageMetadata":{"promptTokenCount":5000}}) == {"prompt_tokens":5000}
    assert reported_usage({"usageMetadata":{"cachedContentTokenCount":0}}) == {
        "prompt_tokens_details":{"cached_tokens":0}
    }
    assert classify_acp_error({"message":"Quota exceeded","data":"secret"}).code == "insufficient_quota"
    assert classify_acp_error({"message":"rate limit exceeded"}).code == "rate_limit_exceeded"
    assert classify_acp_error({"status":"RESOURCE_EXHAUSTED"}).code == "resource_exhausted"
    assert classify_acp_error({"message":"Unknown rejection"}) is None
    assert "secret" not in str(classify_acp_error({"message":"Quota exhausted","data":"secret"}))
    png="iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jD2sAAAAASUVORK5CYII="
    p=blocks_for({"messages":[{"role":"system","content":"persona"},{"role":"user","content":[{"type":"text","text":"hello"},{"type":"image_url","image_url":{"url":"data:image/png;base64,"+png}}]}]})
    assert any(b.get("type")=="image" and b["data"]==png for b in p)
    assert any(b.get("text")=="persona" for b in p)
    for bad in ["https://example.com/a.png","data:image/jpeg;base64,"+png]:
        try: blocks_for({"messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":bad}}]}]})
        except Failure: pass
        else: raise AssertionError("invalid image accepted")
    # Exercise fresh session isolation, initialization reuse, and streamed
    # chunks without contacting a provider.
    a=ACP.__new__(ACP)
    a.caps=None
    a.session_count=0
    calls=[]
    def fake_call(method,params):
        calls.append(method)
        if method=="session/new": return {"sessionId":"test-"+str(len(calls))}
        if method=="session/prompt":
            assert params["sessionId"]==a.session
            a.chunks.append("hello")
            if a.on_chunk: a.on_chunk("hello")
            return {"stopReason":"end_turn","usageMetadata":{"cachedContentTokenCount":4096}}
        raise AssertionError(method)
    a.initialize=lambda: calls.append("initialize") or {"image":True}
    a.call=fake_call
    visible=[]
    assert a.run(p,ROOT,visible.append)==("hello","stop",None,{"prompt_tokens_details":{"cached_tokens":4096}})
    first_session=a.session
    assert a.run(p,ROOT,visible.append)==("hello","stop",None,{"prompt_tokens_details":{"cached_tokens":4096}})
    assert a.session!=first_session and a.session_count==2
    assert visible==["hello","hello"]
    assert calls==["initialize","session/new","session/prompt","session/new","session/prompt"]
    assert a.timing["reused_process"] is True
    print("Local content-format and ACP session self-test OK; no real model call")

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--port",type=int,default=8765)
    parser.add_argument("--self-test",action="store_true")
    parser.add_argument("--probe",action="store_true",help="Check ACP protocol and declared image capability without prompting")
    args=parser.parse_args()
    if args.self_test: return self_test()
    os.umask(0o077)
    cli=shutil.which("agy") or str(Path.home()/".local/bin/agy")
    if not os.access(cli,os.X_OK): raise SystemExit("Install agy first")
    cwd=ROOT/"workspace"
    agents=cwd/".agents/agents"
    agents.mkdir(parents=True,exist_ok=True)
    (agents/"lulu-response.md").write_text(AGENT,encoding="utf-8")
    if args.probe:
        a=ACP(cli,cwd)
        try: print(json.dumps(a.initialize(),ensure_ascii=False))
        finally: a.close()
        return
    token_file=ROOT/"bridge.key"
    if not token_file.exists():
        fd=os.open(token_file,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
        with os.fdopen(fd,"w") as f: f.write(secrets.token_urlsafe(32))
    token=token_file.read_text().strip()
    if len(token)<32: raise SystemExit("Local key too short")
    print("Experimental local bridge: http://127.0.0.1:%d/v1"%args.port)
    print("Local key: "+token)
    print("Model: "+MODEL+" (uses CLI session default; not a model selector)")
    print("Do not share the local key. Ctrl+C to stop.",flush=True)
    with Server(cli,cwd,token,args.port) as server:
        try: server.serve_forever()
        except KeyboardInterrupt: pass

if __name__=="__main__":
    main()
