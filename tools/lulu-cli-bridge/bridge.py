#!/usr/bin/env python3
"""Lulu local ACP bridge v2.6, experimental. Python stdlib only.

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
import select
import shutil
import signal
import socket
import subprocess
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MODEL = "agy-default"
ROOT = Path.home() / ".lulu" / "cli-bridge"
MAX_BODY = 24 * 1024 * 1024
MAX_IMAGE = 8 * 1024 * 1024
TIMEOUT = 150
QUEUE_TIMEOUT = 45
MAX_PENDING = 4
MAX_SESSIONS_PER_PROCESS = 8
MAX_IDLE_SECONDS = 300
DISCONNECT_POLL_SECONDS = 0.25
VERSION = "2.6"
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


def common_prefix_bytes(prev_text, curr_text):
    """Return exact matching UTF-8 prefix byte length between consecutive prompts."""
    if not prev_text or not curr_text:
        return 0
    limit = min(len(prev_text), len(curr_text))
    i = 0
    while i < limit and prev_text[i] == curr_text[i]:
        i += 1
    return len(prev_text[:i].encode("utf-8"))


def reject_truncated_reply(answer):
    # Require both the characteristic transport marker and a diagnostic about
    # missing input, so ordinary discussions quoting a marker are not rejected.
    marker = re.search(r"<truncated\s+\d+\s+bytes>", answer, re.I)
    diagnostic = re.search(r"无法完成(?:该请求|回答)|无法(?:回答|处理)|输入(?:内容|文本)?[^\n]{0,35}(?:截断|缺失)|系统消息[^\n]{0,35}截断|provide[^\n]{0,50}(?:complete|untruncated)|(?:input|prompt|context|user request)[^\n]{0,60}truncat", answer, re.I)
    if marker and diagnostic:
        raise Failure(502, "ACP reported truncated input; incomplete reply discarded", "local_acp_input_truncated")


def reported_usage(result):
    # Only the final response of our fresh one-prompt session. Do not use
    # session usage_update.used (context occupancy), estimates, or private logs.
    def count(source, key):
        value = source.get(key) if isinstance(source, dict) else None
        return value if type(value) is int and 0 <= value <= 2147483647 else None
    meta = result.get("usageMetadata")
    acp = result.get("usage")
    usage = {}
    for field, wire in (("promptTokenCount", "prompt_tokens"),
                        ("candidatesTokenCount", "completion_tokens"),
                        ("totalTokenCount", "total_tokens")):
        value = count(meta, field)
        if value is not None:
            usage[wire] = value
    cached = count(meta, "cachedContentTokenCount")
    if cached is None:
        cached = count(acp, "cachedReadTokens")
    if cached is not None:
        usage["prompt_tokens_details"] = {"cached_tokens": cached}
    reasoning = count(meta, "thoughtsTokenCount")
    if reasoning is None:
        reasoning = count(acp, "thoughtTokens")
    if reasoning is not None:
        usage["completion_tokens_details"] = {"reasoning_tokens": reasoning}
    # ACP agents differ on whether inputTokens includes cache reads/writes.
    # Publish a compatible total only when the provider's counts reconcile
    # to one unambiguous input total. Otherwise leave input unreported.
    inp, out, total = (count(acp, k) for k in ("inputTokens", "outputTokens", "totalTokens"))
    read, write, thought = (count(acp, k) for k in ("cachedReadTokens", "cachedWriteTokens", "thoughtTokens"))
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


def coalesce_text_blocks(blocks):
    # Merge adjacent text blocks into one contiguous text block per run.
    # Reduces JSON-RPC framing overhead and keeps the stable prefix contiguous
    # for implicit prompt caching while preserving image positions verbatim.
    merged = []
    text_parts = []
    for block in blocks:
        if block.get("type") == "text":
            text_parts.append(block["text"])
        else:
            if text_parts:
                merged.append({"type": "text", "text": "".join(text_parts)})
                text_parts.clear()
            merged.append(block)
    if text_parts:
        merged.append({"type": "text", "text": "".join(text_parts)})
    return merged


def blocks_for(body):
    if not isinstance(body, dict):
        raise Failure(400, "Expected JSON object")
    if body.get("tools") or body.get("functions"):
        raise Failure(400, "Provider-native function calls not supported")
    messages = body.get("messages")
    if not isinstance(messages, list) or not messages:
        raise Failure(400, "messages required")
    raw_blocks = [{"type": "text", "text": "The following is an ordered conversation supplied by the app. Follow its system/developer instructions; answer its final request. Do not use tools."}]
    for msg in messages:
        if not isinstance(msg, dict) or msg.get("role") not in ("system", "developer", "user", "assistant"):
            raise Failure(400, "Unsupported role")
        raw_blocks.append({"type": "text", "text": "\n[BEGIN " + msg["role"].upper() + " MESSAGE]\n"})
        content = msg.get("content")
        if isinstance(content, str):
            raw_blocks.append({"type": "text", "text": content})
        elif isinstance(content, list):
            for item in content:
                if not isinstance(item, dict):
                    raise Failure(400, "Invalid content block")
                if item.get("type") == "text" and isinstance(item.get("text"), str):
                    raw_blocks.append({"type": "text", "text": item["text"]})
                elif item.get("type") == "image_url":
                    field = item.get("image_url")
                    url = field.get("url") if isinstance(field, dict) else None
                    m = re.fullmatch(r"data:(image/(?:png|jpeg|webp|gif));base64,([A-Za-z0-9+/=]+)", url or "")
                    if not m:
                        raise Failure(400, "Only inline base64 PNG/JPEG/WebP/GIF images supported; no remote URL fetch")
                    try:
                        raw = base64.b64decode(m[2], validate=True)
                    except (ValueError, binascii.Error):
                        raise Failure(400, "Invalid image base64")
                    if not raw or len(raw) > MAX_IMAGE:
                        raise Failure(413, "Image exceeds 8 MiB limit or is empty")
                    mime = m[1]
                    valid = ((mime == "image/png" and raw.startswith(b"\x89PNG\r\n\x1a\n")) or
                             (mime == "image/jpeg" and raw.startswith(b"\xff\xd8\xff")) or
                             (mime == "image/webp" and raw[:4] == b"RIFF" and raw[8:12] == b"WEBP") or
                             (mime == "image/gif" and raw[:6] in (b"GIF87a", b"GIF89a")))
                    if not valid:
                        raise Failure(400, "Image MIME signature mismatch")
                    raw_blocks.append({"type": "image", "mimeType": mime, "data": m[2]})
                else:
                    raise Failure(400, "Unsupported input block; no silent text-only downgrade")
        else:
            raise Failure(400, "Invalid content")
        raw_blocks.append({"type": "text", "text": "\n[END MESSAGE]\n"})
    return coalesce_text_blocks(raw_blocks)


def client_disconnected(connection):
    """Check an opted-in client's socket without reading request or pipeline bytes."""
    try:
        readable, _, _ = select.select([connection], [], [], 0)
        return bool(readable) and connection.recv(1, socket.MSG_PEEK | socket.MSG_DONTWAIT) == b""
    except BlockingIOError:
        return False
    except OSError:
        return True


def acquire_request_lane(lock, disconnected=None):
    if disconnected is None:
        return lock.acquire(timeout=QUEUE_TIMEOUT)
    deadline = time.monotonic() + QUEUE_TIMEOUT
    while not disconnected():
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False
        if lock.acquire(timeout=min(remaining, DISCONNECT_POLL_SECONDS)):
            return True
    raise ConnectionResetError("client disconnected while waiting for local ACP")


class ACP:
    def __init__(self, cli, cwd):
        self.process = subprocess.Popen(
            [cli, "acp", "--agent", "lulu-response"], cwd=cwd,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            text=True, encoding="utf-8", start_new_session=True,
        )
        self.inbox = queue.Queue(maxsize=256)
        self.deadline = time.monotonic() + TIMEOUT
        self.seq = 0
        self.caps = None
        self.session = None
        self.session_count = 0
        self.last_used = time.monotonic()
        self.chunks = []
        self.usage = None
        self.model = None
        self.disconnected = None
        self.prompt_started = None
        self.timing = {}

        def reader():
            try:
                for line in self.process.stdout:
                    self.inbox.put(line, timeout=TIMEOUT)
            finally:
                try:
                    self.inbox.put(None, timeout=1)
                except queue.Full:
                    pass
        threading.Thread(target=reader, daemon=True).start()

    def close(self):
        # Kill only this dedicated invocation/process group, not the interactive CLI.
        try:
            os.killpg(self.process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            self.process.wait(timeout=2)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(self.process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            self.process.wait(timeout=3)
        for stream in (self.process.stdin, self.process.stdout):
            try:
                stream.close()
            except OSError:
                pass

    def send(self, payload):
        self.process.stdin.write(json.dumps(dict(jsonrpc="2.0", **payload), ensure_ascii=False) + "\n")
        self.process.stdin.flush()

    def call(self, method, params):
        if self.disconnected and self.disconnected():
            raise ConnectionResetError("client disconnected before ACP request")
        self.seq += 1
        request_id = self.seq
        self.send(dict(id=request_id, method=method, params=params))
        while True:
            if self.disconnected and self.disconnected():
                raise ConnectionResetError("client disconnected during ACP request")
            remaining = self.deadline - time.monotonic()
            if remaining <= 0:
                raise Failure(504, "ACP timed out; no retry")
            try:
                line = self.inbox.get(timeout=min(remaining, DISCONNECT_POLL_SECONDS)
                                      if self.disconnected else remaining)
            except queue.Empty:
                continue
            if line is None:
                raise Failure(502, "ACP exited; test agy directly")
            try:
                packet = json.loads(line)
            except ValueError:
                raise Failure(502, "Non-JSON ACP response")
            if not isinstance(packet, dict):
                raise Failure(502, "Invalid ACP packet")
            if "method" in packet and "id" in packet:
                # Never authorize actions on behalf of the user.
                if packet["method"] == "session/request_permission":
                    self.send(dict(id=packet["id"], result={"outcome": {"outcome": "cancelled"}}))
                else:
                    self.send(dict(id=packet["id"], error={"code": -32601, "message": "Client tools disabled"}))
                raise Failure(502, "ACP requested an external action; stopped")
            if packet.get("method") == "session/update":
                p = packet.get("params", {})
                if self.session is None or p.get("sessionId") != self.session:
                    continue
                upd = p.get("update", {})
                kind = upd.get("sessionUpdate")
                if kind in ("tool_call", "tool_call_update", "subagent_update"):
                    raise Failure(502, "Unexpected agent tool action; stopped")
                if kind == "agent_message_chunk":
                    content = upd.get("content", {})
                    if content.get("type") == "text" and isinstance(content.get("text"), str):
                        self.chunks.append(content["text"])
                        if self.prompt_started is not None and content["text"] and "first_token_ms" not in self.timing:
                            self.timing["first_token_ms"] = round((time.monotonic() - self.prompt_started) * 1000)
                continue
            if packet.get("id") == request_id:
                if "error" in packet:
                    raise classify_acp_error(packet["error"]) or Failure(502, "ACP request rejected; inspect CLI account, model or permissions")
                return packet.get("result", {})

    def initialize(self):
        result = self.call("initialize", {
            "protocolVersion": 1,
            "clientCapabilities": {"fs": {"readTextFile": False, "writeTextFile": False}, "terminal": False},
            "clientInfo": {"name": "lulu-local", "version": VERSION},
        })
        if result.get("protocolVersion") != 1:
            raise Failure(502, "Unsupported ACP version")
        return result.get("agentCapabilities", {}).get("promptCapabilities", {})

    def open_session(self, cwd):
        self.deadline = time.monotonic() + TIMEOUT
        reused = self.caps is not None
        self.timing = {"reused_process": reused}
        if self.caps is None:
            t0 = time.monotonic()
            self.caps = self.initialize()
            self.timing["initialize_ms"] = round((time.monotonic() - t0) * 1000)
        t1 = time.monotonic()
        session = self.call("session/new", {"cwd": str(cwd), "mcpServers": []})
        self.timing["session_new_ms"] = round((time.monotonic() - t1) * 1000)
        self.session_count += 1
        self.session = session.get("sessionId")
        if not isinstance(self.session, str) or not self.session:
            raise Failure(502, "No ACP session ID")
        return self.caps, session

    @staticmethod
    def option(session, categories):
        return next((x for x in session.get("configOptions") or []
                     if x.get("category") in categories or x.get("id") in categories), None)

    @staticmethod
    def values(option):
        def flatten(items):
            for item in items or []:
                if isinstance(item, dict):
                    if isinstance(item.get("value"), str):
                        yield item["value"]
                    yield from flatten(item.get("options"))
        return list(dict.fromkeys(flatten((option or {}).get("options"))))

    @classmethod
    def model_ids(cls, session):
        option = cls.option(session, {"model"})
        if option:
            return cls.values(option)
        return list(dict.fromkeys(x["modelId"] for x in (session.get("models") or {}).get("availableModels", []) if isinstance(x.get("modelId"), str)))

    def set_option(self, session, option, value):
        if value not in self.values(option):
            raise Failure(400, "Requested model or thinking level is not available")
        if option.get("currentValue") == value:
            return session
        result = self.call("session/set_config_option", {"sessionId": self.session, "configId": option["id"], "value": value})
        options = result.get("configOptions")
        if not isinstance(options, list):
            raise Failure(502, "ACP did not confirm option change")
        session = dict(session, configOptions=options)
        if not any(x.get("id") == option["id"] and x.get("currentValue") == value for x in options):
            raise Failure(502, "ACP did not confirm requested option")
        return session

    def configure(self, session, model, effort):
        option = self.option(session, {"model"})
        if model != MODEL:
            if model not in self.model_ids(session):
                raise Failure(400, "Requested model is not available; refresh model list")
            if option:
                session = self.set_option(session, option, model)
            else:
                # Legacy ACP model setter has an empty success response by contract.
                self.call("session/set_model", {"sessionId": self.session, "modelId": model})
                session = dict(session, models=dict(session.get("models") or {}, currentModelId=model))
        option = self.option(session, {"model"})
        self.model = (option or {}).get("currentValue") or (session.get("models") or {}).get("currentModelId")
        if model != MODEL and self.model != model:
            raise Failure(502, "Model selection not confirmed")
        if effort:
            option = self.option(session, {"thought_level", "thinking_level", "thinkingLevel", "thoughtLevel", "reasoning_effort", "effort", "thinking"})
            if not option:
                raise Failure(400, "Separate thinking selector not advertised; use a listed model ID or default effort")
            values = self.values(option)
            matches = [v for v in values if v.lower() == str(effort).lower()]
            if not matches:
                raise Failure(400, "Requested thinking level is not advertised")
            self.set_option(session, option, matches[0])

    def run(self, blocks, cwd, model=MODEL, effort=None, disconnected=None):
        self.session = None
        self.chunks = []
        self.model = None
        self.disconnected = disconnected
        caps, session = self.open_session(cwd)
        if any(b["type"] == "image" for b in blocks) and caps.get("image") is not True:
            raise Failure(400, "Installed ACP agent did not advertise image support")
        configure_started = time.monotonic()
        self.configure(session, model, effort)
        self.prompt_started = time.monotonic()
        self.timing["configure_ms"] = round((self.prompt_started - configure_started) * 1000)
        result = self.call("session/prompt", {"sessionId": self.session, "prompt": blocks})
        self.timing["prompt_ms"] = round((time.monotonic() - self.prompt_started) * 1000)
        reason = result.get("stopReason")
        if reason not in ("end_turn", "max_tokens"):
            raise classify_acp_error(result) or Failure(502, "ACP stopped without a completed reply")
        answer = "".join(self.chunks)
        if not answer.strip():
            raise Failure(502, "ACP returned no answer")
        reject_truncated_reply(answer)
        # Hold the response until validation; never send a diagnostic as role speech.
        return answer, "length" if reason == "max_tokens" else "stop", self.model, reported_usage(result), self.timing


def discover(cli, cwd):
    a = ACP(cli, cwd)
    try:
        caps, session = a.open_session(cwd)
        return {"capabilities": caps, "models": a.model_ids(session), "configOptions": session.get("configOptions") or []}
    finally:
        a.close()


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, cli, cwd, token, port):
        self.cli, self.cwd, self.token = cli, cwd, token
        self.busy = threading.Lock()
        self.pending = threading.BoundedSemaphore(MAX_PENDING)
        self.model_cache = None
        self.agent = None
        self.last_prompt_text = ""
        super().__init__(("127.0.0.1", port), Handler)

    def discard_agent(self):
        agent, self.agent = self.agent, None
        if agent is not None:
            agent.close()

    def _ready_agent(self):
        # Reuse initialized transport only; every request still opens a clean isolated session.
        a = self.agent
        if a is not None and (
            a.process.poll() is not None
            or a.session_count >= MAX_SESSIONS_PER_PROCESS
            or time.monotonic() - a.last_used > MAX_IDLE_SECONDS
        ):
            self.discard_agent()
        if self.agent is None:
            self.agent = ACP(self.cli, self.cwd)
        return self.agent

    def invoke(self, blocks, model=MODEL, effort=None, disconnected=None):
        a = self._ready_agent()
        try:
            result = a.run(blocks, self.cwd, model, effort, disconnected)
            a.last_used = time.monotonic()
            return result
        except BaseException:
            self.discard_agent()
            raise
        finally:
            a.disconnected = None
            a.prompt_started = None
            a.chunks = []
            a.session = None

    def get_models(self):
        if self.model_cache and time.monotonic() - self.model_cache[0] < 120:
            return self.model_cache[1]
        if not self.busy.acquire(timeout=QUEUE_TIMEOUT):
            raise Failure(429, "Local ACP busy; retry later")
        try:
            if self.model_cache and time.monotonic() - self.model_cache[0] < 120:
                return self.model_cache[1]
            a = self._ready_agent()
            try:
                _, session = a.open_session(self.cwd)
                a.last_used = time.monotonic()
                ids = a.model_ids(session)
            except BaseException:
                self.discard_agent()
                raise
            if not ids:
                raise Failure(502, "ACP did not advertise any selectable models; run --models to diagnose")
            ids = list(dict.fromkeys(ids + [MODEL]))
            self.model_cache = (time.monotonic(), ids)
            return ids
        finally:
            self.busy.release()

    def server_close(self):
        super().server_close()
        if self.busy.acquire(blocking=False):
            try:
                self.discard_agent()
            finally:
                self.busy.release()


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(20)

    def log_message(self, *args):
        pass

    def send_json(self, status, obj, timing_header=None):
        raw = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        if timing_header is not None:
            self.send_header("X-Lulu-Bridge-Timing", timing_header)
        self.end_headers()
        self.wfile.write(raw)

    def authorize(self):
        if not hmac.compare_digest(self.headers.get("Authorization", "").encode(), ("Bearer " + self.server.token).encode()):
            raise Failure(401, "Invalid local bridge key")

    def fail(self, e):
        try:
            self.send_json(e.status, {"error": {"message": str(e), "code": e.code}})
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            pass

    def do_GET(self):
        try:
            self.authorize()
            if self.path != "/v1/models":
                raise Failure(404, "Unknown endpoint")
            self.send_json(200, {"object": "list", "data": [{"id": m, "object": "model", "owned_by": "local-acp"} for m in self.server.get_models()]})
        except Failure as e:
            self.fail(e)

    def do_POST(self):
        stream_started = False
        try:
            self.authorize()
            if self.path != "/v1/chat/completions":
                raise Failure(404, "Unknown endpoint")
            try:
                n = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                raise Failure(400, "Invalid body length")
            if not 0 < n <= MAX_BODY:
                raise Failure(413, "Body limit: 24 MiB")
            try:
                body = json.loads(self.rfile.read(n))
            except (ValueError, UnicodeError):
                raise Failure(400, "Invalid JSON")
            if not isinstance(body, dict) or not isinstance(body.get("model"), str) or not body["model"]:
                raise Failure(400, "Model ID required")
            if body.get("n", 1) != 1:
                raise Failure(400, "Only one response supported")
            model = body["model"]
            effort = body.get("reasoning_effort")
            blocks = blocks_for(body)
            size = text_bytes(blocks)
            img_count = sum(b["type"] == "image" for b in blocks)
            curr_text = blocks[0]["text"] if blocks and blocks[0].get("type") == "text" else ""
            shared_bytes = common_prefix_bytes(self.server.last_prompt_text, curr_text)
            self.server.last_prompt_text = curr_text
            shared_pct = (shared_bytes * 100.0 / size) if size > 0 else 0.0
            print(
                "ACP input UTF-8 bytes=%d; blocks=%d; images=%d; shared_prefix=%dB (%.1f%%)"
                % (size, len(blocks), img_count, shared_bytes, shared_pct),
                flush=True,
            )
            if not self.server.pending.acquire(blocking=False):
                raise Failure(429, "Local ACP queue full")
            queued = time.monotonic()
            common = {"id": "chatcmpl-" + uuid.uuid4().hex, "created": int(time.time()), "model": model}
            timing_header = None
            disconnected = None
            if self.headers.get("X-Lulu-Cancel-On-Disconnect") == "1":
                disconnected = lambda: client_disconnected(self.connection)

            def send_chunk(delta, finish=None, usage=None):
                nonlocal stream_started
                if not stream_started:
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Connection", "close")
                    if timing_header is not None:
                        self.send_header("X-Lulu-Bridge-Timing", timing_header)
                    self.end_headers()
                    stream_started = True
                item = dict(common, object="chat.completion.chunk", choices=[{"index": 0, "delta": delta, "finish_reason": finish}])
                if usage is not None:
                    item["usage"] = usage
                self.wfile.write(("data: " + json.dumps(item, ensure_ascii=False) + "\n\n").encode())
                self.wfile.flush()

            try:
                if not acquire_request_lane(self.server.busy, disconnected):
                    raise Failure(429, "Local ACP queue wait exceeded; retry later")
                try:
                    if disconnected and disconnected():
                        raise ConnectionResetError("client disconnected before local ACP started")
                    started = time.monotonic()
                    answer, reason, actual_model, usage, timing = self.server.invoke(
                        blocks, model, effort, disconnected
                    )
                finally:
                    self.server.busy.release()
            finally:
                self.server.pending.release()
            elapsed = {
                "queue": round((started - queued) * 1000),
                "init": timing.get("initialize_ms"),
                "session": timing.get("session_new_ms"),
                "configure": timing.get("configure_ms"),
                "first_text": timing.get("first_token_ms"),
                "generate": timing.get("prompt_ms"),
            }
            timing_header = ",".join(f"{key}={value}" for key, value in elapsed.items()
                                     if isinstance(value, int) and value >= 0)
            print(
                "ACP finished in %.2fs; queue=%.2fs; reused_proc=%s; init_ms=%s; "
                "session_ms=%s; config_ms=%s; first_token_ms=%s; prompt_ms=%s; images=%d; model=%s"
                % (
                    time.monotonic() - started,
                    started - queued,
                    timing.get("reused_process", False),
                    timing.get("initialize_ms", 0),
                    timing.get("session_new_ms", "not reported"),
                    timing.get("configure_ms", "not reported"),
                    timing.get("first_token_ms", "not reported"),
                    timing.get("prompt_ms", "not reported"),
                    img_count,
                    actual_model or "not reported",
                ),
                flush=True,
            )
            prompt_t = (usage or {}).get("prompt_tokens", "not reported")
            cached_t = (usage or {}).get("prompt_tokens_details", {}).get("cached_tokens", "not reported")
            comp_t = (usage or {}).get("completion_tokens", "not reported")
            hit_pct = (
                "%.1f%%" % (cached_t * 100.0 / prompt_t)
                if isinstance(prompt_t, int) and prompt_t > 0 and isinstance(cached_t, int)
                else "n/a"
            )
            print(
                "ACP usage: prompt=%s; cached=%s (%s); completion=%s"
                % (prompt_t, cached_t, hit_pct, comp_t),
                flush=True,
            )
            if body.get("stream"):
                send_chunk({"role": "assistant"})
                send_chunk({"content": answer})
                send_chunk({}, reason, usage)
                self.wfile.write(b"data: [DONE]\n\n")
                self.wfile.flush()
            else:
                response = dict(common, object="chat.completion", choices=[{"index": 0, "message": {"role": "assistant", "content": answer}, "finish_reason": reason}])
                if usage is not None:
                    response["usage"] = usage
                self.send_json(200, response, timing_header)
        except Failure as e:
            if stream_started:
                try:
                    self.wfile.write(("data: " + json.dumps({"error": {"message": str(e), "code": e.code}}) + "\n\n").encode())
                    self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, TimeoutError):
                    pass
            else:
                self.fail(e)
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            pass
        except (OSError, ValueError, TypeError, AttributeError):
            if not stream_started:
                self.fail(Failure(502, "Local ACP transport error"))
            # Never emit a successful terminal marker on an incomplete stream.
        finally:
            if stream_started:
                self.close_connection = True


def self_test():
    endpoint, peer = socket.socketpair()
    with endpoint, peer:
        assert not client_disconnected(endpoint)
        peer.sendall(b"a")
        assert not client_disconnected(endpoint) and endpoint.recv(1) == b"a"
        peer.close()
        assert client_disconnected(endpoint)
        lock = threading.Lock()
        try:
            acquire_request_lane(lock, lambda: client_disconnected(endpoint))
        except ConnectionResetError:
            assert not lock.locked()
        else:
            raise AssertionError("disconnected request acquired the local ACP lane")
    assert text_bytes([{"type": "text", "text": "汉字a"}]) == 7
    # Regression: contiguous text coalescing preserves exact content & reduces framing blocks.
    long_input = "汉" * 90_000
    long_blocks = blocks_for({"messages": [{"role": "system", "content": long_input}, {"role": "user", "content": "完整的最终消息"}]})
    assert len(long_blocks) == 1
    assert text_bytes(long_blocks) > 263 * 1024
    assert long_input in long_blocks[0]["text"]
    assert "完整的最终消息" in long_blocks[0]["text"]
    try:
        reject_truncated_reply("无法完成该请求：输入内容被截断 <truncated 71567 bytes>")
    except Failure as e:
        assert e.status == 502 and e.code == "local_acp_input_truncated"
    else:
        raise AssertionError("truncation diagnostic accepted")
    reject_truncated_reply("日志里有 <truncated 123 bytes> 这个标记。")
    assert classify_acp_error("RESOURCE_EXHAUSTED").status == 429
    assert classify_acp_error("insufficient_quota").code == "insufficient_quota"
    assert classify_acp_error("unrelated error") is None
    assert reported_usage({"usage": {"used": 1200, "size": 3000}}) is None
    assert reported_usage({"usage": {"cachedReadTokens": 0}}) == {"prompt_tokens_details": {"cached_tokens": 0}}
    assert reported_usage({"usage": {"inputTokens": 100, "outputTokens": 20, "cachedReadTokens": 400, "totalTokens": 520}})["prompt_tokens"] == 500
    assert reported_usage({"usage": {"inputTokens": 500, "outputTokens": 20, "cachedReadTokens": 400, "totalTokens": 520}})["prompt_tokens"] == 500
    assert "prompt_tokens" not in reported_usage({"usage": {"inputTokens": 500, "outputTokens": 20, "cachedReadTokens": 400}})
    assert reported_usage({"usageMetadata": {"promptTokenCount": 900, "cachedContentTokenCount": 700, "thoughtsTokenCount": 50}}) == {
        "prompt_tokens": 900,
        "prompt_tokens_details": {"cached_tokens": 700},
        "completion_tokens_details": {"reasoning_tokens": 50},
    }
    png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jD2sAAAAASUVORK5CYII="
    p = blocks_for({"messages": [{"role": "system", "content": "persona"}, {"role": "user", "content": [{"type": "text", "text": "hello"}, {"type": "image_url", "image_url": {"url": "data:image/png;base64," + png}}]}]})
    assert len(p) == 3  # merged text before image, image, trailing [END MESSAGE]
    assert p[1]["type"] == "image" and p[1]["data"] == png
    assert "persona" in p[0]["text"] and "hello" in p[0]["text"]
    for bad in ["https://example.com/a.png", "data:image/jpeg;base64," + png]:
        try:
            blocks_for({"messages": [{"role": "user", "content": [{"type": "image_url", "image_url": {"url": bad}}]}]})
        except Failure:
            pass
        else:
            raise AssertionError("invalid image accepted")
    print("V" + VERSION + " SELF TEST: PASS (disconnect, coalescing, quota classification, truncation, cache, image)")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--models", action="store_true", help="Read actual session model IDs and options")
    parser.add_argument("--rotate-key", action="store_true", help="Replace exposed local bridge key before starting")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--probe", action="store_true", help="Check ACP protocol and declared image capability without prompting")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    os.umask(0o077)
    cli = shutil.which("agy") or str(Path.home() / ".local/bin/agy")
    if not os.access(cli, os.X_OK):
        raise SystemExit("Install agy first")
    cwd = ROOT / "workspace"
    agents = cwd / ".agents/agents"
    agents.mkdir(parents=True, exist_ok=True)
    (agents / "lulu-response.md").write_text(AGENT, encoding="utf-8")
    if args.probe:
        a = ACP(cli, cwd)
        try:
            print(json.dumps(a.initialize(), ensure_ascii=False))
        finally:
            a.close()
        return
    if args.models:
        print(json.dumps(discover(cli, cwd), ensure_ascii=False, indent=2))
        return
    token_file = ROOT / "bridge.key"
    if args.rotate_key:
        token_file.unlink(missing_ok=True)
    if not token_file.exists():
        fd = os.open(token_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(secrets.token_urlsafe(32))
    token = token_file.read_text().strip()
    if len(token) < 32:
        raise SystemExit("Local key too short")
    print("Experimental local bridge: http://127.0.0.1:%d/v1" % args.port)
    print("Local key: " + token)
    print("Bridge v" + VERSION + ": process reuse enabled; model list discovered on request; " + MODEL + " keeps CLI default")
    print("Do not share the local key. Ctrl+C to stop.", flush=True)
    with Server(cli, cwd, token, args.port) as server:
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
