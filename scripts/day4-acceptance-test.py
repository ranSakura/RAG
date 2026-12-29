#!/usr/bin/env python3
"""RAG knowledge-base Day 4 acceptance test.

Verifies the Day 4 chat slice end to end:
  health -> auth -> READY document -> sessions -> non-stream chat -> citations ->
  multi-turn message persistence -> default SSE stream -> stream=true SSE ->
  no-evidence refusal (non-stream + stream) -> session permissions and validation.

Only the Python standard library is required. Run from the repository root
with the application already running:
  python -X utf8 scripts/day4-acceptance-test.py
"""

from __future__ import annotations

import argparse
import json
import secrets
import time
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path


def load_dotenv(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.exists():
        return values
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip().strip('"').strip("'")
    return values


class Runner:
    def __init__(self, base_url: str) -> None:
        self.base_url = base_url.rstrip("/")
        self.passed = 0
        self.failed = 0

    def check(self, name: str, condition: bool, detail: str = "") -> None:
        if condition:
            self.passed += 1
            print(f"[PASS] {name}" + (f" — {detail}" if detail else ""))
        else:
            self.failed += 1
            print(f"[FAIL] {name}" + (f" — {detail}" if detail else ""))

    def _send(self, method: str, path: str, *, token: str | None = None,
              payload: dict | None = None, raw_body: bytes | None = None,
              content_type: str | None = None, accept: str | None = None,
              timeout: float = 60.0) -> tuple[int, dict[str, str], str]:
        headers: dict[str, str] = {}
        data: bytes | None = None
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if accept:
            headers["Accept"] = accept
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        elif raw_body is not None:
            data = raw_body
            if content_type:
                headers["Content-Type"] = content_type
        request = urllib.request.Request(self.base_url + path, data=data,
                                         headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, dict(response.headers.items()), response.read().decode(
                    "utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            return exc.code, dict(exc.headers.items()), exc.read().decode("utf-8", errors="replace")

    def request(self, method: str, path: str, *, token: str | None = None,
                payload: dict | None = None, timeout: float = 60.0) -> tuple[int, dict | None, str]:
        status, _, text = self._send(method, path, token=token, payload=payload, timeout=timeout)
        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            parsed = None
        return status, parsed, text

    def sse(self, path: str, token: str | None, payload: dict) -> tuple[int, dict[str, str], str]:
        return self._send("POST", path, token=token, payload=payload,
                          accept="text/event-stream", timeout=90.0)

    def upload(self, kb_id: int, token: str, filename: str, content: bytes,
               content_type: str = "text/markdown") -> dict:
        boundary = "----RAGDay4" + secrets.token_hex(12)
        head = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: {content_type}\r\n\r\n"
        ).encode("utf-8")
        tail = f"\r\n--{boundary}--\r\n".encode("utf-8")
        status, headers, text = self._send(
            "POST", f"/api/v1/knowledge-bases/{kb_id}/documents", token=token,
            raw_body=head + content + tail,
            content_type=f"multipart/form-data; boundary={boundary}", timeout=30.0,
        )
        try:
            body = json.loads(text)
        except json.JSONDecodeError:
            body = {}
        return (body or {}).get("data") or {}


def result_data(body: dict | None) -> dict:
    return (body or {}).get("data") or {}


def parse_sse(text: str) -> list[tuple[str, dict]]:
    normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    events: list[tuple[str, dict]] = []
    for block in normalized.split("\n\n"):
        if not block.strip():
            continue
        name = "message"
        data_lines: list[str] = []
        for line in block.split("\n"):
            if not line or line.startswith(":"):
                continue
            field, _, value = line.partition(":")
            if field == "event":
                name = value.strip()
            elif field == "data":
                data_lines.append(value.lstrip(" "))
        if not data_lines:
            continue
        raw = "\n".join(data_lines)
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError:
            payload = {"_raw": raw}
        events.append((name, payload))
    return events


def register_and_login(runner: Runner, username: str, password: str) -> str | None:
    runner.request("POST", "/api/v1/auth/register",
                   payload={"username": username, "password": password})
    _, body, _ = runner.request("POST", "/api/v1/auth/login",
                                payload={"username": username, "password": password})
    token = result_data(body).get("token")
    return token if isinstance(token, str) and token else None


def wait_for_document(runner: Runner, token: str, document_id: int,
                      timeout: float) -> dict:
    detail: dict = {}
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        _, body, _ = runner.request(
            "GET", f"/api/v1/documents/{document_id}", token=token, timeout=15.0)
        if body is not None and body.get("code") == 0:
            detail = result_data(body)
            if detail.get("status") in {"READY", "FAILED"}:
                return detail
        time.sleep(0.3)
    return detail


def create_kb(runner: Runner, token: str, name: str) -> int | None:
    _, body, _ = runner.request(
        "POST", "/api/v1/knowledge-bases", token=token,
        payload={"name": name, "description": name, "visibility": "PRIVATE"})
    value = result_data(body).get("id")
    return value if isinstance(value, int) else None


def create_session(runner: Runner, token: str, kb_id: int,
                   title: str | None = None) -> tuple[dict, int | None, dict | None]:
    payload = {}
    if title is not None:
        payload["title"] = title
    status, body, _ = runner.request(
        "POST", f"/api/v1/knowledge-bases/{kb_id}/chat-sessions",
        token=token, payload=payload)
    data = result_data(body)
    value = data.get("id")
    return data, value if isinstance(value, int) else None, body


def list_messages(runner: Runner, token: str, session_id: int) -> dict:
    _, body, _ = runner.request(
        "GET", f"/api/v1/chat-sessions/{session_id}/messages?page=1&size=100", token=token)
    return result_data(body)


def retrieval_hits(runner: Runner, token: str, kb_id: int, query: str) -> list[dict]:
    _, body, _ = runner.request(
        "POST", f"/api/v1/knowledge-bases/{kb_id}/retrieval", token=token,
        payload={"query": query, "topK": 5, "mode": "HYBRID"})
    return result_data(body).get("hits") or []


def check_citations_match_retrieval(citations: list[dict], hits: list[dict]) -> bool:
    for citation in citations:
        ref = citation.get("refNo")
        if not isinstance(ref, int) or ref < 1 or ref > len(hits):
            return False
        match = hits[ref - 1]
        if citation.get("chunkId") != match.get("chunkId"):
            return False
        if citation.get("documentId") != match.get("documentId"):
            return False
    return True


def parse_json_body(text: str) -> dict | None:
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        return None


def main() -> int:
    parser = argparse.ArgumentParser(description="RAG Day 4 acceptance test")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--timeout", type=float, default=45.0)
    args = parser.parse_args()
    runner = Runner(args.base_url)

    project_root = Path(__file__).resolve().parent.parent
    dotenv = load_dotenv(project_root / ".env")
    refusal_text = dotenv.get("CHAT_REFUSAL_TEXT") or "知识库中没有足够依据"

    stamp = datetime.now().strftime("%m%d%H%M%S") + secrets.token_hex(2)
    password = "RagPass123!"
    owner_name = "day4_" + stamp
    other_name = "day4b_" + stamp
    marker = f"Day4Marker{stamp}"

    status, body, _ = runner.request("GET", "/actuator/health", timeout=args.timeout)
    runner.check(
        "Actuator health is UP",
        status == 200 and isinstance(body, dict) and body.get("status") == "UP",
        f"http={status}",
    )
    status, _, raw = runner.request("GET", "/v3/api-docs", timeout=args.timeout)
    runner.check(
        "OpenAPI exposes chat session and message endpoints",
        status == 200
        and "/knowledge-bases/{kbId}/chat-sessions" in raw
        and "/chat-sessions/{sessionId}/messages" in raw,
        f"http={status}",
    )

    owner_token = register_and_login(runner, owner_name, password)
    runner.check("Owner can register and login", bool(owner_token))
    other_token = register_and_login(runner, other_name, password)
    runner.check("Second user can register and login", bool(other_token))
    if not owner_token:
        print("FATAL: owner token missing")
        return 1

    kb_id = create_kb(runner, owner_token, f"Day4 Acceptance {stamp}")
    runner.check("Create PRIVATE knowledge base", isinstance(kb_id, int), f"kbId={kb_id}")
    if not isinstance(kb_id, int):
        print("FATAL: KB creation failed")
        return 1
    empty_kb_id = create_kb(runner, owner_token, f"Day4 Empty {stamp}")
    runner.check("Create empty knowledge base for refusal tests",
                 isinstance(empty_kb_id, int), f"kbId={empty_kb_id}")
    if not isinstance(empty_kb_id, int):
        print("FATAL: empty KB creation failed")
        return 1

    markdown = (
        "# 秒杀系统\n\n"
        "## 一致性与补偿\n\n"
        f"{marker} Redis 与 Lua 原子预扣库存，防止超卖；RabbitMQ 异步落库，"
        "数据库用条件扣减与唯一索引兜底，失败时补偿与重试，最终一致。\n\n"
        "## 检索与问答\n\n"
        f"{marker} 检索使用 BM25 与 kNN 融合的 RRF 排序，只返回 READY 文档的分块，"
        "引用编号从 1 开始，对应实际命中的来源。\n"
    ).encode("utf-8")
    filename = f"day4-acceptance-{stamp}.md"
    upload = runner.upload(kb_id, owner_token, filename, markdown)
    document_id = upload.get("documentId")
    runner.check("Markdown upload returns a documentId", isinstance(document_id, int),
                 f"doc={document_id}")
    if not isinstance(document_id, int):
        print("FATAL: upload failed")
        return 1
    detail = wait_for_document(runner, owner_token, document_id, args.timeout)
    runner.check(
        "Markdown document becomes READY",
        detail.get("status") == "READY" and int(detail.get("chunkCount") or 0) >= 1,
        f"status={detail.get('status')} chunks={detail.get('chunkCount')} error={detail.get('errorMessage')}",
    )
    if detail.get("status") != "READY":
        print("FATAL: document is not READY")
        return 1

    session, session_id, session_body = create_session(runner, owner_token, kb_id)
    runner.check(
        "Create chat session with default title",
        session_id is not None and session.get("kbId") == kb_id
        and session.get("title") == "新对话"
        and (session_body or {}).get("code") == 0,
        f"sessionId={session_id} title={session.get('title')}",
    )
    if session_id is None:
        print("FATAL: session creation failed")
        return 1
    custom_session, custom_session_id, _ = create_session(
        runner, owner_token, kb_id, "  Day4 自定义会话  ")
    runner.check(
        "Custom session title is trimmed",
        custom_session_id is not None and custom_session.get("title") == "Day4 自定义会话",
        f"title={custom_session.get('title')}",
    )

    status, body, _ = runner.request(
        "GET", f"/api/v1/knowledge-bases/{kb_id}/chat-sessions?page=1&size=20",
        token=owner_token)
    sessions_page = result_data(body)
    session_ids = [item.get("id") for item in (sessions_page.get("records") or [])]
    runner.check(
        "Session list contains the created sessions",
        status == 200 and body is not None and body.get("code") == 0
        and sessions_page.get("total") is not None
        and session_id in session_ids,
        f"total={sessions_page.get('total')} ids={session_ids}",
    )

    if other_token:
        _, other_body, _ = runner.request(
            "POST", f"/api/v1/knowledge-bases/{kb_id}/chat-sessions", token=other_token,
            payload={"title": "forbidden"})
        runner.check(
            "Non-owner cannot create a session in a private KB (4030)",
            other_body is not None and other_body.get("code") == 4030,
            f"code={other_body.get('code') if other_body else None}",
        )
        _, other_body, _ = runner.request(
            "GET", f"/api/v1/chat-sessions/{session_id}/messages?page=1&size=20",
            token=other_token)
        runner.check(
            "Non-owner cannot read another user's session messages (4030)",
            other_body is not None and other_body.get("code") == 4030,
            f"code={other_body.get('code') if other_body else None}",
        )
        _, other_body, _ = runner.request(
            "POST", f"/api/v1/chat-sessions/{session_id}/messages?stream=false",
            token=other_token,
            payload={"question": "可以读这个会话吗"})
        runner.check(
            "Non-owner cannot ask in another user's session (4030)",
            other_body is not None and other_body.get("code") == 4030,
            f"code={other_body.get('code') if other_body else None}",
        )
        status, headers, text = runner.sse(
            f"/api/v1/chat-sessions/{session_id}/messages?stream=true",
            other_token, {"question": "可以读这个会话吗"})
        denied = parse_json_body(text)
        runner.check(
            "Non-owner SSE request is rejected synchronously with 4030 JSON",
            status == 200 and denied is not None and denied.get("code") == 4030
            and "text/event-stream" not in headers.get("Content-Type", ""),
            f"code={denied.get('code') if denied else None}",
        )
    else:
        runner.check("Session permission checks", False, "no second-user token")

    _, body, _ = runner.request(
        "POST", f"/api/v1/chat-sessions/{session_id}/messages?stream=false",
        token=owner_token, payload={"question": "   "})
    runner.check(
        "Blank chat question is rejected (4001)",
        body is not None and body.get("code") == 4001,
        f"code={body.get('code') if body else None}",
    )

    q1 = "Redis 预扣库存如何防止超卖"
    hits1 = retrieval_hits(runner, owner_token, kb_id, q1)
    status, body, _ = runner.request(
        "POST", f"/api/v1/chat-sessions/{session_id}/messages?stream=false",
        token=owner_token, payload={"question": q1, "topK": 5})
    first = result_data(body)
    first_citations = first.get("citations") or []
    runner.check(
        "Non-stream chat returns a mock answer with citations",
        status == 200 and body is not None and body.get("code") == 0
        and bool(first.get("answer")) and "[1]" in (first.get("answer") or "")
        and isinstance(first.get("userMessageId"), int)
        and isinstance(first.get("assistantMessageId"), int)
        and isinstance(first.get("latencyMs"), int)
        and bool(first.get("usage")),
        f"answer={first.get('answer')} citations={len(first_citations)}",
    )
    runner.check(
        "Non-stream citations point to valid retrieval sources",
        bool(first_citations)
        and all(c.get("chunkId", "").startswith(f"{document_id}:") for c in first_citations)
        and check_citations_match_retrieval(first_citations, hits1)
        and int((first.get("usage") or {}).get("promptTokens") or 0) > 0
        and int((first.get("usage") or {}).get("completionTokens") or 0) > 0,
        f"citation={first_citations[0] if first_citations else None}",
    )
    history = list_messages(runner, owner_token, session_id)
    records = history.get("records") or []
    runner.check(
        "First exchange persists USER and ASSISTANT messages",
        history.get("total") == 2 and len(records) == 2
        and records[0].get("id") == first.get("userMessageId")
        and records[0].get("role") == "USER" and records[0].get("content") == q1
        and records[1].get("id") == first.get("assistantMessageId")
        and records[1].get("role") == "ASSISTANT"
        and records[1].get("content") == first.get("answer")
        and records[1].get("citations") == first_citations,
        f"total={history.get('total')} roles={[r.get('role') for r in records]}",
    )

    q2 = "检索使用什么融合排序"
    hits2 = retrieval_hits(runner, owner_token, kb_id, q2)
    _, body, _ = runner.request(
        "POST", f"/api/v1/chat-sessions/{session_id}/messages?stream=false",
        token=owner_token, payload={"question": q2})
    second = result_data(body)
    history = list_messages(runner, owner_token, session_id)
    records = history.get("records") or []
    runner.check(
        "Second exchange continues the same session and keeps ordered history",
        (body or {}).get("code") == 0 and bool(second.get("assistantMessageId"))
        and history.get("total") == 4 and len(records) == 4
        and [r.get("role") for r in records] == ["USER", "ASSISTANT", "USER", "ASSISTANT"]
        and records[2].get("content") == q2
        and records[3].get("content") == second.get("answer")
        and check_citations_match_retrieval(second.get("citations") or [], hits2),
        f"total={history.get('total')}",
    )

    status, headers, text = runner.sse(
        f"/api/v1/chat-sessions/{session_id}/messages", owner_token,
        {"question": q1})
    events = parse_sse(text)
    event_names = [name for name, _ in events]
    content_type = headers.get("Content-Type", "")
    runner.check(
        "Default POST (no stream parameter) returns SSE",
        status == 200 and content_type.startswith("text/event-stream"),
        f"http={status} content-type={content_type}",
    )
    runner.check(
        "SSE event order is delta* -> citations -> done without error",
        len(events) >= 3 and events[-2][0] == "citations" and events[-1][0] == "done"
        and all(name == "delta" for name in event_names[:-2])
        and "error" not in event_names,
        f"events={event_names}",
    )
    streamed_answer = "".join(str(payload.get("content", "")) for name, payload in events
                              if name == "delta")
    streamed_citations = events[-2][1].get("citations") if events[-2][0] == "citations" else None
    done_payload = events[-1][1] if events[-1][0] == "done" else {}
    streamed_message_id = done_payload.get("assistantMessageId")
    streamed_history = list_messages(runner, owner_token, session_id)
    streamed_records = streamed_history.get("records") or []
    persisted_stream_answer = streamed_records[-1].get("content") if streamed_records else None
    runner.check(
        "SSE deltas, citations and done match the persisted assistant message",
        bool(streamed_answer) and streamed_answer == persisted_stream_answer
        and int(streamed_history.get("total") or 0) == 6
        and len(streamed_records) == 6 and streamed_records[-2].get("role") == "USER"
        and streamed_records[-1].get("role") == "ASSISTANT"
        and streamed_records[-1].get("id") == streamed_message_id
        and streamed_records[-1].get("citations") == streamed_citations
        and int((done_payload.get("usage") or {}).get("completionTokens") or 0) > 0,
        f"messageId={streamed_message_id} events={event_names}",
    )

    if custom_session_id is not None:
        status, headers, text = runner.sse(
            f"/api/v1/chat-sessions/{custom_session_id}/messages?stream=true",
            owner_token, {"question": q1})
        events = parse_sse(text)
        names = [name for name, _ in events]
        runner.check(
            "Explicit stream=true returns ordered SSE events",
            status == 200 and headers.get("Content-Type", "").startswith("text/event-stream")
            and len(events) >= 3 and events[-2][0] == "citations" and events[-1][0] == "done"
            and all(name == "delta" for name in names[:-2]) and "error" not in names,
            f"events={names}",
        )

    empty_session, empty_session_id, _ = create_session(
        runner, owner_token, empty_kb_id, "空知识库")
    if empty_session_id is None:
        runner.check("Create session in empty KB", False)
        print("FATAL: empty session creation failed")
        return 1
    _, body, _ = runner.request(
        "POST", f"/api/v1/chat-sessions/{empty_session_id}/messages?stream=false",
        token=owner_token, payload={"question": "这个知识库讲了什么"})
    refused = result_data(body)
    runner.check(
        "No-evidence non-stream chat refuses without citations",
        (body or {}).get("code") == 0
        and refused.get("answer") == refusal_text
        and refused.get("citations") == []
        and refused.get("usage") == {"promptTokens": 0, "completionTokens": 0}
        and refused.get("model") is None,
        f"answer={refused.get('answer')} usage={refused.get('usage')} model={refused.get('model')}",
    )
    refused_history = list_messages(runner, owner_token, empty_session_id)
    runner.check(
        "No-evidence refusal is persisted",
        refused_history.get("total") == 2
        and (refused_history.get("records") or [])[-1].get("content") == refusal_text,
        f"total={refused_history.get('total')}",
    )

    refused_stream_session, refused_stream_session_id, _ = create_session(
        runner, owner_token, empty_kb_id, "空知识库流式")
    if refused_stream_session_id is None:
        runner.check("Create streaming refusal session", False)
    else:
        status, headers, text = runner.sse(
            f"/api/v1/chat-sessions/{refused_stream_session_id}/messages?stream=true",
            owner_token, {"question": "这个知识库讲了什么"})
        events = parse_sse(text)
        names = [name for name, _ in events]
        deltas = "".join(str(payload.get("content", "")) for name, payload in events
                         if name == "delta")
        citations_payload = events[-2][1].get("citations") if len(events) >= 2 else None
        done_usage = events[-1][1].get("usage") if events and events[-1][0] == "done" else None
        runner.check(
            "No-evidence SSE stream sends refusal delta, empty citations and zero-usage done",
            status == 200 and headers.get("Content-Type", "").startswith("text/event-stream")
            and names == ["delta", "citations", "done"]
            and deltas == refusal_text and citations_payload == []
            and done_usage == {"promptTokens": 0, "completionTokens": 0},
            f"events={names} usage={done_usage}",
        )

    print(f"\nDay 4 acceptance: passed={runner.passed} failed={runner.failed}")
    print(f"KB={kb_id} document={document_id} session={session_id} "
          f"customSession={custom_session_id} emptySession={empty_session_id}")
    return 0 if runner.failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
