#!/usr/bin/env python3
"""RAG knowledge-base Day 1 acceptance test.

Verifies the Day 1 slice end to end:
  health -> register -> login -> knowledge-base CRUD -> document upload
  (multipart) -> document is PENDING -> ingest task row exists in MySQL.

Uses only the Python standard library plus the local docker CLI for the DB check.
Run from the repository root (or any directory):
  python -X utf8 scripts/day1-acceptance-test.py
"""

from __future__ import annotations

import argparse
import json
import secrets
import subprocess
import sys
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


def combined_env(dotenv: dict[str, str]) -> dict[str, str]:
    env = dict(dotenv)
    import os

    for key in ("MYSQL_USER", "MYSQL_PASSWORD", "MYSQL_DATABASE", "APP_STORAGE_DIR"):
        if os.environ.get(key):
            env[key] = os.environ[key]
    return env


def result_data(body: dict) -> dict:
    return body.get("data") or {}


def wait_for_document(
    runner: Runner, token: str, document_id: int, targets: set[str], timeout: float
) -> dict:
    """Poll until the async Day 2 ingestion reaches a terminal state."""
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


def bearer(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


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
        url = self.base_url + path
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
        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                status = response.status
                text = response.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            status = exc.code
            text = exc.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            parsed = None
        return status, parsed, text

    def upload(
        self,
        kb_id: int,
        token: str,
        filename: str,
        content: bytes,
        content_type: str = "text/markdown",
    ) -> tuple[int, dict | None, str]:
        boundary = "----RAGDay1" + secrets.token_hex(12)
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
        )


def run_mysql(project_root: Path, env: dict[str, str], sql: str, timeout: float = 30.0) -> str:
    user = env.get("MYSQL_USER", "rag")
    password = env.get("MYSQL_PASSWORD", "rag123456")
    database = env.get("MYSQL_DATABASE", "rag_kb")
    command = [
        "docker",
        "compose",
        "exec",
        "-T",
        "mysql",
        "mysql",
        f"-u{user}",
        f"-p{password}",
        "-N",
        "-B",
        "-D",
        database,
        "-e",
        sql,
    ]
    completed = subprocess.run(
        command,
        cwd=str(project_root),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
    )
    if completed.returncode != 0:
        raise RuntimeError(
            "mysql query failed: " + (completed.stderr.strip() or completed.stdout.strip())
        )
    return completed.stdout.strip()


def main() -> int:
    parser = argparse.ArgumentParser(description="RAG Day 1 acceptance test")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--skip-db-check", action="store_true")
    parser.add_argument("--timeout", type=float, default=20.0)
    args = parser.parse_args()

    project_root = Path(__file__).resolve().parent.parent
    dotenv = combined_env(load_dotenv(project_root / ".env"))
    runner = Runner(args.base_url)
    stamp = datetime.now().strftime("%m%d%H%M%S") + secrets.token_hex(2)
    username = "day1_" + stamp
    password = "RagPass123!"
    second_username = "day1b_" + stamp
    document_name = f"day1-acceptance-{stamp}.md"

    # 1. actuator health
    status, body, raw = runner.request("GET", "/actuator/health", timeout=args.timeout)
    runner.check(
        "Actuator health is UP",
        status == 200 and isinstance(body, dict) and body.get("status") == "UP",
        f"http={status} body={raw[:120]}",
    )

    # 2. OpenAPI / Knife4j docs endpoint (permitAll)
    status, body, raw = runner.request("GET", "/v3/api-docs", timeout=args.timeout)
    runner.check(
        "OpenAPI docs endpoint is reachable",
        status == 200 and '"openapi"' in raw,
        f"http={status}",
    )

    # 3. Authentication lifecycle
    status, body, _ = runner.request(
        "POST",
        "/api/v1/auth/register",
        payload={"username": username, "password": password},
        timeout=args.timeout,
    )
    runner.check(
        "Register succeeds and returns the user view",
        status == 200 and body is not None and body.get("code") == 0
        and result_data(body).get("username") == username,
        f"http={status} code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "POST",
        "/api/v1/auth/register",
        payload={"username": username, "password": password},
        timeout=args.timeout,
    )
    runner.check(
        "Duplicate register is rejected with 4090",
        body is not None and body.get("code") == 4090,
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "POST",
        "/api/v1/auth/login",
        payload={"username": username, "password": "WrongPass123!"},
        timeout=args.timeout,
    )
    runner.check(
        "Wrong password is rejected with 4010",
        body is not None and body.get("code") == 4010,
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "POST",
        "/api/v1/auth/login",
        payload={"username": username, "password": password},
        timeout=args.timeout,
    )
    token = result_data(body).get("token") if body else None
    runner.check(
        "Login succeeds and returns a JWT",
        status == 200 and body is not None and body.get("code") == 0 and bool(token),
        f"http={status} code={body.get('code') if body else None}",
    )
    if not token:
        print("FATAL: no JWT issued; cannot continue authenticated checks")
        return 1

    status, body, _ = runner.request("GET", "/api/v1/auth/me", token=token, timeout=args.timeout)
    runner.check(
        "/auth/me returns the authenticated user",
        body is not None and body.get("code") == 0
        and result_data(body).get("username") == username,
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request("GET", "/api/v1/knowledge-bases", timeout=args.timeout)
    runner.check(
        "Unauthenticated KB request returns business code 4010",
        body is not None and body.get("code") == 4010,
        f"http={status} code={body.get('code') if body else None}",
    )

    # 4. Knowledge base CRUD and visibility
    status, body, _ = runner.request(
        "POST",
        "/api/v1/knowledge-bases",
        token=token,
        payload={"name": f"Day1 Acceptance {stamp}", "description": "day1 acceptance"},
        timeout=args.timeout,
    )
    kb = result_data(body) if body else {}
    kb_id = kb.get("id")
    runner.check(
        "Create KB succeeds with PRIVATE default",
        status == 200 and body is not None and body.get("code") == 0
        and isinstance(kb_id, int) and kb.get("visibility") == "PRIVATE"
        and kb.get("documentCount") == 0,
        f"code={body.get('code') if body else None} kbId={kb_id}",
    )
    if not isinstance(kb_id, int):
        print("FATAL: KB creation failed; cannot continue")
        return 1

    status, body, _ = runner.request(
        "GET", f"/api/v1/knowledge-bases/{kb_id}", token=token, timeout=args.timeout
    )
    runner.check(
        "Owner can read the created KB",
        body is not None and body.get("code") == 0 and result_data(body).get("id") == kb_id,
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "GET", "/api/v1/knowledge-bases?page=1&size=100", token=token, timeout=args.timeout
    )
    ids = [record.get("id") for record in (result_data(body).get("records") or [])] if body else []
    runner.check(
        "Owner KB list contains the created KB",
        body is not None and body.get("code") == 0 and kb_id in ids,
        f"code={body.get('code') if body else None}",
    )

    # 5. Second user + visibility / ownership checks
    runner.request(
        "POST",
        "/api/v1/auth/register",
        payload={"username": second_username, "password": password},
        timeout=args.timeout,
    )
    status, body, _ = runner.request(
        "POST",
        "/api/v1/auth/login",
        payload={"username": second_username, "password": password},
        timeout=args.timeout,
    )
    second_token = result_data(body).get("token") if body else None
    runner.check(
        "Second user login succeeds",
        body is not None and body.get("code") == 0 and bool(second_token),
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "GET", f"/api/v1/knowledge-bases/{kb_id}", token=second_token, timeout=args.timeout
    )
    runner.check(
        "PRIVATE KB is hidden from another user (4040)",
        body is not None and body.get("code") == 4040,
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "PATCH",
        f"/api/v1/knowledge-bases/{kb_id}",
        token=token,
        payload={"description": "public for acceptance", "visibility": "PUBLIC"},
        timeout=args.timeout,
    )
    runner.check(
        "Owner can update KB visibility to PUBLIC",
        body is not None and body.get("code") == 0
        and result_data(body).get("visibility") == "PUBLIC",
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "GET", f"/api/v1/knowledge-bases/{kb_id}", token=second_token, timeout=args.timeout
    )
    runner.check(
        "PUBLIC KB is readable by another user",
        body is not None and body.get("code") == 0 and result_data(body).get("id") == kb_id,
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "PATCH",
        f"/api/v1/knowledge-bases/{kb_id}",
        token=second_token,
        payload={"description": "hijack"},
        timeout=args.timeout,
    )
    runner.check(
        "Non-owner cannot PATCH a PUBLIC KB (4030)",
        body is not None and body.get("code") == 4030,
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "DELETE", f"/api/v1/knowledge-bases/{kb_id}", token=second_token, timeout=args.timeout
    )
    runner.check(
        "Non-owner cannot DELETE a PUBLIC KB (4030)",
        body is not None and body.get("code") == 4030,
        f"code={body.get('code') if body else None}",
    )

    # 6. Document upload and list/read APIs
    upload_bytes = (
        f"# Day 1 acceptance document\n\n"
        f"username={username}\nmarker={stamp}\n"
    ).encode("utf-8")
    status, body, raw = runner.upload(kb_id, token, document_name, upload_bytes)
    upload = result_data(body) if body else {}
    document_id = upload.get("documentId")
    task_id = upload.get("taskId")
    runner.check(
        "Upload succeeds with PENDING document and task ids",
        status == 200 and body is not None and body.get("code") == 0
        and upload.get("fileName") == document_name
        and upload.get("status") == "PENDING"
        and isinstance(document_id, int) and isinstance(task_id, int),
        f"http={status} code={body.get('code') if body else None} resp={raw[:200]}",
    )
    if not (isinstance(document_id, int) and isinstance(task_id, int)):
        print("FATAL: upload failed; cannot continue DB/document checks")
        return 1

    status, body, _ = runner.request(
        "GET", f"/api/v1/knowledge-bases/{kb_id}/documents?page=1&size=20",
        token=token,
        timeout=args.timeout,
    )
    documents = (result_data(body).get("records") or []) if body else []
    runner.check(
        "Document list contains the uploaded document",
        body is not None and body.get("code") == 0
        and any(item.get("id") == document_id for item in documents),
        f"code={body.get('code') if body else None}",
    )

    detail = wait_for_document(runner, token, document_id, {"READY", "FAILED"}, args.timeout)
    runner.check(
        "Document detail becomes READY with chunks after async ingestion",
        detail.get("id") == document_id
        and detail.get("kbId") == kb_id
        and detail.get("status") == "READY"
        and int(detail.get("chunkCount") or 0) >= 1
        and detail.get("errorMessage") in (None, ""),
        f"status={detail.get('status')} chunks={detail.get('chunkCount')} "
        f"error={detail.get('errorMessage')}",
    )

    status, body, _ = runner.request(
        "GET", f"/api/v1/documents/{document_id}", token=second_token, timeout=args.timeout
    )
    runner.check(
        "Another user can read a document from a PUBLIC KB",
        body is not None and body.get("code") == 0 and result_data(body).get("id") == document_id,
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.request(
        "DELETE", f"/api/v1/knowledge-bases/{kb_id}", token=token, timeout=args.timeout
    )
    runner.check(
        "Deleting a KB with documents is rejected (4090)",
        body is not None and body.get("code") == 4090,
        f"code={body.get('code') if body else None}",
    )

    # 7. Upload validation
    status, body, _ = runner.upload(kb_id, token, "malware.exe", b"MZ")
    runner.check(
        "Unsupported file extension is rejected with 6001",
        body is not None and body.get("code") == 6001,
        f"code={body.get('code') if body else None}",
    )

    status, body, _ = runner.upload(kb_id, token, f"empty-{stamp}.md", b"")
    runner.check(
        "Empty file is rejected with 4001",
        body is not None and body.get("code") == 4001,
        f"code={body.get('code') if body else None}",
    )

    # 8. DB verification: async ingestion completed + file exists on disk
    if args.skip_db_check:
        print("[SKIP] DB / file storage verification (--skip-db-check)")
    else:
        try:
            # Wait once more so the DB check cannot race the consumer's transaction.
            detail = wait_for_document(runner, token, document_id, {"READY", "FAILED"}, args.timeout)
            row = run_mysql(
                project_root,
                dotenv,
                "SELECT d.status, d.retry_count, d.chunk_count, d.storage_key, "
                "t.status, t.attempt, t.max_attempts, t.document_id, t.kb_id, t.publish_attempts "
                "FROM kb_document d JOIN kb_ingest_task t ON t.document_id = d.id "
                f"WHERE d.id = {document_id} AND t.id = {task_id}",
            )
            parts = row.split("\t") if row else []
            runner.check(
                "MySQL has READY document and SUCCESS ingest task with chunks and attempts",
                len(parts) == 10 and detail.get("status") == "READY"
                and parts[0] == "READY" and int(parts[2]) > 0
                and parts[4] == "SUCCESS" and int(parts[5]) >= 1
                and parts[6] == "3" and int(parts[7]) == document_id
                and int(parts[8]) == kb_id and int(parts[9]) >= 0,
                f"row={row}",
            )
            if len(parts) == 10:
                storage_dir = Path(dotenv.get("APP_STORAGE_DIR", "./data/files"))
                if not storage_dir.is_absolute():
                    storage_dir = project_root / storage_dir
                stored_path = storage_dir / parts[3]
                runner.check(
                    "Uploaded file exists under APP_STORAGE_DIR/storage_key",
                    stored_path.is_file() and stored_path.stat().st_size == len(upload_bytes),
                    f"path={stored_path}",
                )
        except Exception as exc:  # noqa: BLE001 - acceptance report must show the cause
            runner.check("MySQL / storage verification", False, str(exc))

    print()
    print(f"Day 1 acceptance: {runner.passed} passed, {runner.failed} failed")
    if runner.failed:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
