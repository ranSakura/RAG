#!/usr/bin/env python3
"""RAG knowledge-base Day 3 acceptance test.

Verifies the Day 3 retrieval slice:
  health -> auth -> PRIVATE KB -> Markdown READY -> HYBRID retrieval ->
  VECTOR retrieval -> source correctness -> permission 4030 -> topK validation.

Only the Python standard library is required. Run from the repository root
with the application already running:
  python -X utf8 scripts/day3-acceptance-test.py
"""

from __future__ import annotations

import argparse
import json
import secrets
import time
import urllib.error
import urllib.request
from datetime import datetime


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

    def _send(self, url: str, method: str, data: bytes | None,
              headers: dict[str, str], timeout: float) -> tuple[int, str]:
        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, response.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            return exc.code, exc.read().decode("utf-8", errors="replace")

    def request(self, method: str, path: str, *, token: str | None = None,
                payload: dict | None = None, raw_body: bytes | None = None,
                content_type: str | None = None,
                timeout: float = 30.0) -> tuple[int, dict | None, str]:
        headers: dict[str, str] = {}
        data: bytes | None = None
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        elif raw_body is not None:
            data = raw_body
            if content_type:
                headers["Content-Type"] = content_type
        status, text = self._send(self.base_url + path, method, data, headers, timeout)
        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            parsed = None
        return status, parsed, text

    def upload(self, kb_id: int, token: str, filename: str, content: bytes,
               content_type: str = "text/markdown", timeout: float = 30.0) -> dict:
        boundary = "----RAGDay3" + secrets.token_hex(12)
        head = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: {content_type}\r\n\r\n"
        ).encode("utf-8")
        tail = f"\r\n--{boundary}--\r\n".encode("utf-8")
        _, body, _ = self.request(
            "POST",
            f"/api/v1/knowledge-bases/{kb_id}/documents",
            token=token,
            raw_body=head + content + tail,
            content_type=f"multipart/form-data; boundary={boundary}",
            timeout=timeout,
        )
        return (body or {}).get("data") or {}


def result_data(body: dict | None) -> dict:
    return (body or {}).get("data") or {}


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
            "GET", f"/api/v1/documents/{document_id}", token=token, timeout=15.0
        )
        if body is not None and body.get("code") == 0:
            detail = result_data(body)
            if detail.get("status") in {"READY", "FAILED"}:
                return detail
        time.sleep(0.3)
    return detail


def main() -> int:
    parser = argparse.ArgumentParser(description="RAG Day 3 acceptance test")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--timeout", type=float, default=45.0)
    args = parser.parse_args()
    runner = Runner(args.base_url)

    stamp = datetime.now().strftime("%m%d%H%M%S") + secrets.token_hex(2)
    password = "RagPass123!"
    owner_name = "day3_" + stamp
    other_name = "day3b_" + stamp
    marker = f"Day3Marker{stamp}"

    status, body, raw = runner.request("GET", "/actuator/health", timeout=args.timeout)
    runner.check(
        "Actuator health is UP",
        status == 200 and isinstance(body, dict) and body.get("status") == "UP",
        f"http={status}",
    )
    status, _, raw = runner.request("GET", "/v3/api-docs", timeout=args.timeout)
    runner.check(
        "OpenAPI exposes the retrieval endpoint",
        status == 200 and "/knowledge-bases/{kbId}/retrieval" in raw,
        f"http={status}",
    )

    owner_token = register_and_login(runner, owner_name, password)
    runner.check("Owner can register and login", bool(owner_token))
    other_token = register_and_login(runner, other_name, password)
    runner.check("Second user can register and login", bool(other_token))
    if not owner_token:
        print("FATAL: owner token missing")
        return 1

    status, body, _ = runner.request(
        "POST", "/api/v1/knowledge-bases", token=owner_token,
        payload={"name": f"Day3 Acceptance {stamp}", "description": "day3 retrieval",
                 "visibility": "PRIVATE"},
    )
    kb_id = result_data(body).get("id")
    runner.check(
        "Create PRIVATE knowledge base",
        status == 200 and body is not None and body.get("code") == 0 and isinstance(kb_id, int),
        f"kbId={kb_id}",
    )
    if not isinstance(kb_id, int):
        print("FATAL: KB creation failed")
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
    filename = f"day3-acceptance-{stamp}.md"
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

    query = "Redis 预扣库存如何防止超卖"
    status, body, _ = runner.request(
        "POST", f"/api/v1/knowledge-bases/{kb_id}/retrieval", token=owner_token,
        payload={"query": query, "topK": 5, "mode": "HYBRID"},
    )
    hybrid = result_data(body)
    hybrid_hits = hybrid.get("hits") or []
    runner.check(
        "HYBRID retrieval returns hits in HYBRID mode",
        status == 200 and body is not None and body.get("code") == 0
        and hybrid.get("mode") == "HYBRID" and isinstance(hybrid_hits, list)
        and len(hybrid_hits) > 0,
        f"mode={hybrid.get('mode')} hits={len(hybrid_hits)}",
    )
    runner.check(
        "HYBRID hits are valid sources of the uploaded document",
        bool(hybrid_hits) and all(
            isinstance(hit.get("documentId"), int)
            and hit.get("chunkId", "").startswith(f"{document_id}:")
            and isinstance(hit.get("chunkIndex"), int)
            and bool(hit.get("content"))
            and isinstance(hit.get("score"), (int, float))
            for hit in hybrid_hits
        ) and any(hit.get("documentId") == document_id for hit in hybrid_hits),
        f"docIds={[hit.get('documentId') for hit in hybrid_hits]}",
    )
    runner.check(
        "HYBRID refNo and topK ordering are valid",
        [hit.get("refNo") for hit in hybrid_hits] == list(range(1, len(hybrid_hits) + 1))
        and len(hybrid_hits) <= 5,
    )
    runner.check(
        "HYBRID returns the relevant section",
        any("Redis" in (hit.get("content") or "") and "预扣库存" in (hit.get("content") or "")
            for hit in hybrid_hits),
        f"first={hybrid_hits[0].get('content', '')[:60] if hybrid_hits else ''}",
    )

    status, body, _ = runner.request(
        "POST", f"/api/v1/knowledge-bases/{kb_id}/retrieval", token=owner_token,
        payload={"query": query, "topK": 3, "mode": "VECTOR"},
    )
    vector = result_data(body)
    vector_hits = vector.get("hits") or []
    runner.check(
        "VECTOR retrieval can be selected and returns hits",
        status == 200 and body is not None and body.get("code") == 0
        and vector.get("mode") == "VECTOR" and len(vector_hits) > 0
        and all(hit.get("chunkId", "").startswith(f"{document_id}:") for hit in vector_hits),
        f"mode={vector.get('mode')} hits={len(vector_hits)}",
    )
    runner.check(
        "Invalid topK is rejected",
        (runner.request(
            "POST", f"/api/v1/knowledge-bases/{kb_id}/retrieval", token=owner_token,
            payload={"query": query, "topK": 21, "mode": "HYBRID"},
        )[1] or {}).get("code") == 4001,
    )

    if other_token:
        status, body, _ = runner.request(
            "POST", f"/api/v1/knowledge-bases/{kb_id}/retrieval", token=other_token,
            payload={"query": query, "topK": 5, "mode": "HYBRID"},
        )
        runner.check(
            "Non-owner cannot retrieve from a private knowledge base (4030)",
            status == 200 and body is not None and body.get("code") == 4030,
            f"code={body.get('code') if body else None}",
        )
    else:
        runner.check("Non-owner retrieval permission check", False, "no second-user token")

    print(f"\nDay 3 acceptance: passed={runner.passed} failed={runner.failed}")
    print(f"KB={kb_id} document={document_id}")
    return 0 if runner.failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
