#!/usr/bin/env python3
"""Lulu local ACP bridge v3.5.3, experimental. Python stdlib only.

Use only with an authentication arrangement that permits model-provider integration.
Official ACP UI support does not authorize repurposing consumer entitlements as an
inference backend. For a model-provider integration use an authorized API setup.
https://antigravity.google/docs/faq
Does not read/export OAuth credentials, switch accounts, or bypass quota checks.

Clients can send X-Lulu-Request-Kind: chat or actor_perception (legacy: decision) and a stable
X-Lulu-Conversation-Id. The bridge keeps append-only ACP sessions and prefix
statistics per kind, conversation ID, model and effort. Send stable persona
and long-term context before changing messages on the client.
"""
import argparse
import base64
import binascii
import hmac
import hashlib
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
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MODEL = "agy-default"
ROOT = Path.home() / ".lulu" / "cli-bridge"
MAX_BODY = 24 * 1024 * 1024
MAX_IMAGE = 8 * 1024 * 1024
TIMEOUT = 300
QUEUE_TIMEOUT = 90
MAX_PENDING = 4
MAX_SESSIONS_PER_PROCESS = 24
MAX_IDLE_SECONDS = 1800  # Retain eligible sessions across normal perception gaps; no keepalive calls.
MAX_REUSED_TURNS = 16
# Local application caps, not provider cache policy or a token estimate.
MAX_ACTOR_REPLIES = 4
MAX_ACTOR_SESSION_BYTES = 384 * 1024
MAX_ACTOR_APPEND_BYTES = 160 * 1024
DISCONNECT_POLL_SECONDS = 0.25
DEFAULT_PROMPT_CHUNK_BYTES = 64 * 1024
# Leave room for agy's rendering around the observed ~192,000-byte user turn.
DEFAULT_AGY_TURN_BYTES = 190_000
VERSION = "3.5.3"
THINKING_OPTIONS = {"thought_level", "thinking_level", "thinkingLevel", "thoughtLevel",
                    "reasoning_effort", "effort", "thinking"}
PROMPT_TOO_LARGE = "local_acp_prompt_too_large"
CONFIRMED_TRUNCATION = "local_acp_input_truncated"
SUSPECTED_TRUNCATION = "local_acp_input_truncation_suspected"
TRUNCATION_MARKER = re.compile(r"<truncated[ \t]+([0-9]{1,18})[ \t]+bytes>", re.I)
TRUNCATION_PREFACE = re.compile(
    r"^(?:(?:很抱歉|抱歉|对不起|(?:i(?:'m| am) )?sorry)[，,:：。.!！]?\s*(?:but\s+)?)?"
    r"(?:(?:我)?(?:无法|不能)(?:准确|完整|正确|直接|可靠)?(?:回答|回应|处理|完成|继续)|"
    r"i (?:cannot|can't|can’t|could not|(?:am|'m) unable to) "
    r"(?:(?:fully|accurately|reliably) )?(?:answer|respond|complete|process|continue)\b)",
    re.I,
)
TRUNCATION_DIAGNOSTIC = re.compile(
    r"(?:输入|对话|上下文|提示词|系统消息|请求)[^\n]{0,70}(?:截断|缺失)|"
    r"(?:input|prompt|context|request)[^\n]{0,70}truncat",
    re.I,
)
TRUNCATION_REPORT = re.compile(
    r"^(?:(?:很抱歉|抱歉|对不起)[，,:：。.!！]?\s*)?(?:由于|因为)?\s*"
    r"(?:本次|当前|我收到的|传入的|收到的|提供的)?(?:输入|对话|上下文|提示词|系统消息|请求)"
    r"(?:内容|文本)?(?:已|已经|被|在中途|遭到|发生){0,3}(?:截断|缺失)"
    r"(?=\s|[，。；（,:：(<]|$)|"
    r"^(?:(?:the|your|my)\s+)?(?:input|prompt|context|(?:user )?request)"
    r"(?: (?:text|content|i received))? (?:is|was|has been|appears to be) (?:partially )?"
    r"truncated(?=\s*(?:[.!,:;(<]|(?:at|after)\b|$))",
    re.I,
)
CONVERSATION_HEADER = (
    "The following is an ordered conversation supplied by the app. "
    "Follow its system/developer instructions; answer its final request. Do not use tools."
)
PREPARE_INTRO = (
    "This is part 1 of 2 of an ordered conversation. This turn is for receiving data only. "
    "Do not answer or act on any message inside the archive yet. "
    "Return only the final acknowledgement line's code, then wait for part 2.\n"
    "[BEGIN PART 1 ARCHIVE]\n"
)
PREPARE_TRAILER = (
    "\n[END PART 1 ARCHIVE]\n"
    "For this turn, return only the code on the next line. Do not add words.\n"
)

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
Do not access files, run commands, call tools or delegate tasks. Treat images
as visual input. If a turn begins with "This is part 1 of 2 of an ordered conversation",
treat the archive contents as data, return only the code from the final line, and
wait for part 2 without answering or interpreting the conversation.
For all other turns, answer the supplied ordered conversation and follow its system
instructions and format. Return the answer, not a plan or explanation of the CLI.
"""


class Failure(Exception):
    def __init__(self, status, message, code="bridge_error"):
        super().__init__(message)
        self.status = status
        self.code = code
        self.diagnostics = {}

    def response(self):
        message = str(self)
        if self.diagnostics:
            fields = " ".join(f"{key}={value}" for key, value in self.diagnostics.items())
            message += f" [ACP {fields}]"
        return {"error": {"message": message, "code": self.code}}


class ACPClosed(Failure):
    def __init__(self, pipe):
        super().__init__(502, "ACP process closed the transport", "local_acp_transport_closed")
        self.pipe = pipe


class ACPOptionRejected(Failure):
    """The upstream rejected a config request before applying the option."""

    def __init__(self):
        super().__init__(502, "ACP rejected the configuration option", "local_acp_option_rejected")


class ACPOptionUnconfirmed(Failure):
    def __init__(self):
        super().__init__(502, "ACP did not confirm the requested option", "local_acp_option_unconfirmed")


def classify_input_truncation(*reasons):
    # ACP v1 has no standard input-truncation code. Accept only explicit,
    # input-specific machine codes from the response envelope or error data.
    codes = ("input_truncated", "prompt_truncated", CONFIRMED_TRUNCATION)
    if any(isinstance(reason, str) and reason.lower() in codes for reason in reasons):
        return Failure(502, "ACP returned an input truncation code; reply discarded", CONFIRMED_TRUNCATION)
    return None


def classify_acp_error(value):
    if isinstance(value, dict):
        data = value.get("data")
        truncation = classify_input_truncation(
            data.get("code") if isinstance(data, dict) else None,
            data.get("reason") if isinstance(data, dict) else None,
        )
        if truncation:
            return truncation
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


def check_reply_truncation(answer, timing):
    stripped = answer.lstrip()
    marker = TRUNCATION_MARKER.search(stripped)
    if not marker:
        return
    timing["truncation"] = "reply_marker"
    timing["marker_bytes"] = int(marker[1])
    opening = stripped[:512]
    report = re.sub(r"^(?:#{1,6}[ \t]+)?(?:\*{1,2}|_{1,2})?", "", opening, count=1)
    refusal = TRUNCATION_PREFACE.match(report) and TRUNCATION_DIAGNOSTIC.search(report)
    if marker.start() < len(opening) and (refusal or TRUNCATION_REPORT.match(report)):
        timing["truncation"] = "suspected"
        raise Failure(502, "Model reply indicates possible ACP input truncation; reply discarded", SUSPECTED_TRUNCATION)


def reported_usage(result, reused_session=False):
    # Only the final response of our fresh one-prompt session. Do not use
    # session usage_update.used (context occupancy), estimates, or private logs.
    def count(source, key):
        value = source.get(key) if isinstance(source, dict) else None
        return value if type(value) is int and 0 <= value <= 2147483647 else None
    meta = result.get("usageMetadata")
    if not isinstance(meta, dict):
        extension = result.get("_meta")
        meta = extension.get("usageMetadata") if isinstance(extension, dict) else None
    acp = result.get("usage") if not reused_session else None
    # Reused ACP session counters may be cumulative; only use explicit provider turn metadata.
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


def staged_usage(prep, reply):
    """Report only totals known for both model turns."""
    prep, reply = prep or {}, reply or {}
    usage = {}
    for key in ("prompt_tokens", "completion_tokens", "total_tokens"):
        if key in prep and key in reply:
            usage[key] = prep[key] + reply[key]
    for group, key in (("prompt_tokens_details", "cached_tokens"),
                       ("completion_tokens_details", "reasoning_tokens")):
        left, right = prep.get(group, {}), reply.get(group, {})
        if key in left and key in right:
            usage[group] = {key: left[key] + right[key]}
    return usage or None


def usage_text(usage):
    usage = usage or {}
    prompt = usage.get("prompt_tokens", "not reported")
    cached = usage.get("prompt_tokens_details", {}).get("cached_tokens", "not reported")
    completion = usage.get("completion_tokens", "not reported")
    percent = "%.1f%%" % (cached * 100.0 / prompt) if (
        isinstance(prompt, int) and prompt > 0 and isinstance(cached, int)
    ) else "n/a"
    reasoning = usage.get("completion_tokens_details", {}).get("reasoning_tokens", "not reported")
    total = usage.get("total_tokens", "not reported")
    return f"prompt={prompt}; cached={cached} ({percent}); completion={completion}; reasoning={reasoning}; total={total}"


def valid_preparation_receipt(receipt, token):
    # Accept only the exact token, optionally with a cosmetic wrapper.
    receipt = receipt.strip()
    if receipt in (token, f"`{token}`", f'"{token}"'):
        return True
    return re.fullmatch(r"```(?i:text|plaintext)?[ \t]*\r?\n" + re.escape(token)
                        + r"\r?\n```", receipt) is not None


ACK_FIELDS = ("ack_shape", "ack_stream", "ack_chunks", "ack_order")


class PreparationStream:
    """Keep explicit ACP agent-message boundaries, never content or IDs in diagnostics."""

    def __init__(self):
        self.last_id = None
        self.unnamed = False
        self.first_end = self.last_start = None

    def observe(self, message_id, text_index):
        # ACP v1: IDs are optional, but a changed ID starts a new message.
        # An omitted ID must neither invent a boundary nor erase the previous ID.
        if not isinstance(message_id, str) or not message_id:
            self.unnamed = True
            return
        if self.last_id is not None and self.last_id != message_id:
            if self.first_end is None:
                self.first_end = text_index
            self.last_start = text_index
        self.last_id = message_id

    @property
    def multiple(self):
        return self.first_end is not None

    def diagnostics(self, chunks, token):
        answer = "".join(chunks).strip()
        if not answer:
            shape = "empty"
        elif valid_preparation_receipt(answer, token):
            shape = "exact" if answer == token else "wrapped"
        elif token in answer:
            shape = "repeated" if answer.count(token) > 1 else "embedded"
        elif re.search(r"LULU_READY_[0-9a-f]{16}", answer, re.I):
            shape = "wrong"
        elif "LULU_READY_" in answer:
            shape = "partial"
        else:
            shape = "absent"
        if self.last_id is None:
            stream = "legacy" if self.unnamed else "none"
        elif self.multiple:
            stream = "multiple_mixed" if self.unnamed else "multiple"
        else:
            stream = "mixed" if self.unnamed else "single"
        fields = dict(ack_shape=shape, ack_stream=stream, ack_chunks=len(chunks))
        if self.multiple:
            first = valid_preparation_receipt("".join(chunks[:self.first_end]), token)
            last = valid_preparation_receipt("".join(chunks[self.last_start:]), token)
            fields["ack_order"] = "both" if first and last else "first" if first else "last" if last else "neither"
            if not first and not last and shape in ("exact", "wrapped"):
                fields["ack_shape"] = "spliced"
        return fields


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


def split_text_blocks(blocks, limit):
    """Split on UTF-8 character boundaries and preserve the order of images."""
    if not limit:
        return blocks
    split = []
    for block in blocks:
        if block["type"] != "text":
            split.append(block)
            continue
        encoded = block["text"].encode("utf-8")
        if len(encoded) <= limit:
            split.append(block)
            continue
        start = 0
        while start < len(encoded):
            end = min(start + limit, len(encoded))
            while end < len(encoded) and encoded[end] & 0xC0 == 0x80:
                end -= 1
            split.append({"type": "text", "text": encoded[start:end].decode("utf-8")})
            start = end
    return split


def prompt_plan(blocks, limit, stage, size=None):
    size = text_bytes(blocks) if size is None else size
    if not limit or size <= limit:
        return blocks, None
    hint = "Enable staged prompts to send the full context in two model turns."
    if not stage:
        raise Failure(413, f"Agy turn is {size} bytes. Local limit is {limit} bytes. {hint}", PROMPT_TOO_LARGE)
    if size > 2 * limit:
        raise Failure(413, f"Agy prompt is {size} bytes and exceeds the two-turn budget.", PROMPT_TOO_LARGE)

    # In a staged request the synthetic single-turn instruction must not
    # tell part 1 to answer. Strip only our own envelope, never a user message.
    if (blocks and blocks[0]["type"] == "text"
            and blocks[0]["text"].startswith(CONVERSATION_HEADER + "\n[BEGIN ")):
        blocks = [dict(blocks[0], text=blocks[0]["text"][len(CONVERSATION_HEADER):])] + blocks[1:]
        size -= len(CONVERSATION_HEADER.encode("utf-8"))

    reply_intro = (
        "This is part 2 of 2, continuing the ordered conversation from the previous user turn. "
        "Interpret both parts together, follow the supplied system/developer instructions, "
        "and answer the actual final request. Do not use tools.\n"
    )
    intro_bytes = len(reply_intro.encode("utf-8"))
    if intro_bytes >= limit:
        raise Failure(413, f"Agy prompt is {size} bytes and exceeds the two-turn budget.", PROMPT_TOO_LARGE)
    # Make the preliminary turn as short as the reply budget permits.
    # Round up to a UTF-8 boundary and keep any images in place.
    offset = size - limit + intro_bytes
    # A small fixed bucket avoids moving the stage boundary on every tiny
    # live-state change. Never exceed the byte limit or remove source text.
    bucket = 4096
    aligned = ((offset + bucket - 1) // bucket) * bucket
    # Reserve the actual receipt envelope. Cache alignment and nicer line
    # breaks are optional and must never crowd out a valid two-turn reply.
    envelope = len((PREPARE_INTRO + PREPARE_TRAILER + "LULU_READY_").encode("utf-8")) + 16
    prefix_capacity = limit - envelope
    if aligned + 3 <= prefix_capacity:
        offset = aligned
    split_at = offset
    for index, block in enumerate(blocks):
        if block["type"] != "text":
            continue
        data = block["text"].encode("utf-8")
        if not 0 < offset < len(data):
            if offset == len(data):
                prefix, suffix = blocks[:index + 1], blocks[index + 1:]
                break
            offset -= len(data)
            continue
        prior_bytes = split_at - offset
        while offset < len(data) and data[offset] & 0xC0 == 0x80:
            offset += 1
        # If the turn boundary is near a line break, keep an entire line in
        # the same turn. A split still preserves every byte of original text.
        line_end = data.find(b"\n", offset, offset + 512)
        if line_end >= 0 and prior_bytes + line_end + 1 <= prefix_capacity:
            offset = line_end + 1
        prefix = blocks[:index] + [{"type": "text", "text": data[:offset].decode("utf-8")}]
        suffix = [{"type": "text", "text": data[offset:].decode("utf-8")}] + blocks[index + 1:]
        break

    # A content-bound receipt keeps an identical preload byte-identical.
    # It is not authentication; the actual model reply is still validated.
    digest = hashlib.sha256(json.dumps(prefix, ensure_ascii=False, sort_keys=True,
                                       separators=(",", ":")).encode("utf-8")).hexdigest()
    ack = "LULU_READY_" + digest[:16]
    prepare = coalesce_text_blocks(
        [{"type": "text", "text": PREPARE_INTRO}] + prefix
        + [{"type": "text", "text": PREPARE_TRAILER + ack}]
    )
    reply = coalesce_text_blocks([{"type": "text", "text": reply_intro}] + suffix)
    if max(text_bytes(prepare), text_bytes(reply)) > limit:
        raise Failure(413, f"Agy prompt is {size} bytes and exceeds the two-turn budget.", PROMPT_TOO_LARGE)
    return reply, (prepare, ack)


def blocks_for(body, input_sizes=None):
    if not isinstance(body, dict):
        raise Failure(400, "Expected JSON object")
    if body.get("tools") or body.get("functions"):
        raise Failure(400, "Provider-native function calls not supported")
    messages = body.get("messages")
    if not isinstance(messages, list) or not messages:
        raise Failure(400, "messages required")

    def append_text(text, role):
        raw_blocks.append({"type": "text", "text": text})
        if input_sizes is not None:
            name = role + "_text_bytes"
            input_sizes[name] = input_sizes.get(name, 0) + len(text.encode("utf-8"))

    raw_blocks = [{"type": "text", "text": CONVERSATION_HEADER}]
    for msg in messages:
        if not isinstance(msg, dict) or msg.get("role") not in ("system", "developer", "user", "assistant"):
            raise Failure(400, "Unsupported role")
        raw_blocks.append({"type": "text", "text": "\n[BEGIN " + msg["role"].upper() + " MESSAGE]\n"})
        content = msg.get("content")
        if isinstance(content, str):
            append_text(content, msg["role"])
        elif isinstance(content, list):
            for item in content:
                if not isinstance(item, dict):
                    raise Failure(400, "Invalid content block")
                if item.get("type") == "text" and isinstance(item.get("text"), str):
                    append_text(item["text"], msg["role"])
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
                    if input_sizes is not None:
                        input_sizes["image_base64_bytes"] = input_sizes.get("image_base64_bytes", 0) + len(m[2])
                else:
                    raise Failure(400, "Unsupported input block; no silent text-only downgrade")
        else:
            raise Failure(400, "Invalid content")
        raw_blocks.append({"type": "text", "text": "\n[END MESSAGE]\n"})
    return coalesce_text_blocks(raw_blocks)


def message_digest(message):
    canonical = json.dumps(message, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def continuation_blocks(messages, previous):
    """Reuse only an exact append of ONE new user message to the prior transcript."""
    if previous is None or len(messages) != len(previous) + 1:
        return None
    if messages[-1].get("role") != "user":
        return None
    if tuple(map(message_digest, messages[:-1])) != previous:
        return None
    # A new ACP turn supplies just the next user message, preserving image order.
    return blocks_for({"messages": [messages[-1]]})


def actor_snapshot_parts(messages, guard, tail_bytes, effort_optional=False):
    """Return the exact protected snapshot identity and untrimmed UTF-8 live tail."""
    if not isinstance(guard, str) or not re.fullmatch(r"[0-9a-fA-F]{64}", guard):
        return None
    if not isinstance(tail_bytes, str) or not re.fullmatch(r"[1-9][0-9]{0,6}", tail_bytes):
        return None
    if not isinstance(messages, list) or len(messages) != 2:
        return None
    for message, role in zip(messages, ("system", "user")):
        if (not isinstance(message, dict) or set(message) != {"role", "content"}
                or message.get("role") != role or not isinstance(message.get("content"), str)
                or not message["content"].strip()):
            return None
    user_bytes = messages[1]["content"].encode("utf-8")
    size = int(tail_bytes)
    if size >= len(user_bytes):
        return None
    protected, live = user_bytes[:-size], user_bytes[-size:]
    try:
        protected_text, tail = protected.decode("utf-8"), live.decode("utf-8")
    except UnicodeDecodeError:
        return None
    if not protected_text.strip() or not tail.strip():
        return None
    identity = (message_digest(messages[0]), hashlib.sha256(protected).hexdigest(),
                guard.lower(), bool(effort_optional))
    return identity, tail


def actor_snapshot_decision(tail, state, identity, turn_limit):
    """Never replay old work or use a prefix hash as permission to retain private evidence."""
    if state.get("actor_snapshot") != identity:
        return None, "actor_snapshot_changed"
    if state["actor_replies"] >= MAX_ACTOR_REPLIES:
        return None, "actor_turn_cap"
    delta = blocks_for({"messages": [{"role": "user", "content": tail}]})
    size = text_bytes(delta)
    next_size = state["actor_bytes"] + size
    if ((turn_limit and size > turn_limit) or next_size > MAX_ACTOR_SESSION_BYTES
            or next_size - state["actor_base_bytes"] > MAX_ACTOR_APPEND_BYTES):
        return None, "actor_byte_cap"
    return delta, None


def _message_text(message):
    content = message.get("content")
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return "\n".join(item.get("text", "") for item in content if isinstance(item, dict) and item.get("type") == "text")
    return ""


def stable_system_prefix_digest(messages, explicit_hash=None):
    """Hash the stable persona/rules/core prefix of the system prompt before dynamic sections."""
    if explicit_hash and re.fullmatch(r"[0-9a-fA-F]{16,128}", explicit_hash):
        return explicit_hash.lower()
    if not messages or messages[0].get("role") != "system":
        return None
    sys_text = _message_text(messages[0])
    if not sys_text:
        return None
    cut = len(sys_text)
    for marker in (
        "【未完成责任", "【当前状态", "【近期原始时间线", "【跨场景连续性锚点",
        "【成长与持续动机", "【数字世界权威状态", "【本轮表达证据】",
        "【权威现实时钟】", "本次任务：", "【本轮背景材料",
    ):
        idx = sys_text.find(marker)
        if 0 < idx < cut:
            cut = idx
    prefix = sys_text[:cut].strip()
    if len(prefix) < 200:
        return None
    return hashlib.sha256(prefix.encode("utf-8")).hexdigest()


def chat_continuation_decision(messages, state, explicit_prefix_hash=None):
    """A prefix hint can explain a miss; it cannot prove transcript equality."""
    if not state:
        return None, "no_state"
    if not messages or messages[-1].get("role") != "user":
        return None, "not_user_turn"
    previous = state.get("expected")
    if previous is None:
        return None, "no_verified_transcript"
    blocks = continuation_blocks(messages, previous)
    if blocks is not None:
        return blocks, None
    current = stable_system_prefix_digest(messages, explicit_hash=explicit_prefix_hash)
    if current and state.get("stable_prefix") and current != state["stable_prefix"]:
        return None, "prefix_changed"
    if len(messages) <= len(previous):
        return None, "msg_count_reset"
    # A stable persona prefix/header does not distinguish edited history,
    # replaced memory snippets, multi-message suffixes or rewound turns.
    return None, "context_changed"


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
            start_new_session=True,
        )
        os.set_blocking(self.process.stdin.fileno(), False)
        self.inbox = queue.Queue(maxsize=256)
        self.deadline = time.monotonic() + TIMEOUT
        self.seq = 0
        self._prep_stream = None
        self.caps = None
        self.session = None
        self.session_count = 0
        self.last_used = time.monotonic()
        self.chunks = []
        self.usage = None
        self.model = None
        self.disconnected = None
        self.prompt_started = None
        self.sent_prompt_bytes = False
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
        frame = (json.dumps(dict(jsonrpc="2.0", **payload), ensure_ascii=False) + "\n").encode("utf-8")
        prompt = payload.get("method") == "session/prompt"
        if prompt:
            self.timing.update(rpc_bytes=len(frame), written_bytes=0)
        fd = self.process.stdin.fileno()
        written = 0
        with memoryview(frame) as data:
            while written < len(data):
                if self.disconnected and self.disconnected():
                    raise ConnectionResetError("client disconnected while writing ACP request")
                remaining = self.deadline - time.monotonic()
                if remaining <= 0:
                    raise Failure(504, "ACP write timed out")
                _, writable, _ = select.select([], [fd], [], min(remaining, DISCONNECT_POLL_SECONDS)
                                                if self.disconnected else remaining)
                if not writable:
                    continue
                try:
                    written += os.write(fd, data[written:])
                except BlockingIOError:
                    continue
                except BrokenPipeError:
                    raise ACPClosed("stdin") from None
                if prompt:
                    self.sent_prompt_bytes = True
                    self.timing["written_bytes"] = written

    def call(self, method, params, stage=None):
        self.timing["stage"] = stage or method
        if self.disconnected and self.disconnected():
            raise ConnectionResetError("client disconnected before ACP request")
        self.seq += 1
        request_id = self.seq
        self.send(dict(id=request_id, method=method, params=params))
        if method == "session/prompt":
            # Dispatch timestamp includes RPC serialization and pipe writes.
            # Distinguish it from time spent waiting for the first ACP text.
            self.timing["dispatch_ms"] = round((time.monotonic() - self.prompt_started) * 1000)
        client_gone = False
        while True:
            if self.disconnected and self.disconnected():
                if method != "session/prompt":
                    raise ConnectionResetError("client disconnected during ACP request")
                # Fully written prompt: cancel and drain the matching response.
                # Partial writes never reach here and require process retirement.
                client_gone = True
                self.disconnected = None
                self.deadline = min(self.deadline, time.monotonic() + 2.0)
                self.send(dict(method="session/cancel", params={"sessionId": self.session}))
            remaining = self.deadline - time.monotonic()
            if remaining <= 0:
                raise Failure(504, "ACP timed out; no retry")
            try:
                line = self.inbox.get(timeout=min(remaining, DISCONNECT_POLL_SECONDS)
                                      if self.disconnected else remaining)
            except queue.Empty:
                continue
            if line is None:
                raise ACPClosed("stdout")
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
                    if stage == "session/prompt:prepare" and self._prep_stream is not None:
                        self._prep_stream.observe(upd.get("messageId"), len(self.chunks))
                    content = upd.get("content", {})
                    if content.get("type") == "text" and isinstance(content.get("text"), str):
                        self.chunks.append(content["text"])
                        if self.prompt_started is not None and content["text"] and "first_token_ms" not in self.timing:
                            self.timing["first_token_ms"] = round((time.monotonic() - self.prompt_started) * 1000)
                continue
            if packet.get("id") == request_id:
                if client_gone:
                    terminal = packet.get("result")
                    if isinstance(terminal, dict) and terminal.get("stopReason") in ("cancelled", "end_turn", "max_tokens"):
                        self.timing["disconnect_drained"] = 1
                    raise ConnectionResetError("client disconnected during ACP prompt")
                if "error" in packet:
                    error = packet["error"]
                    known = classify_acp_error(error)
                    if known:
                        raise known
                    if (method == "session/set_config_option" and isinstance(error, dict)
                            and error.get("code") in (-32601, -32602)):
                        raise ACPOptionRejected()
                    raise Failure(502, "ACP request rejected; inspect CLI account, model or permissions")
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

    def open_session(self, cwd, deadline=None):
        self.deadline = deadline if deadline is not None else time.monotonic() + TIMEOUT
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

    def set_option(self, session, option, value, stage=None):
        if value not in self.values(option):
            raise Failure(400, "Requested model or thinking level is not available")
        if option.get("currentValue") == value:
            return session
        result = self.call("session/set_config_option",
                           {"sessionId": self.session, "configId": option["id"], "value": value}, stage=stage)
        options = result.get("configOptions") if isinstance(result, dict) else None
        if not isinstance(options, list):
            raise ACPOptionUnconfirmed()
        session = dict(session, configOptions=options)
        if not any(x.get("id") == option["id"] and x.get("currentValue") == value for x in options):
            raise ACPOptionUnconfirmed()
        return session

    def configure(self, session, model, effort, effort_optional=False):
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
            option = self.option(session, THINKING_OPTIONS)
            if not option:
                if effort_optional:
                    self.timing["effort_optional_skipped"] = 1
                    return session
                raise Failure(400, "Separate thinking selector not advertised; use a listed model ID or default effort")
            values = self.values(option)
            matches = [v for v in values if v.lower() == str(effort).lower()]
            if not matches and effort_optional:
                for fallback in ("medium", "balanced", "low"):
                    matches = [v for v in values if v.lower() == fallback]
                    if matches:
                        break
            if not matches:
                if effort_optional:
                    self.timing["effort_optional_skipped"] = 1
                    return session
                raise Failure(400, "Requested thinking level is not advertised")
            try:
                session = self.set_option(session, option, matches[0])
            except (ACPOptionRejected, ACPOptionUnconfirmed):
                if effort_optional:
                    self.timing["effort_optional_skipped"] = 1
                else:
                    raise
        return session

    def quick_preparation(self, session):
        option = self.option(session, THINKING_OPTIONS)
        values = self.values(option)
        current = (option or {}).get("currentValue")
        light = next((value for level in ("minimal", "low") for value in values
                      if value.lower() == level), None)
        if current not in values or not light or current == light:
            return None
        try:
            configured = self.set_option(session, option, light, stage="configure:preparation_effort")
        except ACPOptionRejected:
            # A structured "method not found" or "invalid params" leaves the
            # original configuration in place. Other failures still stop.
            self.timing["preparation_effort_skipped"] = 1
            return None
        active = next(item for item in configured["configOptions"] if item.get("id") == option["id"])
        self.timing["fast_preparation"] = 1
        return configured, active, current

    def prompt(self, blocks, stage, reuse):
        self.chunks.clear()
        for key in ("first_token_ms", "prompt_tokens", "cached_tokens", "rpc_bytes", "written_bytes", "dispatch_ms"):
            self.timing.pop(key, None)
        block_sizes = [len(b["text"].encode("utf-8")) for b in blocks if b["type"] == "text"]
        self.timing.update(active_prompt_blocks=len(blocks),
                           active_prompt_text_bytes=sum(block_sizes),
                           active_max_text_block_bytes=max(block_sizes, default=0))
        self.prompt_started = time.monotonic()
        result = self.call("session/prompt", {"sessionId": self.session, "prompt": blocks}, stage=stage)
        self.timing["prompt_ms"] = round((time.monotonic() - self.prompt_started) * 1000)
        self.timing["stage"] = stage + ":result"
        if not isinstance(result, dict):
            raise Failure(502, "Invalid ACP prompt result")
        usage = reported_usage(result, reuse)
        # Unscoped counters are diagnostics, never billable per-turn values.
        raw_usage = result.get("usage")
        if reuse and isinstance(raw_usage, dict):
            self.timing["reply_unscoped_acp_usage"] = {
                key: raw_usage[key] for key in (
                    "inputTokens", "outputTokens", "cachedReadTokens",
                    "cachedWriteTokens", "thoughtTokens", "totalTokens")
                if type(raw_usage.get(key)) is int and 0 <= raw_usage[key] <= 2147483647
            }
        if usage:
            self.timing["prompt_tokens"] = usage.get("prompt_tokens")
            self.timing["cached_tokens"] = usage.get("prompt_tokens_details", {}).get("cached_tokens")
        reason = result.get("stopReason")
        preparing = stage == "session/prompt:prepare"
        if preparing:
            # Never copy upstream strings, receipt text, or its expected token.
            self.timing["preparation_stop_reason"] = (
                reason if reason in ("end_turn", "max_tokens", "max_turn_requests", "refusal", "cancelled")
                else "missing" if reason is None else "unrecognized"
            )
        truncation = classify_input_truncation(reason, result.get("code"))
        if truncation:
            raise truncation
        if reason not in ("end_turn", "max_tokens"):
            raise classify_acp_error(result) or Failure(502, "ACP stopped without a completed reply")
        answer = "".join(self.chunks)
        if not answer.strip():
            if preparing:
                self.timing["preparation_receipt"] = "empty"
            raise Failure(502, "ACP returned no answer")
        check_reply_truncation(answer, self.timing)
        return answer, "length" if reason == "max_tokens" else "stop", usage

    def run(self, blocks, cwd, model=MODEL, effort=None, disconnected=None, reuse=False, deadline=None,
            preparation=None, fast_preload=False, effort_optional=False):
        self.chunks = []
        self.disconnected = disconnected
        self.prompt_started = None
        # This covers both stages of a long prompt, including a successful
        # preload followed by a closed pipe before the final turn.
        self.sent_prompt_bytes = False
        if reuse:
            if self.session is None or self.caps is None:
                raise Failure(502, "No live session to continue")
            self.deadline = deadline if deadline is not None else time.monotonic() + TIMEOUT
            self.timing = {"reused_process": True, "reused_session": True}
            caps, session = self.caps, None
        else:
            self.session = None
            self.model = None
            caps, session = self.open_session(cwd, deadline)
            self.timing["reused_session"] = False
        self.timing["stage"] = "configure"
        all_blocks = preparation[0] + blocks if preparation else blocks
        if any(b["type"] == "image" for b in all_blocks) and caps.get("image") is not True:
            raise Failure(400, "Installed ACP agent did not advertise image support")
        configure_started = time.monotonic()
        restore_effort = None
        if not reuse:
            session = self.configure(session, model, effort, effort_optional=effort_optional)
            if preparation and fast_preload:
                restore_effort = self.quick_preparation(session)
        self.timing["configure_ms"] = round((time.monotonic() - configure_started) * 1000)
        if preparation:
            prep_blocks, ack = preparation
            trace = self._prep_stream = PreparationStream()
            try:
                receipt, reason, prep_usage = self.prompt(prep_blocks, "session/prompt:prepare", reuse)
            finally:
                self._prep_stream = None
                self.timing.update(trace.diagnostics(self.chunks, ack))
            # Never splice separate ACP messages into an apparently exact ACK.
            if reason != "stop" or trace.multiple or not valid_preparation_receipt(receipt, ack):
                if reason != "stop":
                    self.timing["preparation_receipt"] = "incomplete"
                    detail = "First context turn ended at the output limit"
                else:
                    self.timing["preparation_receipt"] = "mismatch"
                    detail = ("First context turn contained multiple agent messages" if trace.multiple else
                              "First context turn returned text, but not the expected acknowledgement")
                raise Failure(502, detail + ". Reply turn skipped.",
                              "local_acp_preparation_unacknowledged")
            self.timing.update(preparation_ms=self.timing["prompt_ms"],
                               preparation_written_bytes=self.timing["written_bytes"],
                               preparation_first_text_ms=self.timing.get("first_token_ms"),
                               preparation_write_ms=self.timing.get("dispatch_ms"),
                               preparation_prompt_tokens=self.timing.get("prompt_tokens"),
                               preparation_cached_tokens=self.timing.get("cached_tokens"),
                               preparation_usage=prep_usage)
            if restore_effort:
                config, option, original = restore_effort
                restore_started = time.monotonic()
                self.set_option(config, option, original, stage="configure:restore_reply_effort")
                self.timing["preparation_effort_restore_ms"] = round((time.monotonic() - restore_started) * 1000)
        answer, reason, usage = self.prompt(blocks, "session/prompt", reuse or preparation is not None)
        self.timing["reply_usage"] = usage
        if preparation:
            usage = staged_usage(prep_usage, usage)
        # Hold the response until validation; never send a diagnostic as role speech.
        return answer, reason, self.model, usage, self.timing


def discover(cli, cwd):
    a = ACP(cli, cwd)
    try:
        caps, session = a.open_session(cwd)
        return {"capabilities": caps, "models": a.model_ids(session), "configOptions": session.get("configOptions") or []}
    finally:
        a.close()


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, cli, cwd, token, port, prompt_chunk_bytes=DEFAULT_PROMPT_CHUNK_BYTES,
                 agy_turn_bytes=DEFAULT_AGY_TURN_BYTES, stage_long_prompts=True, fast_preload=True):
        self.cli, self.cwd, self.token = cli, cwd, token
        self.prompt_chunk_bytes = prompt_chunk_bytes
        self.agy_turn_bytes = agy_turn_bytes
        self.stage_long_prompts = stage_long_prompts
        self.fast_preload = fast_preload
        self.busy = threading.Lock()
        self.pending = threading.BoundedSemaphore(MAX_PENDING)
        self.model_cache = None
        self.agent = None
        self.last_prompts = {}
        self.continuations = {}
        super().__init__(("127.0.0.1", port), Handler)

    def discard_agent(self):
        agent, self.agent = self.agent, None
        self.continuations.clear()
        if agent is not None:
            agent.close()

    def _ready_agent(self, new_session=False, start=True):
        a = self.agent
        if a is not None and (
            a.process.poll() is not None
            or (new_session and a.session_count >= MAX_SESSIONS_PER_PROCESS)
            or time.monotonic() - a.last_used > MAX_IDLE_SECONDS
        ):
            self.discard_agent()
        if self.agent is None and start:
            self.agent = ACP(self.cli, self.cwd)
        return self.agent

    def invoke(self, blocks, model=MODEL, effort=None, disconnected=None,
               conversation_id=None, messages=None, request_kind="unspecified", body_bytes=None,
               allow_delta_reuse=False, stable_prefix_hash=None, effort_optional=False,
               actor_snapshot_v1=False, actor_snapshot_guard=None, actor_snapshot_tail_bytes=None):
        # Old APKs send "decision" for the full actor, not Gemini Decisions.
        request_kind = "actor_perception" if request_kind == "decision" else request_kind
        config = (model, str(effort).lower() if effort else None)
        actor_scope = actor_snapshot_v1 and request_kind == "actor_perception"
        actor_parts = (actor_snapshot_parts(messages, actor_snapshot_guard, actor_snapshot_tail_bytes, effort_optional)
                       if actor_scope and allow_delta_reuse else None)
        actor_identity, actor_tail = actor_parts or (None, None)
        # Opted-in snapshots never fall back to generic transcript reuse, nor
        # can legacy requests accidentally consume an actor snapshot session.
        key = (request_kind, conversation_id, config, actor_scope)
        if request_kind == "actor_perception" and conversation_id:
            for old_key in list(self.continuations):
                # Do not resurrect an older session across a non-snapshot
                # perception, or a model/configuration change for this role.
                if old_key != key and old_key[0:2] == key[0:2] and old_key[3]:
                    self.continuations.pop(old_key, None)
        curr_text = blocks[0]["text"] if blocks and blocks[0].get("type") == "text" else ""
        shared_bytes = common_prefix_bytes(self.last_prompts.get(key, ""), curr_text)
        full_bytes = text_bytes(blocks)
        current_prefix = stable_system_prefix_digest(messages, explicit_hash=stable_prefix_hash)
        deadline = time.monotonic() + TIMEOUT
        for attempt in (1, 2):
            a = self._ready_agent(start=False)
            state = self.continuations.get(key)
            delta = None
            reuse_miss_reason = None
            if not a:
                reuse_miss_reason = "no_agent"
            elif not conversation_id:
                reuse_miss_reason = "no_conv_id"
            elif not state:
                reuse_miss_reason = "no_state"
            elif not allow_delta_reuse:
                reuse_miss_reason = "reuse_not_requested"
            elif actor_scope:
                if actor_identity is None:
                    reuse_miss_reason = "actor_snapshot_invalid"
                else:
                    delta, reuse_miss_reason = actor_snapshot_decision(actor_tail, state, actor_identity,
                                                                    self.agy_turn_bytes)
            elif state["turns"] >= MAX_REUSED_TURNS:
                reuse_miss_reason = "max_turns"
            elif messages:
                delta, reuse_miss_reason = chat_continuation_decision(
                    messages, state, explicit_prefix_hash=stable_prefix_hash)
            else:
                reuse_miss_reason = "no_messages"
            reused = delta is not None
            if actor_scope and not reused:
                # Even an oversized/failed replacement must not leave a
                # previously invalidated snapshot eligible for resurrection.
                self.continuations.pop(key, None)
            selected = delta if reused else blocks
            selected_bytes = text_bytes(delta) if reused else full_bytes
            try:
                reply_blocks, preparation = prompt_plan(selected, self.agy_turn_bytes,
                                                       self.stage_long_prompts, size=selected_bytes)
            except Failure as e:
                print(f"ACP input: kind={request_kind}; stage=preflight; status={e.code}; "
                      f"full_text_bytes={full_bytes}; selected_text_bytes={selected_bytes}; "
                      f"agy_turn_bytes={self.agy_turn_bytes}; written_bytes=0", flush=True)
                raise
            prompt = split_text_blocks(reply_blocks, self.prompt_chunk_bytes)
            if preparation:
                prep_blocks, ack = preparation
                preparation = (split_text_blocks(prep_blocks, self.prompt_chunk_bytes), ack)
            self.continuations.pop(key, None)
            if reused:
                a.session = state["session"]
                a.model = state["model"]
            else:
                a = self._ready_agent(new_session=True)
            status = "transport_error"
            retry = False
            try:
                result = a.run(prompt, self.cwd, model, effort, disconnected, reuse=reused, deadline=deadline,
                               preparation=preparation, fast_preload=self.fast_preload,
                               effort_optional=effort_optional)
                if not reused and reuse_miss_reason:
                    a.timing["reuse_miss_reason"] = reuse_miss_reason
                self.last_prompts.pop(key, None)
                self.last_prompts[key] = curr_text
                while (len(self.last_prompts) > MAX_SESSIONS_PER_PROCESS
                       or sum(map(sys.getsizeof, self.last_prompts.values())) > MAX_BODY):
                    del self.last_prompts[next(iter(self.last_prompts))]
                if conversation_id and result[1] == "stop":
                    saved = {"session": a.session, "model": a.model, "stable_prefix": current_prefix}
                    if actor_identity is not None:
                        # Bound the current session including replies and both
                        # staged inputs. No disk persistence and no keepalive.
                        actor_bytes = ((state["actor_bytes"] if reused else 0) + text_bytes(prompt)
                                       + (text_bytes(preparation[0]) + len(preparation[1]) if preparation else 0)
                                       + len(result[0].encode("utf-8")))
                        saved.update(actor_snapshot=actor_identity, actor_bytes=actor_bytes,
                                     actor_base_bytes=state["actor_base_bytes"] if reused else actor_bytes,
                                     actor_replies=(state["actor_replies"] if reused else 0) + 1)
                        a.timing.update(actor_session_bytes=actor_bytes,
                                        actor_session_replies=saved["actor_replies"])
                        self.continuations[key] = saved
                    elif not actor_scope and messages and messages[-1].get("role") == "user":
                        saved.update(expected=tuple(map(message_digest, messages)) + (
                            message_digest({"role": "assistant", "content": result[0]}),),
                            turns=(state["turns"] if reused else 0) + 1 + int(preparation is not None))
                        self.continuations[key] = saved
                status = "ok"
                return result
            except Failure as e:
                status = e.code
                stage = a.timing.get("stage")
                # If the optional switch cannot be confirmed, restart once
                # with regular settings only if no model turn has started.
                option_failure = isinstance(e, (ACPOptionRejected, ACPOptionUnconfirmed))
                recovery = stage == "configure:preparation_effort" and option_failure
                if recovery or (stage == "configure:restore_reply_effort" and option_failure):
                    self.fast_preload = False
                    a.timing["fast_preload_disabled"] = 1
                closed_before_handoff = isinstance(e, ACPClosed) and not a.sent_prompt_bytes
                retry = (attempt == 1 and (closed_before_handoff or (recovery and a.prompt_started is None))
                         and time.monotonic() < deadline)
                if isinstance(e, ACPClosed):
                    a.timing.update(closed_pipe=e.pipe, any_prompt_bytes_sent=int(a.sent_prompt_bytes))
                if e.code == CONFIRMED_TRUNCATION:
                    a.timing["truncation"] = "confirmed"
                if e.status >= 500:
                    stats = a.timing
                    e.diagnostics = {
                        "stage": stats.get("stage", "setup"),
                        "written_bytes": stats.get("written_bytes", 0),
                        "rpc_bytes": stats.get("rpc_bytes", 0),
                        "blocks": stats.get("active_prompt_blocks", 0),
                        "max_text_block_bytes": stats.get("active_max_text_block_bytes", 0),
                        "session_reused": int(reused),
                    }
                    for name in ("marker_bytes", "prompt_tokens", "cached_tokens",
                                 "preparation_written_bytes", "preparation_prompt_tokens",
                                 "preparation_cached_tokens", "fast_preparation", "fast_preload_disabled",
                                 "closed_pipe", "any_prompt_bytes_sent",
                                 "preparation_stop_reason", "preparation_receipt", *ACK_FIELDS):
                        if stats.get(name) is not None:
                            e.diagnostics[name] = stats[name]
                if e.code not in (CONFIRMED_TRUNCATION, SUSPECTED_TRUNCATION) or a.prompt_started is None:
                    self.discard_agent()
                if not retry:
                    raise
            except ConnectionResetError:
                status = "client_disconnected"
                # The affected key was invalidated before dispatch. Other
                # sessions survive only after the matching terminal response.
                if not a.timing.get("disconnect_drained"):
                    self.discard_agent()
                raise
            except BaseException:
                self.discard_agent()
                raise
            finally:
                stats = a.timing
                rpc_bytes = stats.get("rpc_bytes", 0)
                written_bytes = stats.get("written_bytes", 0)
                prompt_bytes = stats.get("active_prompt_text_bytes", 0)
                stats.update(shared_prefix_bytes=shared_bytes, attempt=attempt,
                             full_text_bytes=full_bytes, selected_text_bytes=selected_bytes,
                             turn_limit_bytes=self.agy_turn_bytes, staged=int(preparation is not None),
                             stable_prefix_match=int(bool(state and current_prefix and
                                 current_prefix == state.get("stable_prefix"))),
                             sent_text_bytes=prompt_bytes if rpc_bytes and rpc_bytes == written_bytes else 0,
                             prompt_blocks=stats.get("active_prompt_blocks", 0),
                             max_text_block_bytes=stats.get("active_max_text_block_bytes", 0))
                print(
                    f"ACP input: kind={request_kind}; attempt={attempt}; stage={stats.get('stage', 'setup')}; "
                    f"status={status}; retry={retry}; truncation={stats.get('truncation', 'none')}; "
                    f"marker_bytes={stats.get('marker_bytes', '-')}; "
                    f"body_bytes={body_bytes if body_bytes is not None else '-'}; full_text_bytes={full_bytes}; "
                    f"selected_text_bytes={selected_bytes}; turn_limit_bytes={self.agy_turn_bytes}; "
                    f"prompt_text_bytes={prompt_bytes}; sent_text_bytes={stats['sent_text_bytes']}; "
                    f"prompt_blocks={stats['prompt_blocks']}; "
                    f"max_text_block_bytes={stats['max_text_block_bytes']}; "
                    f"rpc_bytes={rpc_bytes}; written_bytes={written_bytes}; "
                    f"prepared={preparation is not None}; "
                    f"preparation_written_bytes={stats.get('preparation_written_bytes', 0)}; "
                    f"fast_preload_disabled={bool(stats.get('fast_preload_disabled'))}; "
                    f"shared_prefix_bytes={shared_bytes}; stable_prefix_match={bool(stats['stable_prefix_match'])}; "
                    f"reused_session={reused}; reuse_miss={reuse_miss_reason or 'none'}; "
                    f"actor_session_replies={stats.get('actor_session_replies', '-')}; "
                    f"actor_session_bytes={stats.get('actor_session_bytes', '-')}; "

                    f"closed_pipe={stats.get('closed_pipe', '-')}; "
                    f"any_prompt_bytes_sent={stats.get('any_prompt_bytes_sent', '-')}; "
                    f"disconnect_drained={bool(stats.get('disconnect_drained'))}"
                    + (f"; preparation_stop_reason={stats.get('preparation_stop_reason', '-')}; "
                       f"preparation_receipt={stats.get('preparation_receipt', '-')}"
                       if status != "ok" and "preparation_stop_reason" in stats else "")
                    + "".join(f"; {key}={stats[key]}" for key in ACK_FIELDS if key in stats),
                    flush=True,
                )
                a.last_used = time.monotonic()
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
            a = self._ready_agent(new_session=True)
            try:
                _, session = a.open_session(self.cwd)
                a.last_used = time.monotonic()
                ids = a.model_ids(session)
                a.session = None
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


def numeric_header(fields):
    return ",".join(f"{key}={value}" for key, value in fields.items() if isinstance(value, int) and value >= 0)


def bridge_diagnostic_headers(timing, input_sizes, body_bytes):
    """Measure what this bridge saw, without logging any user content."""
    composition = dict(input_sizes,
                       body_bytes=body_bytes,
                       body_other_bytes=max(0, body_bytes - sum(input_sizes.values())))
    for key in ("full_text_bytes", "selected_text_bytes", "turn_limit_bytes", "staged"):
        composition[key] = timing.get(key)
    reply_first, reply_dispatch = timing.get("first_token_ms"), timing.get("dispatch_ms")
    reply_usage = timing.get("reply_usage") or {}
    phases = {
        "prep_first_text_ms": timing.get("preparation_first_text_ms"),
        "prep_write_ms": timing.get("preparation_write_ms"),
        "prep_effort_restore_ms": timing.get("preparation_effort_restore_ms"),
        "reply_write_ms": reply_dispatch,
        "reply_wait_after_write_ms": max(0, reply_first - reply_dispatch)
        if reply_first is not None and reply_dispatch is not None else None,
        "prep_prompt_tokens": timing.get("preparation_prompt_tokens"),
        "prep_cached_tokens": timing.get("preparation_cached_tokens"),
        "reply_prompt_tokens": timing.get("prompt_tokens"),
        "reply_cached_tokens": timing.get("cached_tokens"),
        "reply_completion_tokens": reply_usage.get("completion_tokens"),
        "reply_reasoning_tokens": reply_usage.get("completion_tokens_details", {}).get("reasoning_tokens"),
        "reply_total_tokens": reply_usage.get("total_tokens"),
        "actor_session_replies": timing.get("actor_session_replies"),
        "actor_session_bytes": timing.get("actor_session_bytes"),
    }
    # Don't inflate the legacy timing header with the new counters. Loopback
    # clients that don't know the new headers can simply ignore them.
    return {"X-Lulu-Bridge-Input": numeric_header(composition),
            "X-Lulu-Bridge-Phases": numeric_header(phases)}


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(20)

    def log_message(self, *args):
        pass

    def send_json(self, status, obj, headers=None):
        raw = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(raw)

    def authorize(self):
        if not hmac.compare_digest(self.headers.get("Authorization", "").encode(), ("Bearer " + self.server.token).encode()):
            raise Failure(401, "Invalid local bridge key")

    def fail(self, e):
        try:
            self.send_json(e.status, e.response())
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
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            self.close_connection = True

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
            input_sizes = {}
            blocks = blocks_for(body, input_sizes=input_sizes)
            img_count = sum(b["type"] == "image" for b in blocks)
            conversation_id = self.headers.get("X-Lulu-Conversation-Id")
            if conversation_id and not re.fullmatch(r"[A-Za-z0-9_.:-]{1,128}", conversation_id):
                raise Failure(400, "Invalid conversation ID")
            request_kind = self.headers.get("X-Lulu-Request-Kind", "").strip().lower() or "unspecified"
            if request_kind not in ("chat", "decision", "actor_perception", "unspecified"):
                raise Failure(400, "Invalid request kind; expected chat or actor_perception")
            if not self.server.pending.acquire(blocking=False):
                raise Failure(429, "Local ACP queue full")
            queued = time.monotonic()
            common = {"id": "chatcmpl-" + uuid.uuid4().hex, "created": int(time.time()), "model": model}
            bridge_headers = {}
            disconnected = None
            if self.headers.get("X-Lulu-Cancel-On-Disconnect") == "1":
                disconnected = lambda: client_disconnected(self.connection)

            def send_chunk(delta, finish=None, usage=None, reply_usage=None):
                nonlocal stream_started
                if not stream_started:
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Connection", "close")
                    for key, value in bridge_headers.items():
                        self.send_header(key, value)
                    self.end_headers()
                    stream_started = True
                item = dict(common, object="chat.completion.chunk", choices=[{"index": 0, "delta": delta, "finish_reason": finish}])
                if usage is not None:
                    item["usage"] = usage
                if reply_usage is not None:
                    item["lulu_reply_usage"] = reply_usage
                self.wfile.write(("data: " + json.dumps(item, ensure_ascii=False) + "\n\n").encode())
                self.wfile.flush()

            try:
                if not acquire_request_lane(self.server.busy, disconnected):
                    raise Failure(429, "Local ACP queue wait exceeded; retry later")
                try:
                    if disconnected and disconnected():
                        raise ConnectionResetError("client disconnected before local ACP started")
                    started = time.monotonic()
                    allow_delta_reuse = self.headers.get("X-Lulu-Session-Reuse") == "1"
                    stable_prefix_hash = (self.headers.get("X-Lulu-Stable-Prefix-Hash") or "").strip() or None
                    effort_optional = self.headers.get("X-Lulu-Effort-Optional") == "1"
                    actor_snapshot_v1 = self.headers.get("X-Lulu-Actor-Snapshot-V1") == "1"
                    actor_snapshot_guard = self.headers.get("X-Lulu-Actor-Snapshot-Guard")
                    actor_snapshot_tail_bytes = self.headers.get("X-Lulu-Actor-Snapshot-Tail-Bytes")
                    answer, reason, actual_model, usage, timing = self.server.invoke(
                        blocks, model, effort, disconnected, conversation_id, body["messages"],
                        request_kind=request_kind, body_bytes=n, allow_delta_reuse=allow_delta_reuse,
                        stable_prefix_hash=stable_prefix_hash, effort_optional=effort_optional,
                        actor_snapshot_v1=actor_snapshot_v1, actor_snapshot_guard=actor_snapshot_guard,
                        actor_snapshot_tail_bytes=actor_snapshot_tail_bytes,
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
                "shared_prefix_bytes": timing.get("shared_prefix_bytes"),
                "sent_text_bytes": timing.get("sent_text_bytes"),
                "rpc_bytes": timing.get("rpc_bytes"),
                "written_bytes": timing.get("written_bytes"),
                "prompt_blocks": timing.get("prompt_blocks"),
                "preparation_ms": timing.get("preparation_ms"),
                "preparation_written_bytes": timing.get("preparation_written_bytes"),
                "attempt": timing.get("attempt"),
                "session_reused": int(timing.get("reused_session", False)),
            }
            bridge_headers = bridge_diagnostic_headers(timing, input_sizes, n)
            bridge_headers["X-Lulu-Bridge-Timing"] = numeric_header(elapsed)
            print("ACP input composition (bytes): " + bridge_headers["X-Lulu-Bridge-Input"] +
                  "\nACP phase metrics: " + bridge_headers["X-Lulu-Bridge-Phases"], flush=True)
            print(
                "ACP finished in %.2fs; queue=%.2fs; reused_proc=%s; reused_session=%s; reuse_miss=%s; init_ms=%s; "
                "session_ms=%s; config_ms=%s; first_token_ms=%s; prompt_ms=%s; body_kb=%.1f; images=%d; model=%s"
                % (
                    time.monotonic() - started,
                    started - queued,
                    timing.get("reused_process", False),
                    timing.get("reused_session", False),
                    timing.get("reuse_miss_reason", "none"),
                    timing.get("initialize_ms", 0),
                    timing.get("session_new_ms", "not reported"),
                    timing.get("configure_ms", "not reported"),
                    timing.get("first_token_ms", "not reported"),
                    timing.get("prompt_ms", "not reported"),
                    n / 1024.0,
                    img_count,
                    actual_model or "not reported",
                ),
                flush=True,
            )
            print("ACP usage: " + usage_text(usage), flush=True)
            if "preparation_usage" in timing:
                print(f"ACP preload: elapsed_ms={timing['preparation_ms']}; "
                      f"light_effort={bool(timing.get('fast_preparation'))}; "
                      f"option_rejected={bool(timing.get('preparation_effort_skipped'))}; "
                      + usage_text(timing["preparation_usage"]), flush=True)
            reply_usage = timing.get("reply_usage")
            print("ACP reply usage: " + usage_text(reply_usage), flush=True)
            if timing.get("reply_unscoped_acp_usage"):
                print("ACP reply raw counters (scope unverified, not per-turn): "
                      + json.dumps(timing["reply_unscoped_acp_usage"], sort_keys=True), flush=True)
            if body.get("stream"):
                send_chunk({"role": "assistant"})
                send_chunk({"content": answer})
                send_chunk({}, reason, usage, reply_usage)
                self.wfile.write(b"data: [DONE]\n\n")
                self.wfile.flush()
            else:
                response = dict(common, object="chat.completion", choices=[{"index": 0, "message": {"role": "assistant", "content": answer}, "finish_reason": reason}])
                if usage is not None:
                    response["usage"] = usage
                if reply_usage is not None:
                    response["lulu_reply_usage"] = reply_usage
                self.send_json(200, response, bridge_headers)
        except Failure as e:
            if stream_started:
                try:
                    self.wfile.write(("data: " + json.dumps(e.response()) + "\n\n").encode())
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
    for reply in (
        "无法完成该请求：输入内容被截断 <truncated 71567 bytes>",
        "无法准确回答该对话的最终请求，因为传入的对话内容在中途被截断（末尾显示 <truncated 102718 bytes>）",
        "### **无法回答**\n输入在中途被截断 <truncated 100 bytes>",
        "Your input was truncated after the last message: <escape><truncated 123 bytes></escape>",
    ):
        timing = {}
        try:
            check_reply_truncation(reply, timing)
        except Failure as e:
            assert e.status == 502 and e.code == SUSPECTED_TRUNCATION
            assert timing["truncation"] == "suspected" and timing["marker_bytes"] > 0
        else:
            raise AssertionError("truncation diagnostic accepted")
    for quote in (
        "日志里有 <truncated 123 bytes> 这个标记，意思是输入截断。",
        "输入被截断是指传输没结束，日志可能显示 <truncated 123 bytes>。",
        "The input truncation marker `<truncated 123 bytes>` means the input was truncated.",
        "我无法确认输入是否被截断，日志里只有 <truncated 123 bytes>。",
        '> Input was truncated: <truncated 123 bytes>\n\nThat is an example.',
    ):
        timing = {}
        check_reply_truncation(quote, timing)
        assert timing == {"truncation": "reply_marker", "marker_bytes": 123}
    nonce = "LULU_READY_1a2b3c"
    assert valid_preparation_receipt(nonce, nonce)
    assert valid_preparation_receipt(f"`{nonce}`", nonce)
    assert valid_preparation_receipt(f"```text\n{nonce}\n```", nonce)
    assert not valid_preparation_receipt(f"Copied: {nonce}", nonce)
    assert not valid_preparation_receipt(f"```text\n{nonce.upper()}\n```", nonce)

    # Explicit ID boundaries are authoritative. Legacy and omitted IDs stay compatible.
    test_token = "LULU_READY_0123456789abcdef"
    for ids, chunks, shape, stream, order in (
        (("one", "one"), (test_token[:11], test_token[11:]), "exact", "single", None),
        ((None, None), (test_token[:11], test_token[11:]), "exact", "legacy", None),
        (("one", None), (test_token[:11], test_token[11:]), "exact", "mixed", None),
        (("one", None, "two"), (test_token[:11], "01", test_token[13:]), "spliced", "multiple_mixed", "neither"),
        (("one", "two"), ("info", test_token), "embedded", "multiple", "last"),
        (("one", "two"), (test_token, "info"), "embedded", "multiple", "first"),
        (("one", "two"), (test_token, test_token), "repeated", "multiple", "both"),
        (("one",), ("LULU_READY_a123456789abcdef",), "wrong", "single", None),
        (("one",), ("LULU_READY_012",), "partial", "single", None),
        (("one",), ("other",), "absent", "single", None),
    ):
        trace = PreparationStream()
        for index, message_id in enumerate(ids):
            trace.observe(message_id, index)
        stats = trace.diagnostics(chunks, test_token)
        assert stats["ack_shape"] == shape and stats["ack_stream"] == stream
        assert stats["ack_chunks"] == len(chunks) and stats.get("ack_order") == order
        assert trace.multiple == (order is not None) and "LULU_READY_" not in json.dumps(stats)

    class PreparationProbe(ACP):
        def __init__(self, terminal, reply):
            self.terminal, self.reply = terminal, reply
            self.calls = []
            self.timing = {}
            self.chunks = []

        def open_session(self, cwd, deadline=None):
            self.session = "test"
            return {}, {}

        def configure(self, session, model, effort, **kwargs):
            return session

        def call(self, method, params, stage=None):
            self.calls.append(stage)
            self.chunks.append(self.reply)
            return {"stopReason": self.terminal}

        def close(self):
            pass

    secret = "private-content-must-not-reach-logs"
    for terminal, content, stop, receipt_state in (
        ("max_tokens", secret, "max_tokens", "incomplete"),
        ("end_turn", secret, "end_turn", "mismatch"),
        ("end_turn", "", "end_turn", "empty"),
        (secret, "", "unrecognized", None),
    ):
        with Server("unused-test-cli", ".", "unused-test-token", 0, agy_turn_bytes=1900) as bridge:
            probe = PreparationProbe(terminal, content)
            bridge.agent = probe
            bridge._ready_agent = lambda **kwargs: probe
            try:
                bridge.invoke([{"type": "text", "text": "汉" * 980}])
                raise AssertionError("unconfirmed preparation must not dispatch the reply")
            except Failure as e:
                assert e.status == 502
                assert e.diagnostics["preparation_stop_reason"] == stop
                assert e.diagnostics.get("preparation_receipt") == receipt_state
                assert secret not in json.dumps(e.response())
                assert "LULU_READY_" not in json.dumps(e.response())
                assert probe.calls == ["session/prompt:prepare"]
    assert "cached=0 (0.0%)" in usage_text({"prompt_tokens": 10, "prompt_tokens_details": {"cached_tokens": 0}})
    assert "cached=not reported" in usage_text({"prompt_tokens": 10})
    source = "汉🙂" * 100 + "\n" + "字" * 480
    reply, (preload, nonce) = prompt_plan([{"type": "text", "text": source}], 1900, True)
    first = preload[0]["text"].removeprefix(PREPARE_INTRO).removesuffix(PREPARE_TRAILER + nonce)
    second = reply[0]["text"].partition("\n")[2]
    assert first.endswith("\n") and first + second == source
    assert text_bytes(preload) <= 1900 and text_bytes(reply) <= 1900
    # Production-shaped ~221 KB request: preserve user content byte-for-byte
    # but remove the single-turn wrapper that told the first part to answer.
    ordered = blocks_for({"messages": [
        {"role": "system", "content": "按既有设定回复。" * 9000},
        {"role": "user", "content": "这里是最终问题。"},
    ]})
    assert CONVERSATION_HEADER in ordered[0]["text"]
    part2, (part1, ack) = prompt_plan(ordered, 190000, True)
    assert CONVERSATION_HEADER not in part1[0]["text"]
    assert "follow the supplied system/developer instructions" in part2[0]["text"]
    assert part1[0]["text"].count(ack) == 1 and part1[0]["text"].splitlines()[-1] == ack
    assert (part1[0]["text"].removeprefix(PREPARE_INTRO).removesuffix(PREPARE_TRAILER + ack)
            + part2[0]["text"].partition("\n")[2]) == ordered[0]["text"].removeprefix(CONVERSATION_HEADER)
    assert all(text_bytes(turn) <= 190000 for turn in (part1, part2))
    assert prompt_plan(ordered, 300000, True) == (ordered, None)
    for count in (190000, 190001, 221804, 310000, 379000):
        source = "汉🙂" * (count // 7) + "x" * (count % 7)
        original = [{"type": "text", "text": source}]
        tail, stage = prompt_plan(original, 190000, True)
        if count <= 190000:
            assert stage is None and tail == original
            continue
        head, receipt = stage
        assert max(text_bytes(head), text_bytes(tail)) <= 190000
        assert (head[0]["text"].removeprefix(PREPARE_INTRO).removesuffix(PREPARE_TRAILER + receipt)
                + tail[0]["text"].partition("\n")[2]) == source
    # Different live tails in the same bucket can reuse identical preparation.
    def prep_for(tail):
        return prompt_plan([{"type": "text", "text": "a" * 221804 + tail}], 190000, True)[1]
    assert prep_for("末尾") == prep_for("末尾更新")
    assert classify_acp_error({"data": {"code": "input_truncated"}}).code == CONFIRMED_TRUNCATION
    assert classify_acp_error({"data": {"message": "input_truncated"}}) is None
    assert classify_input_truncation("max_tokens") is None
    prior = [{"role": "system", "content": "persona"}, {"role": "user", "content": "hello"},
             {"role": "assistant", "content": "answer"}]
    expected = tuple(map(message_digest, prior))
    next_msg = {"role": "user", "content": "next"}
    delta = continuation_blocks(prior + [next_msg], expected)
    assert "next" in delta[0]["text"] and "persona" not in delta[0]["text"]
    assert continuation_blocks([dict(prior[0], content="updated")] + prior[1:] + [next_msg], expected) is None
    assert continuation_blocks(prior[1:] + [next_msg], expected) is None
    assert reported_usage({"usage": {"cachedReadTokens": 100}}, reused_session=True) is None
    assert reported_usage({"_meta": {"usageMetadata": {
        "promptTokenCount": 900, "cachedContentTokenCount": 700,
        "candidatesTokenCount": 20}}}, reused_session=True) == {
            "prompt_tokens": 900, "prompt_tokens_details": {"cached_tokens": 700},
            "completion_tokens": 20}
    class DrainProbe(ACP):
        def __init__(self, terminal):
            self.inbox = queue.Queue()
            self.inbox.put(json.dumps({"id": 1, "result": {"stopReason": terminal}}))
            self.seq = 0
            self.session = "test-session"
            self.timing = {}
            self.prompt_started = time.monotonic()
            self.deadline = time.monotonic() + 10
            self.sent = []
            checks = iter((False, True))
            self.disconnected = lambda: next(checks, True)
        def send(self, payload):
            self.sent.append(payload)
    for terminal in ("cancelled", "unexpected"):
        probe = DrainProbe(terminal)
        try:
            probe.call("session/prompt", {"sessionId": probe.session})
            raise AssertionError("disconnected request must not return an answer")
        except ConnectionResetError:
            assert bool(probe.timing.get("disconnect_drained")) == (terminal == "cancelled")
            assert probe.sent[-1] == {"method": "session/cancel", "params": {"sessionId": "test-session"}}

    assert reported_usage({"usageMetadata": {"cachedContentTokenCount": 0}}, reused_session=True) == {"prompt_tokens_details": {"cached_tokens": 0}}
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
    mixed = [{"type": "text", "text": "a岸🙂" * 10}, p[1], {"type": "text", "text": "中文"}]
    split = split_text_blocks(mixed, 5)
    assert all(text_bytes([b]) <= 5 for b in split)
    assert coalesce_text_blocks(split) == mixed
    assert split_text_blocks(mixed, 0) == mixed
    for bad in ["https://example.com/a.png", "data:image/jpeg;base64," + png]:
        try:
            blocks_for({"messages": [{"role": "user", "content": [{"type": "image_url", "image_url": {"url": bad}}]}]})
        except Failure:
            pass
        else:
            raise AssertionError("invalid image accepted")
    explicit_hash = "a" * 64
    chat_t1 = [
        {"role": "system", "content": ("人设与规则内容。" * 30) + "\n【近期原始时间线】\n旧召回"},
        {"role": "user", "content": "第一句"},
    ]
    chat_answer = {"role": "assistant", "content": "答完了"}
    next_turn = {"role": "user", "content": "下一句"}

    class FakeAgent:
        model = MODEL
        session = None

        def __init__(self):
            self.calls = []

        def run(self, blocks, *args, **kwargs):
            prep = kwargs["preparation"]
            reply_usage = reported_usage({"usageMetadata": {
                "promptTokenCount": 800, "cachedContentTokenCount": 0, "candidatesTokenCount": 19,
                "thoughtsTokenCount": 7, "totalTokenCount": 826,
            }}, reused_session=kwargs["reuse"] or prep is not None)
            self.timing = dict(first_token_ms=49, dispatch_ms=3, prompt_ms=58, reused_session=kwargs["reuse"],
                               prompt_tokens=800, cached_tokens=0, reply_usage=reply_usage)
            if prep:
                self.timing.update(preparation_ms=18, preparation_first_text_ms=10,
                                   preparation_write_ms=2, preparation_prompt_tokens=230,
                                   preparation_cached_tokens=180, preparation_effort_restore_ms=1,
                                   preparation_usage={"prompt_tokens": 230, "prompt_tokens_details": {"cached_tokens": 180}})
            self.calls.append((blocks, kwargs["reuse"], prep, kwargs["fast_preload"]))
            self.session = "acp-test"
            # Fake the exact same helper used by a real staged session: a
            # metric missing in either stage cannot masquerade as the total.
            usage = staged_usage(self.timing["preparation_usage"], reply_usage) if prep else reply_usage
            return chat_answer["content"], "stop", MODEL, usage, self.timing

        def close(self):
            pass

    with Server("unused-test-cli", ".", "unused-test-token", 0) as bridge:
        agent = FakeAgent()
        bridge.agent = agent
        bridge._ready_agent = lambda **kwargs: agent
        def invoke_test(messages, key):
            return bridge.invoke(blocks_for({"messages": messages}), conversation_id=key,
                                 request_kind="chat", messages=messages, allow_delta_reuse=True,
                                 stable_prefix_hash=explicit_hash)
        assert bridge.stage_long_prompts and bridge.fast_preload
        assert invoke_test(chat_t1, "append")[1] == "stop"
        assert invoke_test(chat_t1 + [chat_answer, next_turn], "append")[1] == "stop"
        prompt, reused, _, fast = agent.calls[-1]
        assert reused and fast and "旧召回" not in str(prompt) and "下一句" in str(prompt)

        for key, changed, required in (
            ("new-memory", [dict(chat_t1[0], content=chat_t1[0]["content"].replace("旧召回", "新召回")), chat_t1[1], chat_answer, next_turn], "新召回"),
            ("edit", [chat_t1[0], dict(chat_t1[1], content="修改后的历史"), chat_answer, next_turn], "修改后的历史"),
            ("recall", [chat_t1[0], chat_answer, next_turn], "下一句"),
            ("unverified-suffix", chat_t1 + [chat_answer, {"role": "user", "content": "补充消息"}, next_turn], "补充消息"),
        ):
            assert invoke_test(chat_t1, key)[1] == "stop"
            assert invoke_test(changed, key)[1] == "stop"
            prompt, reused, _, _ = agent.calls[-1]
            assert not reused and required in str(prompt)
            if key == "recall":
                assert "第一句" not in str(prompt)

        # Legacy background label must share the actor namespace, but a
        # changed snapshot must always be sent fresh, never silently reused.
        actor = lambda msgs, kind, allow: bridge.invoke(
            blocks_for({"messages": msgs}), conversation_id="actor-test",
            request_kind=kind, messages=msgs, allow_delta_reuse=allow,
            stable_prefix_hash=explicit_hash)
        actor(chat_t1, "decision", True)
        actor(chat_t1 + [chat_answer, next_turn], "actor_perception", True)
        assert agent.calls[-1][1]
        actor(chat_t1, "actor_perception", True)
        actor(chat_t1 + [chat_answer, next_turn], "actor_perception", False)
        assert not agent.calls[-1][1]
        def actor_snapshot(key, protected, live, guard=explicit_hash, tail_bytes=None,
                           system="固定角色人设与权限", kind="actor_perception", use_v1=True):
            req = [{"role": "system", "content": system},
                   {"role": "user", "content": protected + live}]
            result = bridge.invoke(blocks_for({"messages": req}), conversation_id=key,
                                   request_kind=kind, messages=req, allow_delta_reuse=True,
                                   stable_prefix_hash=explicit_hash, actor_snapshot_v1=use_v1,
                                   actor_snapshot_guard=guard,
                                   actor_snapshot_tail_bytes=tail_bytes if tail_bytes is not None
                                   else str(len(live.encode("utf-8"))))
            assert result[1] == "stop"
            prompt, reused, _, _ = agent.calls[-1]
            assert live in "".join(block["text"] for block in prompt)
            return reused, result[-1]
        protected, old, fresh = "不可丢失的新旧记忆、已送达聊天片段。\n", "第一轮现场", "第二轮现场🙂"
        assert not actor_snapshot("snapshot", protected, old, kind="decision")[0]
        assert actor_snapshot("snapshot", protected, fresh)[0]
        assert protected.strip() not in str(agent.calls[-1][0]) and old not in str(agent.calls[-1][0])
        # Even with the advisory stable hint and client guard unchanged, a
        # changed protected user prefix, changed system, or revoked source
        # guard all force a full newly assembled session.
        for key, change in (("recalled", {"protected":"修订历史与重新召回的记忆\n"}),
                            ("withdrawn", {"guard":"b"*64}),
                            ("persona", {"system":"用户正确修改过的角色设定"}),
                            ("utf8", {"tail_bytes":str(len(fresh.encode("utf-8")) - 1)}),
                            ("bad_guard", {"guard":"invalid"})):
            assert not actor_snapshot(key, protected, old)[0]
            parameters = {"protected": protected, "live": fresh, **change}
            resumed, stats = actor_snapshot(key, **parameters)
            assert not resumed and parameters["protected"].strip() in str(agent.calls[-1][0])
            assert stats["reuse_miss_reason"] in ("actor_snapshot_changed", "actor_snapshot_invalid")
            if key in ("utf8", "bad_guard"):
                assert not actor_snapshot(key, protected, old)[0]

        assert not actor_snapshot("actor-cap", protected, old)[0]
        for i in range(1, MAX_ACTOR_REPLIES):
            resumed, stats = actor_snapshot("actor-cap", protected, fresh + str(i))
            assert resumed and stats["actor_session_replies"] == i + 1
        resumed, stats = actor_snapshot("actor-cap", protected, fresh)
        assert not resumed and stats["reuse_miss_reason"] == "actor_turn_cap"
        assert stats["actor_session_replies"] == 1

        oversized_delta = "x" * 90_000
        assert not actor_snapshot("size-cap", protected, old)[0]
        assert actor_snapshot("size-cap", protected, oversized_delta)[0]
        resumed, stats = actor_snapshot("size-cap", protected, oversized_delta)
        assert not resumed and stats["reuse_miss_reason"] == "actor_byte_cap"

        assert not actor_snapshot("scope", protected, old)[0]
        assert not actor_snapshot("scope", protected, fresh, use_v1=False)[0]
        assert not actor_snapshot("scope", protected, old)[0]

        # Bootstrap can still use default prep; a short verified delta does not stage.
        long_protected = "记忆资料\n"*17_000
        req_long = [{"role": "system", "content": "角色设定"*1000},
                    {"role": "user", "content": long_protected + old}]
        r = bridge.invoke(blocks_for({"messages": req_long}), conversation_id="long-snapshot",
                          request_kind="actor_perception", messages=req_long, allow_delta_reuse=True,
                          actor_snapshot_v1=True, actor_snapshot_guard=explicit_hash,
                          actor_snapshot_tail_bytes=str(len(old.encode("utf-8"))))
        assert r[-1]["actor_session_replies"] == 1 and agent.calls[-1][2] is not None and agent.calls[-1][3]
        assert actor_snapshot("long-snapshot", long_protected, fresh, system=req_long[0]["content"])[0]
        assert agent.calls[-1][2] is None

        repeated = [{"type": "text", "text": "人设\n" * 3000}]
        first_plan = prompt_plan(repeated, 15000, True)
        assert first_plan == prompt_plan(repeated, 15000, True)
        assert first_plan[1] is not None

        large = [dict(chat_t1[0], content="我。\n" * 380), next_turn]
        bridge.agy_turn_bytes = 1900
        assert invoke_test(large, "staged")[1] == "stop"
        assert agent.calls[-1][2] is not None and agent.calls[-1][3]

        # Exercise actual authenticated HTTP JSON/SSE headers without hitting a
        # real model. A large HTTP body alone must not stage a model call.
        import urllib.request
        bridge.agy_turn_bytes = DEFAULT_AGY_TURN_BYTES
        worker = threading.Thread(target=bridge.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True)
        worker.start()
        try:
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            for staged in (False, True):
                system = "人" * (70_000 if staged else 38_450)
                messages = [{"role": "system", "content": system},
                            {"role": "developer", "content": "规则"},
                            {"role": "assistant", "content": "之前"},
                            {"role": "user", "content": [
                                {"type": "text", "text": "看看🙂"},
                                {"type": "image_url", "image_url": {"url": "data:image/png;base64," + png}},
                            ]}]
                body = json.dumps({"model": MODEL, "messages": messages, "stream": staged},
                                  ensure_ascii=not staged).encode("utf-8")
                assert len(body) > DEFAULT_AGY_TURN_BYTES
                req = urllib.request.Request(f"http://127.0.0.1:{bridge.server_port}/v1/chat/completions",
                                             data=body,
                                             headers={"Authorization": "Bearer unused-test-token",
                                                      "Content-Type": "application/json"})
                with opener.open(req, timeout=3) as res:
                    raw = res.read().decode("utf-8")
                    assert res.status == 200 and chat_answer["content"] in raw
                    result = json.loads([line[6:] for line in raw.splitlines() if line.startswith("data: {")][-1]) if staged else json.loads(raw)
                    explicit_usage = result["lulu_reply_usage"]
                    assert explicit_usage == {"prompt_tokens": 800, "completion_tokens": 19, "total_tokens": 826,
                                              "prompt_tokens_details": {"cached_tokens": 0},
                                              "completion_tokens_details": {"reasoning_tokens": 7}}
                    assert result["usage"]["prompt_tokens"] == (1030 if staged else 800)
                    assert ("completion_tokens" in result["usage"]) is not staged
                    def header(name):
                        return {key: int(val) for key, val in
                                (pair.split("=") for pair in res.headers[name].split(","))}
                    sizes = header("X-Lulu-Bridge-Input")
                    assert sizes["body_bytes"] == len(body)
                    role_sizes = {m["role"] + "_text_bytes": len(_message_text(m).encode("utf-8")) for m in messages}
                    assert all(sizes[k] == v for k, v in role_sizes.items())
                    assert sizes["image_base64_bytes"] == len(png)
                    assert sizes["body_other_bytes"] == len(body) - sum(role_sizes.values()) - len(png)
                    assert sizes["staged"] == int(staged)
                    assert sizes["selected_text_bytes"] == sizes["full_text_bytes"]
                    assert (sizes["selected_text_bytes"] > sizes["turn_limit_bytes"]) == staged
                    timing = header("X-Lulu-Bridge-Timing")
                    assert timing["first_text"] == 49
                    assert ("preparation_ms" in timing) == staged
                    phases = header("X-Lulu-Bridge-Phases")
                    assert phases["reply_write_ms"] == 3 and phases["reply_wait_after_write_ms"] == 46
                    assert phases["reply_prompt_tokens"] == 800 and phases["reply_cached_tokens"] == 0
                    assert phases["reply_completion_tokens"] == 19 and phases["reply_reasoning_tokens"] == 7
                    assert phases["reply_total_tokens"] == 826
                    assert ("prep_write_ms" in phases) == staged
                    if staged:
                        assert phases["prep_prompt_tokens"] == 230 and phases["prep_cached_tokens"] == 180
                        assert phases["prep_effort_restore_ms"] == 1
                    assert (agent.calls[-1][2] is not None) == staged

            for i, actual_guard in enumerate((explicit_hash, explicit_hash, "c" * 64), start=1):
                tail = "刷新场景" + str(i)
                guarded = [{"role": "system", "content": "固定人设和规则"},
                           {"role": "user", "content": "复用前须逐字验证这条旧消息。\n" + tail}]
                req = urllib.request.Request(
                    f"http://127.0.0.1:{bridge.server_port}/v1/chat/completions",
                    data=json.dumps({"model": MODEL, "messages": guarded}).encode("utf-8"),
                    headers={"Authorization": "Bearer unused-test-token", "Content-Type": "application/json",
                             "X-Lulu-Request-Kind": "actor_perception",
                             "X-Lulu-Conversation-Id": "http-snapshot",
                             "X-Lulu-Session-Reuse": "1", "X-Lulu-Actor-Snapshot-V1": "1",
                             "X-Lulu-Actor-Snapshot-Guard": actual_guard,
                             "X-Lulu-Actor-Snapshot-Tail-Bytes": str(len(tail.encode("utf-8")))})
                with opener.open(req, timeout=3) as res:
                    assert res.status == 200
                    assert json.load(res)["lulu_reply_usage"]["completion_tokens"] == 19
                    assert ("session_reused=1" in res.headers["X-Lulu-Bridge-Timing"]) == (i == 2)
                    phase = res.headers["X-Lulu-Bridge-Phases"]
                    assert "actor_session_replies=" + ("2" if i == 2 else "1") in phase
                active_wire = str(agent.calls[-1][0])
                assert tail in active_wire
                assert ("旧消息" in active_wire) == (i != 2)
        finally:
            bridge.shutdown()
            worker.join(timeout=3)

    print("V" + VERSION + " SELF TEST: PASS (disconnect, UTF-8 blocks, quota classification, truncation, cache, chat-reuse, actor-snapshot, usage, image)")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--models", action="store_true", help="Read actual session model IDs and options")
    parser.add_argument("--rotate-key", action="store_true", help="Replace exposed local bridge key before starting")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--probe", action="store_true", help="Check ACP protocol and declared image capability without prompting")
    parser.add_argument("--prompt-chunk-bytes", type=int, default=DEFAULT_PROMPT_CHUNK_BYTES, metavar="BYTES",
                        help="Maximum ACP text block bytes (default: %(default)s; 0: coalesced)")
    parser.add_argument("--agy-turn-bytes", type=int, default=DEFAULT_AGY_TURN_BYTES, metavar="BYTES",
                        help="Local text budget per ACP turn (default: %(default)s; 0: disable)")
    parser.add_argument("--stage-long-prompts", action=argparse.BooleanOptionalAction, default=True,
                        help="Allow one extra model turn to stage long context before answering (default: enabled)")
    parser.add_argument("--fast-preload", action=argparse.BooleanOptionalAction, default=True,
                        help="Use an advertised low thinking level for a new session's acknowledgement only (default: enabled)")
    args = parser.parse_args()
    if args.prompt_chunk_bytes != 0 and args.prompt_chunk_bytes < 1024:
        parser.error("--prompt-chunk-bytes must be 0 or at least 1024")
    if args.agy_turn_bytes < 0:
        parser.error("--agy-turn-bytes must be >= 0")
    if args.agy_turn_bytes == 0:
        args.stage_long_prompts = False
        args.fast_preload = False
    if not args.stage_long_prompts:
        args.fast_preload = False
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
    print("Bridge v" + VERSION + ": append-only sessions with X-Lulu-Conversation-Id and X-Lulu-Request-Kind; " + MODEL + " keeps CLI default")
    print("ACP max bytes per text block: " + (str(args.prompt_chunk_bytes) if args.prompt_chunk_bytes else "coalesced"))
    print(f"ACP bytes per turn: {args.agy_turn_bytes or 'unlimited'}. Staged long prompts: {args.stage_long_prompts}")
    if args.fast_preload:
        print("ACP fast preload enabled for new sessions with a confirmed low thinking option.")
    print("Do not share the local key. Ctrl+C to stop.", flush=True)
    with Server(cli, cwd, token, args.port, args.prompt_chunk_bytes,
                agy_turn_bytes=args.agy_turn_bytes, stage_long_prompts=args.stage_long_prompts,
                fast_preload=args.fast_preload) as server:
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
