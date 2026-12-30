#!/usr/bin/env python3
"""RAG knowledge-base Day 2 acceptance test.

Verifies the Day 2 ingest slice end to end:
  health -> auth -> PRIVATE KB -> Markdown upload with UTF-8 BOM -> READY ->
  chunks API + Elasticsearch consistency (IK analyzer) -> PDF upload -> READY ->
  whitespace-only Markdown fails -> repair stored file + reindex -> READY ->
  duplicate RabbitMQ message idempotency -> READY Markdown reindex ->
  DELETE cleanup -> private-KB permission check.

Only the Python standard library is required; ES and RabbitMQ are checked over HTTP.
Run from the repository root, with the application already running:
  python -X utf8 scripts/day2-acceptance-test.py
"""

from __future__ import annotations

import argparse
import base64
import json
import secrets
import time
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path

RABBIT_EXCHANGE = "rag.ingest.exchange"
RABBIT_ROUTING_KEY = "rag.ingest"
RABBIT_INGEST_QUEUE = "rag.ingest.queue"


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


def combined_env(dotenv: dict[str, str]) -> dict[str, str]:
    import os

    env = dict(dotenv)
    for key in (
        "APP_STORAGE_DIR",
        "ES_URL",
        "RABBITMQ_HOST",
        "RABBITMQ_MANAGEMENT_PORT",
        "RABBITMQ_USER",
        "RABBITMQ_PASSWORD",
    ):
        if os.environ.get(key):
            env[key] = os.environ[key]
    return env


def result_data(body: dict | None) -> dict:
    return (body or {}).get("data") or {}


def bearer(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


def build_minimal_pdf(text: str) -> bytes:
    """A tiny valid one-page PDF whose text is extractable by PDFBox/Tika."""
    safe = text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
    content = f"BT\n/F1 12 Tf\n72 720 Td\n({safe}) Tj\nET\n".encode("latin-1")
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 5 0 R >> >> /Contents 4 0 R >>",
        b"<< /Length " + str(len(content)).encode() + b" >>\nstream\n" + content + b"endstream",
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    out = bytearray(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
    offsets: list[int] = []
    for index, obj in enumerate(objects, start=1):
        offsets.append(len(out))
        out += f"{index} 0 obj\n".encode() + obj + b"\nendobj\n"
    xref_offset = len(out)
    out += f"xref\n0 {len(objects) + 1}\n".encode()
    out += b"0000000000 65535 f \n"
    for offset in offsets:
        out += f"{offset:010d} 00000 n \n".encode()
    out += f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref_offset}\n%%EOF\n".encode()
    return bytes(out)


def find_stored_file(storage_root: Path, kb_id: int, content: bytes, suffix: str | None = None) -> Path | None:
    kb_dir = storage_root / str(kb_id)
    if not kb_dir.is_dir():
        return None
    for path in sorted(kb_dir.iterdir()):
        if not path.is_file():
            continue
        if suffix is not None and path.suffix.lower() != suffix.lower():
            continue
        try:
            if path.read_bytes() == content:
                return path
        except OSError:
            continue
    return None


class Runner:
    def __init__(
        self,
        base_url: str,
        *,
        es_url: str = "http://127.0.0.1:9200",
        rabbit_mgmt_url: str = "http://127.0.0.1:15673",
        rabbit_user: str = "rag",
        rabbit_password: str = "rag123456",
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.es_url = es_url.rstrip("/")
        self.rabbit_mgmt_url = rabbit_mgmt_url.rstrip("/")
        self.rabbit_user = rabbit_user
        self.rabbit_password = rabbit_password
        self.passed = 0
        self.failed = 0

    def check(self, name: str, condition: bool, detail: str = "") -> None:
        if condition:
            self.passed += 1
            print(f"[PASS] {name}" + (f" — {detail}" if detail else ""))
        else:
            self.failed += 1
            print(f"[FAIL] {name}" + (f" — {detail}" if detail else ""))

    def _send(self, url: str, method: str, data: bytes | None, headers: dict[str, str], timeout: float) -> tuple[int, str]:
        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, response.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            return exc.code, exc.read().decode("utf-8", errors="replace")

    def request(
        self,
        method: str,
        path: str,
        *,
        token: str | None = None,
        payload: dict | None = None,
        raw_body: bytes | None = None,
        content_type: str | None = None,
        timeout: float = 15.0,
    ) -> tuple[int, dict | None, str]:
        headers: dict[str, str] = {}
        data: bytes | None = None
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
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

    def external_json(
        self,
        url: str,
        method: str,
        payload: dict | None = None,
        *,
        headers: dict[str, str] | None = None,
        timeout: float = 15.0,
    ) -> tuple[int, str]:
        hdrs = dict(headers or {})
        data = None
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        return self._send(url, method, data, hdrs, timeout)

    def upload(
        self,
        kb_id: int,
        token: str,
        filename: str,
        content: bytes,
        content_type: str = "text/markdown",
        timeout: float = 15.0,
    ) -> tuple[int, dict | None, str]:
        boundary = "----RAGDay2" + secrets.token_hex(12)
        head = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: {content_type}\r\n\r\n"
        ).encode("utf-8")
        tail = f"\r\n--{boundary}--\r\n".encode("utf-8")
        return self.request(
            "POST",
            f"/api/v1/knowledge-bases/{kb_id}/documents",
            token=token,
            raw_body=head + content + tail,
            content_type=f"multipart/form-data; boundary={boundary}",
            timeout=timeout,
        )

    def es_request(self, method: str, path: str, payload: dict | None = None) -> tuple[int, str]:
        return self.external_json(self.es_url + path, method, payload)

    def rabbit_request(self, method: str, path: str, payload: dict | None = None) -> tuple[int, str]:
        credentials = f"{self.rabbit_user}:{self.rabbit_password}".encode()
        headers = {"Authorization": "Basic " + base64.b64encode(credentials).decode()}
        return self.external_json(self.rabbit_mgmt_url + path, method, payload, headers=headers)

    def es_count(self, document_id: int) -> int | None:
        status, raw = self.es_request(
            "POST", "/kb_chunks/_count", {"query": {"term": {"documentId": document_id}}}
        )
        if status != 200:
            return None
        try:
            value = json.loads(raw).get("count")
            return int(value) if value is not None else None
        except (json.JSONDecodeError, TypeError, ValueError):
            return None

    def es_document_hits(self, document_id: int, size: int = 100) -> list[dict] | None:
        status, raw = self.es_request(
            "POST",
            "/kb_chunks/_search",
            {
                "query": {"term": {"documentId": document_id}},
                "size": size,
                "sort": [{"chunkIndex": {"order": "asc"}}],
            },
        )
        if status != 200:
            return None
        try:
            return json.loads(raw).get("hits", {}).get("hits", [])
        except json.JSONDecodeError:
            return None


def wait_for_document(
    runner: Runner, token: str, document_id: int, targets: set[str], timeout: float
) -> dict:
    detail: dict = {}
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        _, body, _ = runner.request(
            "GET", f"/api/v1/documents/{document_id}", token=token, timeout=15.0
        )
        if body is not None and body.get("code") == 0:
            detail = result_data(body)
            if detail.get("status") in targets:
                return detail
        time.sleep(0.3)
    return detail


def list_chunks(runner: Runner, token: str, document_id: int) -> dict:
    _, body, _ = runner.request(
        "GET", f"/api/v1/documents/{document_id}/chunks?page=1&size=100", token=token, timeout=15.0
    )
    return result_data(body)


def main() -> int:
    parser = argparse.ArgumentParser(description="RAG Day 2 acceptance test")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--timeout", type=float, default=30.0)
    args = parser.parse_args()

    project_root = Path(__file__).resolve().parent.parent
    env = combined_env(load_dotenv(project_root / ".env"))
    storage_dir = env.get("APP_STORAGE_DIR", "./data/files")
    storage_root = Path(storage_dir)
    if not storage_root.is_absolute():
        storage_root = (project_root / storage_root).resolve()
    es_url = env.get("ES_URL", "http://127.0.0.1:9200")
    rabbit_mgmt_url = (
        f"http://{env.get('RABBITMQ_HOST', '127.0.0.1')}:"
        f"{env.get('RABBITMQ_MANAGEMENT_PORT', '15672')}"
    )
    runner = Runner(
        args.base_url,
        es_url=es_url,
        rabbit_mgmt_url=rabbit_mgmt_url,
        rabbit_user=env.get("RABBITMQ_USER", "rag"),
        rabbit_password=env.get("RABBITMQ_PASSWORD", "rag123456"),
    )

    stamp = datetime.now().strftime("%m%d%H%M%S") + secrets.token_hex(2)
    owner_name = "day2_" + stamp
    other_name = "day2b_" + stamp
    password = "RagPass123!"

    # 1. Pre-flight
    status, body, raw = runner.request("GET", "/actuator/health", timeout=args.timeout)
    runner.check(
        "Actuator health is UP",
        status == 200 and isinstance(body, dict) and body.get("status") == "UP",
        f"http={status} body={raw[:120]}",
    )
    status, _ = runner.es_request("GET", "/")
    runner.check("Elasticsearch is reachable", status == 200, f"http={status}")
    status, raw = runner.rabbit_request("GET", f"/api/queues/%2F/{RABBIT_INGEST_QUEUE}")
    runner.check(
        "RabbitMQ management API and ingest queue are reachable",
        status == 200,
        f"http={status}",
    )
    status, body, raw = runner.request("GET", "/v3/api-docs", timeout=args.timeout)
    runner.check(
        "OpenAPI exposes the Day 2 chunk endpoint",
        status == 200 and "/documents/{documentId}/chunks" in raw,
        f"http={status}",
    )

    # 2. Authentication
    status, body, _ = runner.request(
        "POST", "/api/v1/auth/register", payload={"username": owner_name, "password": password}
    )
    runner.check(
        "Register owner succeeds",
        status == 200 and body is not None and body.get("code") == 0
        and result_data(body).get("username") == owner_name,
        f"http={status} code={body.get('code') if body else None}",
    )
    status, body, _ = runner.request(
        "POST", "/api/v1/auth/login", payload={"username": owner_name, "password": password}
    )
    owner_token = result_data(body).get("token") if body else None
    runner.check(
        "Owner login returns a JWT",
        status == 200 and body is not None and body.get("code") == 0 and bool(owner_token),
        f"http={status} code={body.get('code') if body else None}",
    )
    if not owner_token:
        print("FATAL: owner JWT missing; cannot continue")
        return 1

    status, body, _ = runner.request(
        "POST", "/api/v1/auth/register", payload={"username": other_name, "password": password}
    )
    status, body, _ = runner.request(
        "POST", "/api/v1/auth/login", payload={"username": other_name, "password": password}
    )
    other_token = result_data(body).get("token") if body else None
    runner.check(
        "Second user can register and login",
        status == 200 and body is not None and body.get("code") == 0 and bool(other_token),
        f"http={status} code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "POST",
        "/api/v1/knowledge-bases",
        token=owner_token,
        payload={"name": f"Day2 Acceptance {stamp}", "description": "day2 acceptance"},
    )
    kb = result_data(body)
    kb_id = kb.get("id")
    runner.check(
        "Create PRIVATE knowledge base",
        status == 200 and body is not None and body.get("code") == 0
        and isinstance(kb_id, int) and kb.get("visibility") == "PRIVATE",
        f"code={body.get('code') if body else None} kbId={kb_id}",
    )
    if not isinstance(kb_id, int):
        print("FATAL: KB creation failed; cannot continue")
        return 1

    # 3. Markdown upload with BOM (chunk headings must survive the BOM)
    marker_md = f"Day2Marker{stamp}"
    long_a = (
        "秒杀主链路先用 Redis 与 Lua 原子预扣库存，再通过 RabbitMQ 异步落库，"
        "数据库用条件扣减与唯一索引兜底，失败时以补偿和重试恢复一致性。"
    ) * 5
    long_b = (
        "文档入库由消费者按任务领取，解析、切块、向量化、索引分阶段推进，"
        "重复消息以任务状态检查保证幂等，卡住的 PENDING 或 PROCESSING 任务由调度器恢复。"
    ) * 5
    long_c = (
        "验收需要同时检查文档状态、chunk 记录、Elasticsearch 文档、向量内容与引用段落，"
        "并验证重建索引和删除不会留下重复或孤儿数据。"
    ) * 4
    markdown_text = (
        "# 秒杀系统\n\n"
        f"## 一致性与补偿\n\n{long_a}\n\n"
        f"## 可观测与验证\n\n{long_b}\n\n"
        f"### 验收标记\n\n{long_c}\n\n{marker_md}\n"
    )
    markdown_bytes = ("\ufeff" + markdown_text).encode("utf-8")
    md_name = f"day2-acceptance-{stamp}.md"
    status, body, raw = runner.upload(kb_id, owner_token, md_name, markdown_bytes, "text/markdown")
    upload = result_data(body)
    md_doc_id = upload.get("documentId")
    md_task_id = upload.get("taskId")
    runner.check(
        "Markdown upload returns PENDING document and task",
        status == 200 and body is not None and body.get("code") == 0
        and isinstance(md_doc_id, int) and isinstance(md_task_id, int)
        and upload.get("status") == "PENDING",
        f"http={status} code={body.get('code') if body else None} doc={md_doc_id}",
    )
    if not isinstance(md_doc_id, int):
        print("FATAL: Markdown upload failed; cannot continue")
        return 1

    md_detail = wait_for_document(runner, owner_token, md_doc_id, {"READY", "FAILED"}, args.timeout)
    runner.check(
        "Markdown becomes READY without error",
        md_detail.get("status") == "READY" and not md_detail.get("errorMessage"),
        f"status={md_detail.get('status')} error={md_detail.get('errorMessage')}",
    )
    if md_detail.get("status") != "READY":
        print("FATAL: Markdown ingestion did not become READY")
        return 1

    md_chunk_count = int(md_detail.get("chunkCount") or 0)
    md_page = list_chunks(runner, owner_token, md_doc_id)
    md_chunks = md_page.get("records") or []
    runner.check(
        "Markdown has >=2 chunks and chunks API matches chunkCount",
        md_chunk_count >= 2 and len(md_chunks) == md_chunk_count
        and md_page.get("total") == md_chunk_count,
        f"chunkCount={md_chunk_count} apiRecords={len(md_chunks)} total={md_page.get('total')}",
    )
    by_index = sorted(md_chunks, key=lambda item: item.get("chunkIndex"))
    runner.check(
        "Markdown chunks are ordered, non-empty and BOM-free",
        bool(by_index) and [c.get("chunkIndex") for c in by_index] == sorted(
            c.get("chunkIndex") for c in by_index
        ) and all(c.get("content") and "\ufeff" not in c.get("content", "") for c in by_index),
    )
    runner.check(
        "Markdown heading path survives UTF-8 BOM",
        bool(by_index) and "秒杀系统" in (by_index[0].get("sectionPath") or "")
        and any("验收标记" in (c.get("sectionPath") or "") for c in by_index),
        f"firstPath={by_index[0].get('sectionPath') if by_index else None}",
    )
    runner.check(
        "Markdown marker is present in a chunk",
        any(marker_md in (c.get("content") or "") for c in by_index),
    )
    es_md_count = runner.es_count(md_doc_id)
    runner.check(
        "Elasticsearch count matches Markdown chunks",
        es_md_count == md_chunk_count,
        f"es={es_md_count} chunks={md_chunk_count}",
    )
    md_hits = runner.es_document_hits(md_doc_id)
    md_hit_contents = [((hit.get("_source") or {}).get("content") or "") for hit in (md_hits or [])]
    runner.check(
        "Elasticsearch documents contain Chinese text and marker",
        bool(md_hit_contents)
        and any("秒杀" in content for content in md_hit_contents)
        and any(marker_md in content for content in md_hit_contents),
        f"hits={len(md_hits) if md_hits is not None else None}",
    )
    status, raw = runner.es_request("GET", "/kb_chunks/_mapping")
    analyzer = None
    search_analyzer = None
    if status == 200:
        try:
            analyzer = json.loads(raw)["kb_chunks"]["mappings"]["properties"]["content"].get("analyzer")
            search_analyzer = json.loads(raw)["kb_chunks"]["mappings"]["properties"]["content"].get("search_analyzer")
        except (json.JSONDecodeError, KeyError, TypeError):
            analyzer = None
            search_analyzer = None
    runner.check(
        "Elasticsearch content uses IK analyzer (ik_max_word index / ik_smart search)",
        analyzer == "ik_max_word" and search_analyzer == "ik_smart",
        f"analyzer={analyzer}, search_analyzer={search_analyzer}",
    )

    # 4. PDF upload and page-aware chunking
    pdf_bytes = build_minimal_pdf("Day 2 acceptance PDF for RAG ingest pipeline.")
    pdf_name = f"day2-acceptance-{stamp}.pdf"
    status, body, raw = runner.upload(kb_id, owner_token, pdf_name, pdf_bytes, "application/pdf")
    upload_pdf = result_data(body)
    pdf_doc_id = upload_pdf.get("documentId")
    runner.check(
        "PDF upload returns PENDING document",
        status == 200 and body is not None and body.get("code") == 0
        and isinstance(pdf_doc_id, int) and upload_pdf.get("status") == "PENDING",
        f"http={status} code={body.get('code') if body else None} doc={pdf_doc_id}",
    )
    if not isinstance(pdf_doc_id, int):
        print("FATAL: PDF upload failed; cannot continue")
        return 1

    pdf_detail = wait_for_document(runner, owner_token, pdf_doc_id, {"READY", "FAILED"}, args.timeout)
    runner.check(
        "PDF becomes READY and has chunks",
        pdf_detail.get("status") == "READY" and int(pdf_detail.get("chunkCount") or 0) >= 1,
        f"status={pdf_detail.get('status')} chunks={pdf_detail.get('chunkCount')} "
        f"error={pdf_detail.get('errorMessage')}",
    )
    if pdf_detail.get("status") != "READY":
        print("FATAL: PDF ingestion did not become READY")
        return 1
    pdf_chunks = (list_chunks(runner, owner_token, pdf_doc_id).get("records") or [])
    runner.check(
        "PDF chunks carry pageNo=1 and extracted text",
        bool(pdf_chunks) and all(c.get("pageNo") == 1 for c in pdf_chunks)
        and any("Day 2 acceptance PDF" in (c.get("content") or "") for c in pdf_chunks),
        f"pageNos={[c.get('pageNo') for c in pdf_chunks]}",
    )
    es_pdf_count = runner.es_count(pdf_doc_id)
    pdf_count = int(pdf_detail.get("chunkCount") or 0)
    runner.check(
        "Elasticsearch count matches PDF chunks",
        es_pdf_count == pdf_count and pdf_count == len(pdf_chunks),
        f"es={es_pdf_count} doc={pdf_count} api={len(pdf_chunks)}",
    )

    # 5. Failed ingestion, repair stored file, then reindex -> READY
    blank_bytes = b" \n\n\t\n"
    retry_name = f"day2-retry-{stamp}.md"
    status, body, _ = runner.upload(kb_id, owner_token, retry_name, blank_bytes, "text/markdown")
    retry_upload = result_data(body)
    retry_doc_id = retry_upload.get("documentId")
    if not isinstance(retry_doc_id, int):
        runner.check("Whitespace Markdown upload accepted for failure test", False, "no documentId")
        print("FATAL: failure-path upload failed")
        return 1
    failed_detail = wait_for_document(runner, owner_token, retry_doc_id, {"FAILED", "READY"}, args.timeout)
    runner.check(
        "Whitespace Markdown becomes FAILED with a clear error",
        failed_detail.get("status") == "FAILED"
        and bool(failed_detail.get("errorMessage"))
        and int(failed_detail.get("chunkCount") or 0) == 0,
        f"status={failed_detail.get('status')} chunks={failed_detail.get('chunkCount')} "
        f"error={failed_detail.get('errorMessage')}",
    )
    failed_chunks = list_chunks(runner, owner_token, retry_doc_id)
    runner.check(
        "Failed document exposes zero chunks and zero ES documents",
        (failed_chunks.get("total") in (0, None))
        and (len(failed_chunks.get("records") or []) == 0)
        and runner.es_count(retry_doc_id) in (0, None),
    )

    retry_marker = f"Day2Retry{stamp}"
    retry_text = (
        "# 重试与恢复\n\n"
        f"## 修复后重新入库\n\n{retry_marker} "
        "失败文档在修复源文件后，通过重建索引重新进入异步入库流程，"
        "旧分块和旧索引结果应当不存在，新分块和 Elasticsearch 文档数量应当一致。\n"
    )
    retry_bytes = retry_text.encode("utf-8")
    stored_retry = find_stored_file(storage_root, kb_id, blank_bytes, ".md")
    if stored_retry is None:
        runner.check("Located failed Markdown file in APP_STORAGE_DIR", False, str(storage_root))
        print("FATAL: failed document storage file not found; cannot test repair + reindex")
        return 1
    runner.check("Located failed Markdown file in APP_STORAGE_DIR", True, stored_retry.name)
    stored_retry.write_bytes(retry_bytes)

    status, body, _ = runner.request(
        "POST", f"/api/v1/documents/{retry_doc_id}/reindex", token=owner_token, timeout=args.timeout
    )
    reindex_retry = result_data(body)
    runner.check(
        "Reindex of FAILED document is accepted and returns PENDING",
        status == 200 and body is not None and body.get("code") == 0
        and reindex_retry.get("status") == "PENDING"
        and isinstance(reindex_retry.get("taskId"), int)
        and reindex_retry.get("taskId") != retry_upload.get("taskId"),
        f"code={body.get('code') if body else None} task={reindex_retry.get('taskId')}",
    )
    retried_detail = wait_for_document(runner, owner_token, retry_doc_id, {"READY", "FAILED"}, args.timeout)
    runner.check(
        "Repaired document reaches READY after reindex",
        retried_detail.get("status") == "READY",
        f"status={retried_detail.get('status')} error={retried_detail.get('errorMessage')}",
    )
    if retried_detail.get("status") == "READY":
        retried_chunks = (list_chunks(runner, owner_token, retry_doc_id).get("records") or [])
        retry_count = int(retried_detail.get("chunkCount") or 0)
        runner.check(
            "Repaired document chunks and Elasticsearch match",
            len(retried_chunks) == retry_count
            and runner.es_count(retry_doc_id) == retry_count
            and any(retry_marker in (c.get("content") or "") for c in retried_chunks),
            f"doc={retry_count} api={len(retried_chunks)} es={runner.es_count(retry_doc_id)}",
        )

    # 6. Duplicate RabbitMQ message for a SUCCESS task is idempotent
    duplicate = {
        "taskId": md_task_id,
        "documentId": md_doc_id,
        "kbId": kb_id,
        "attempt": int(md_detail.get("retryCount") or 1),
        "traceId": "day2-dup-" + stamp,
    }
    status, raw = runner.rabbit_request(
        "POST",
        f"/api/exchanges/%2F/{RABBIT_EXCHANGE}/publish",
        {
            "properties": {"content_type": "application/json", "delivery_mode": 2},
            "routing_key": RABBIT_ROUTING_KEY,
            "payload": json.dumps(duplicate, ensure_ascii=False),
            "payload_encoding": "string",
        },
    )
    routed = False
    try:
        routed = status == 200 and bool(json.loads(raw).get("routed"))
    except json.JSONDecodeError:
        routed = False
    runner.check("Duplicate ingest message published and routed", routed, f"http={status} body={raw[:160]}")
    time.sleep(2.0)
    md_after_dup = wait_for_document(runner, owner_token, md_doc_id, {"READY", "FAILED"}, 5.0)
    dup_chunks = (list_chunks(runner, owner_token, md_doc_id).get("records") or [])
    runner.check(
        "Duplicate message keeps document READY with unchanged chunks and ES docs",
        md_after_dup.get("status") == "READY"
        and len(dup_chunks) == md_chunk_count
        and int(md_after_dup.get("chunkCount") or 0) == md_chunk_count
        and runner.es_count(md_doc_id) == md_chunk_count,
        f"status={md_after_dup.get('status')} chunks={len(dup_chunks)} "
        f"chunkCount={md_after_dup.get('chunkCount')} es={runner.es_count(md_doc_id)}",
    )

    # 7. Reindex of a READY Markdown document
    status, body, _ = runner.request(
        "POST", f"/api/v1/documents/{md_doc_id}/reindex", token=owner_token, timeout=args.timeout
    )
    md_reindex = result_data(body)
    runner.check(
        "READY Markdown reindex returns PENDING",
        status == 200 and body is not None and body.get("code") == 0
        and md_reindex.get("status") == "PENDING"
        and isinstance(md_reindex.get("taskId"), int),
        f"code={body.get('code') if body else None} task={md_reindex.get('taskId')}",
    )
    md_reindexed = wait_for_document(runner, owner_token, md_doc_id, {"READY", "FAILED"}, args.timeout)
    md_final_chunks = (list_chunks(runner, owner_token, md_doc_id).get("records") or [])
    runner.check(
        "Reindexed Markdown is READY with no duplicate chunks or ES documents",
        md_reindexed.get("status") == "READY"
        and len(md_final_chunks) == md_chunk_count
        and runner.es_count(md_doc_id) == md_chunk_count,
        f"status={md_reindexed.get('status')} chunks={len(md_final_chunks)} "
        f"es={runner.es_count(md_doc_id)}",
    )

    # 8. Delete cleanup: API 4040, chunks 4040, ES 0, storage file gone
    stored_pdf = find_stored_file(storage_root, kb_id, pdf_bytes, ".pdf")
    runner.check("Located PDF file before deletion", stored_pdf is not None)
    status, body, _ = runner.request(
        "DELETE", f"/api/v1/documents/{pdf_doc_id}", token=owner_token, timeout=args.timeout
    )
    runner.check(
        "Owner can delete a READY PDF",
        status == 200 and body is not None and body.get("code") == 0,
        f"http={status} code={body.get('code') if body else None}",
    )
    _, get_body, _ = runner.request("GET", f"/api/v1/documents/{pdf_doc_id}", token=owner_token)
    _, chunks_body, _ = runner.request(
        "GET", f"/api/v1/documents/{pdf_doc_id}/chunks?page=1&size=100", token=owner_token
    )
    runner.check(
        "Deleted PDF is hidden from detail/chunks and removed from ES and storage",
        get_body is not None and get_body.get("code") == 4040
        and chunks_body is not None and chunks_body.get("code") == 4040
        and runner.es_count(pdf_doc_id) == 0
        and (stored_pdf is None or not stored_pdf.exists()),
        f"detail={get_body.get('code') if get_body else None} "
        f"chunks={chunks_body.get('code') if chunks_body else None} "
        f"es={runner.es_count(pdf_doc_id)} fileExists={stored_pdf.exists() if stored_pdf else None}",
    )

    # 9. Chunks are owner-only even though the KB itself is private
    if other_token:
        _, other_body, _ = runner.request(
            "GET", f"/api/v1/documents/{md_doc_id}/chunks?page=1&size=20", token=other_token
        )
        runner.check(
            "Non-owner cannot list chunks of a private KB document (4040)",
            other_body is not None and other_body.get("code") == 4040,
            f"code={other_body.get('code') if other_body else None}",
        )
    else:
        runner.check("Non-owner chunks permission check", False, "no second-user token")

    print(f"\nDay 2 acceptance: passed={runner.passed} failed={runner.failed}")
    print(f"KB={kb_id} markdownDoc={md_doc_id} pdfDoc={pdf_doc_id} retryDoc={retry_doc_id}")
    return 0 if runner.failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
