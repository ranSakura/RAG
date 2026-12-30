#!/usr/bin/env python3
"""Day 5 RAG evaluation harness for the RAG knowledge-base project.

The script uses only the Python standard library. It can:
  * ingest the fixed corpus into a private evaluation knowledge base,
  * run retrieval (VECTOR / HYBRID / optional HYBRID+RERANK) on a fixed QA set,
  * optionally run the real chat API to score citations and refusals,
  * write one reproducible JSON result (queried-by-query and summary metrics).

Typical use, from the repository root, with the app already running:
  python -X utf8 scripts/eval_rag.py ingest
  python -X utf8 scripts/eval_rag.py export-chunks
  python -X utf8 scripts/eval_rag.py run --label hybrid --mode HYBRID --with-answers
  python -X utf8 scripts/eval_rag.py run --label vector --mode VECTOR
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import secrets
import statistics
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parent.parent
WORKSPACE_ROOT = REPO_ROOT.parent
DEFAULT_STATE = WORKSPACE_ROOT / ".tmp" / "rag-eval-state.json"
DEFAULT_CORPUS = REPO_ROOT / "eval" / "rag" / "corpus"
DEFAULT_MANIFEST = REPO_ROOT / "eval" / "rag" / "corpus-manifest.json"
DEFAULT_DATASET = REPO_ROOT / "eval" / "rag" / "dataset.jsonl"
DEFAULT_RESULTS = REPO_ROOT / "eval" / "rag" / "results"
DEFAULT_CHUNKS = WORKSPACE_ROOT / ".tmp" / "rag-eval-chunks.json"

CATEGORIES = ("single_doc", "multi_doc", "unanswerable", "permission")
PERMISSION_CHECKS = (
    "retrieval_non_owner",
    "create_session_non_owner",
    "list_messages_non_owner",
    "ask_non_owner",
)
REFUSAL_PATTERN = re.compile(
    r"没有足够依据|无法回答|无法确定|没有相关信息|未提供|未提到|无法从知识库|不知道"
)
REFUSAL_TEXT = "知识库中没有足够依据"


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


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def sha256_corpus(directory: Path) -> str:
    digest = hashlib.sha256()
    files = sorted(directory.glob("*.md"))
    if not files:
        raise RuntimeError(f"No corpus documents found in {directory}")
    for path in files:
        digest.update(path.name.encode("utf-8"))
        digest.update(b"\n")
        digest.update(path.read_bytes())
        digest.update(b"\n")
    return digest.hexdigest()


def result_data(body: dict | None) -> dict:
    return (body or {}).get("data") or {}


def ensure_success(body: dict | None, action: str) -> dict:
    if not isinstance(body, dict) or body.get("code") != 0:
        raise RuntimeError(f"{action} failed: {body}")
    return result_data(body)


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, int(round(p * (len(ordered) - 1)))))
    return round(ordered[index], 2)


def latency_stats(values: list[float]) -> dict:
    if not values:
        return {"count": 0, "avg_ms": 0.0, "p50_ms": 0.0, "p95_ms": 0.0}
    return {
        "count": len(values),
        "avg_ms": round(sum(values) / len(values), 2),
        "p50_ms": percentile(values, 0.5),
        "p95_ms": percentile(values, 0.95),
    }


class Api:
    def __init__(self, base_url: str) -> None:
        self.base_url = base_url.rstrip("/")

    def _send(self, method: str, path: str, *, token: str | None = None,
              payload: dict | None = None, raw_body: bytes | None = None,
              content_type: str | None = None,
              timeout: float = 120.0) -> tuple[int, str]:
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
        request = urllib.request.Request(self.base_url + path, data=data,
                                         headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, response.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            return exc.code, exc.read().decode("utf-8", errors="replace")

    def request(self, method: str, path: str, *, token: str | None = None,
                payload: dict | None = None,
                timeout: float = 120.0) -> tuple[int, dict | None, str]:
        status, text = self._send(method, path, token=token, payload=payload, timeout=timeout)
        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            parsed = None
        return status, parsed, text

    def upload(self, kb_id: int, token: str, filename: str, content: bytes) -> dict:
        boundary = "----RagEval" + secrets.token_hex(12)
        head = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: text/markdown\r\n\r\n"
        ).encode("utf-8")
        tail = f"\r\n--{boundary}--\r\n".encode("utf-8")
        status, text = self._send(
            "POST", f"/api/v1/knowledge-bases/{kb_id}/documents", token=token,
            raw_body=head + content + tail,
            content_type=f"multipart/form-data; boundary={boundary}", timeout=60.0,
        )
        try:
            return result_data(json.loads(text))
        except json.JSONDecodeError as exc:
            raise RuntimeError(f"Upload {filename} returned HTTP {status}: {text}") from exc


def register_and_login(api: Api, username: str, password: str) -> str:
    api.request("POST", "/api/v1/auth/register",
                payload={"username": username, "password": password})
    _, body, text = api.request("POST", "/api/v1/auth/login",
                                payload={"username": username, "password": password})
    token = result_data(body).get("token")
    if not token:
        raise RuntimeError(f"Login failed: {body or text}")
    return token


def wait_for_document(api: Api, token: str, document_id: int, timeout: float = 180.0) -> dict:
    detail: dict = {}
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        _, body, _ = api.request("GET", f"/api/v1/documents/{document_id}", token=token, timeout=20.0)
        if body is not None and body.get("code") == 0:
            detail = result_data(body)
            if detail.get("status") in {"READY", "FAILED"}:
                return detail
        time.sleep(0.4)
    return detail


def create_kb(api: Api, token: str, name: str) -> int:
    _, body, text = api.request(
        "POST", "/api/v1/knowledge-bases", token=token,
        payload={"name": name, "description": "Fixed Day 5 evaluation corpus",
                 "visibility": "PRIVATE"})
    value = ensure_success(body, "Create evaluation knowledge base").get("id")
    if not isinstance(value, int):
        raise RuntimeError(f"Knowledge base id missing: {body or text}")
    return value


def load_manifest(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def validate_corpus(corpus_dir: Path, manifest: dict) -> list[Path]:
    files = sorted(corpus_dir.glob("*.md"))
    if not files:
        raise RuntimeError(f"No corpus documents found in {corpus_dir}")
    entries = {entry["file"]: entry for entry in manifest.get("documents") or []}
    names = {path.name for path in files}
    if names != set(entries):
        raise RuntimeError("Corpus file set differs from corpus-manifest.json; regenerate the manifest")
    for path in files:
        if sha256_file(path) != entries[path.name]["sha256"]:
            raise RuntimeError(f"{path.name} differs from its manifest sha256")
    return files


def load_dataset(path: Path, manifest: dict, chunk_counts: dict[str, int]) -> tuple[list[dict], str]:
    if not path.exists():
        raise RuntimeError(f"Dataset file not found: {path}")
    raw = path.read_bytes()
    entries: list[dict] = []
    for line_no, line in enumerate(raw.decode("utf-8").splitlines(), start=1):
        if not line.strip():
            continue
        try:
            item = json.loads(line)
        except json.JSONDecodeError as exc:
            raise RuntimeError(f"{path}:{line_no}: invalid JSON: {exc}") from exc
        entries.append(item)
    ids: set[str] = set()
    manifest_names = {entry["file"] for entry in manifest.get("documents") or []}
    for item in entries:
        id_ = item.get("id")
        if not isinstance(id_, str) or not id_:
            raise RuntimeError(f"Invalid dataset id: {item}")
        if id_ in ids:
            raise RuntimeError(f"Duplicate dataset id: {id_}")
        ids.add(id_)
        if item.get("category") not in CATEGORIES:
            raise RuntimeError(f"{id_}: category must be one of {CATEGORIES}")
        if not isinstance(item.get("question"), str) or not item["question"].strip():
            raise RuntimeError(f"{id_}: question is required")
        if not isinstance(item.get("answerable"), bool):
            raise RuntimeError(f"{id_}: answerable must be boolean")
        refs = item.get("relevant_chunk_ids") or []
        if not isinstance(refs, list):
            raise RuntimeError(f"{id_}: relevant_chunk_ids must be a list")
        if item["category"] in {"single_doc", "multi_doc"}:
            if not item["answerable"] or not refs:
                raise RuntimeError(f"{id_}: answerable retrieval questions need relevant_chunk_ids")
            if item["category"] == "single_doc" and len({ref.split(":")[0] for ref in refs}) != 1:
                raise RuntimeError(f"{id_}: single_doc question must reference exactly one document")
            if item["category"] == "multi_doc" and len({ref.split(":")[0] for ref in refs}) < 2:
                raise RuntimeError(f"{id_}: multi_doc question must reference at least two documents")
        elif refs:
            raise RuntimeError(f"{id_}: unanswerable/permission questions must not have relevant chunks")
        if item["category"] == "unanswerable" and item["answerable"]:
            raise RuntimeError(f"{id_}: unanswerable questions must have answerable=false")
        if item["category"] != "unanswerable" and item["category"] != "permission" and not item["answerable"]:
            raise RuntimeError(f"{id_}: retrieval questions must be answerable")
        if item["category"] == "permission" and item.get("permission_check") not in PERMISSION_CHECKS:
            raise RuntimeError(f"{id_}: permission_check must be one of {PERMISSION_CHECKS}")
        for ref in refs:
            if ":" not in ref:
                raise RuntimeError(f"{id_}: invalid related chunk id {ref!r}")
            name, raw_index = ref.rsplit(":", 1)
            if name not in manifest_names:
                raise RuntimeError(f"{id_}: unknown corpus document {name}")
            if not raw_index.isdigit():
                raise RuntimeError(f"{id_}: invalid chunk index in {ref!r}")
            index = int(raw_index)
            if index < 0 or index >= chunk_counts.get(name, 0):
                raise RuntimeError(f"{id_}: chunk index out of range for {name}: {index}")
    return entries, hashlib.sha256(raw).hexdigest()


def api_retrieve(api: Api, token: str, kb_id: int, question: str, mode: str, top_k: int) -> tuple[list[dict], float, bool]:
    payload: dict[str, Any] = {"query": question, "topK": top_k}
    if mode == "HYBRID_RERANK":
        payload["mode"] = "HYBRID"
        payload["rerank"] = True
    else:
        payload["mode"] = mode
        payload["rerank"] = False
    started = time.perf_counter()
    _, body, text = api.request(
        "POST", f"/api/v1/knowledge-bases/{kb_id}/retrieval", token=token,
        payload=payload, timeout=180.0)
    latency_ms = round((time.perf_counter() - started) * 1000.0, 2)
    data = ensure_success(body, f"Retrieval mode={mode}")
    return data.get("hits") or [], float(data.get("latencyMs") or latency_ms), bool(data.get("grounded"))


def score_retrieval(hits: list[dict], relevant_ids: set[str], top_k: int) -> dict:
    top = hits[:top_k]
    seen: set[str] = set()
    first_rank: int | None = None
    for index, hit in enumerate(top, start=1):
        chunk_id = str(hit.get("chunkId") or "")
        if chunk_id in relevant_ids and chunk_id not in seen:
            seen.add(chunk_id)
            if first_rank is None:
                first_rank = index
        if relevant_ids and first_rank is not None and len(seen) == len(relevant_ids):
            # Keep scanning for recall only up to top; ranks beyond are irrelevant.
            pass
    return {
        "hit_at_5": 1.0 if seen else 0.0,
        "recall_at_5": round(len(seen & relevant_ids) / len(relevant_ids), 6) if relevant_ids else 0.0,
        "mrr": round(1.0 / first_rank, 6) if first_rank else 0.0,
        "first_relevant_rank": first_rank,
        "matched_chunk_ids": sorted(seen),
    }


def citation_correctness(citations: list[dict], relevant_ids: set[str]) -> dict:
    cited_ids: list[str] = []
    for citation in citations:
        value = citation.get("chunkId")
        if value:
            cited_ids.append(str(value))
    correct = [value for value in cited_ids if value in relevant_ids]
    return {
        "citations": len(cited_ids),
        "correct_citations": len(correct),
        "covered_relevant": len(set(correct) & relevant_ids),
        "citation_precision": round(len(correct) / len(cited_ids), 6) if cited_ids else None,
        "citation_coverage": round(len(set(correct) & relevant_ids) / len(relevant_ids), 6) if relevant_ids else None,
        "incorrect_chunk_ids": sorted(set(cited_ids) - relevant_ids),
    }


def create_session(api: Api, token: str, kb_id: int, title: str) -> int:
    _, body, text = api.request(
        "POST", f"/api/v1/knowledge-bases/{kb_id}/chat-sessions", token=token,
        payload={"title": title}, timeout=30.0)
    value = ensure_success(body, "Create chat session").get("id")
    if not isinstance(value, int):
        raise RuntimeError(f"Chat session id missing: {body or text}")
    return value


def cmd_ingest(args: argparse.Namespace) -> int:
    state_path = Path(args.state)
    if state_path.exists():
        raise RuntimeError(f"State file already exists: {state_path}. Delete it first for a fresh corpus upload.")
    manifest = load_manifest(Path(args.manifest))
    files = validate_corpus(Path(args.corpus), manifest)
    api = Api(args.base_url)
    stamp = datetime.now().strftime("%m%d%H%M%S") + secrets.token_hex(2)
    username = "eval_rag_" + stamp
    password = "RagEvalPass123!"
    token = register_and_login(api, username, password)
    kb_id = create_kb(api, token, "day5-eval-" + stamp)
    print(f"Created private evaluation KB {kb_id} for user {username}")
    documents: dict[str, dict] = {}
    for path in files:
        uploaded = api.upload(kb_id, token, path.name, path.read_bytes())
        document_id = uploaded.get("documentId")
        if not isinstance(document_id, int):
            raise RuntimeError(f"Upload {path.name} did not return documentId: {uploaded}")
        detail = wait_for_document(api, token, document_id, timeout=args.timeout)
        if detail.get("status") != "READY":
            raise RuntimeError(f"Document {path.name} did not become READY: {detail}")
        documents[path.name] = {
            "documentId": document_id,
            "status": detail.get("status"),
            "chunkCount": detail.get("chunkCount"),
            "fileName": detail.get("fileName") or path.name,
        }
        print(f"  READY {path.name} documentId={document_id} chunks={detail.get('chunkCount')}")
    state = {
        "version": 1,
        "created_at": utc_now(),
        "base_url": args.base_url.rstrip("/"),
        "username": username,
        "password": password,
        "kb_id": kb_id,
        "corpus_sha256": sha256_corpus(Path(args.corpus)),
        "manifest_sha256": sha256_file(Path(args.manifest)),
        "source_commit": manifest.get("source_commit"),
        "documents": documents,
        "total_chunks": sum(int(doc.get("chunkCount") or 0) for doc in documents.values()),
    }
    state_path.parent.mkdir(parents=True, exist_ok=True)
    state_path.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"Saved eval state to {state_path} (total chunks={state['total_chunks']})")
    return 0


def fetch_all_chunks(api: Api, token: str, document_id: int, page_size: int = 100) -> list[dict]:
    records: list[dict] = []
    page = 1
    while True:
        _, body, text = api.request(
            "GET", f"/api/v1/documents/{document_id}/chunks?page={page}&size={page_size}",
            token=token, timeout=30.0)
        data = ensure_success(body, f"List chunks for document {document_id}")
        batch = data.get("records") or []
        records.extend(batch)
        total = int(data.get("total") or 0)
        if len(records) >= total or not batch:
            return records
        page += 1


def cmd_export_chunks(args: argparse.Namespace) -> int:
    state = json.loads(Path(args.state).read_text(encoding="utf-8"))
    api = Api(args.base_url or state["base_url"])
    token = register_and_login(api, state["username"], state["password"])
    result: dict[str, dict] = {}
    for name, document in state["documents"].items():
        chunks = fetch_all_chunks(api, token, document["documentId"])
        result[name] = {
            "documentId": document["documentId"],
            "chunkCount": document.get("chunkCount"),
            "chunks": chunks,
        }
        print(f"  {name}: {len(chunks)} chunks")
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"Wrote {output}")
    return 0


def cmd_run(args: argparse.Namespace) -> int:
    state_path = Path(args.state)
    state = json.loads(state_path.read_text(encoding="utf-8"))
    manifest = load_manifest(Path(args.manifest))
    files = validate_corpus(Path(args.corpus), manifest)
    if sha256_corpus(Path(args.corpus)) != state["corpus_sha256"]:
        raise RuntimeError("Corpus changed since ingest; fixed evaluation requires the same corpus files.")
    if sha256_file(Path(args.manifest)) != state["manifest_sha256"]:
        raise RuntimeError("Corpus manifest changed since ingest.")
    chunk_counts = {name: int(doc.get("chunkCount") or 0) for name, doc in state["documents"].items()}
    dataset, dataset_hash = load_dataset(Path(args.dataset), manifest, chunk_counts)
    if args.mode not in {"VECTOR", "HYBRID", "HYBRID_RERANK"}:
        raise RuntimeError("mode must be VECTOR, HYBRID or HYBRID_RERANK")
    if args.with_answers and args.mode not in {"HYBRID", "HYBRID_RERANK"}:
        raise RuntimeError("--with-answers is only supported for HYBRID or HYBRID_RERANK")
    top_k = args.top_k
    if top_k < 1 or top_k > 20:
        raise RuntimeError("top_k must be between 1 and 20")

    api = Api(args.base_url or state["base_url"])
    owner_token = register_and_login(api, state["username"], state["password"])
    other_token = register_and_login(api, args.other_username, "RagEvalPass123!")
    kb_id = state["kb_id"]

    probe_session_id = create_session(api, owner_token, kb_id, "权限校验会话")
    permission_results: dict[str, dict] = {
        "retrieval_non_owner": {
            "passed": _check_code(api, "POST", f"/api/v1/knowledge-bases/{kb_id}/retrieval",
                                  other_token, {"query": "权限校验", "topK": 5, "mode": "HYBRID"}, 4030),
        },
        "create_session_non_owner": {
            "passed": _check_code(api, "POST", f"/api/v1/knowledge-bases/{kb_id}/chat-sessions",
                                  other_token, {"title": "越权"}, 4030),
        },
        "list_messages_non_owner": {
            "passed": _check_code(api, "GET", f"/api/v1/chat-sessions/{probe_session_id}/messages",
                                  other_token, None, 4030),
        },
        "ask_non_owner": {
            "passed": _check_code(api, "POST", f"/api/v1/chat-sessions/{probe_session_id}/messages?stream=false",
                                  other_token, {"question": "越权提问", "topK": 5}, 4030),
        },
    }

    records: list[dict] = []
    chat_retries = 0
    for item in dataset:
        id_ = item["id"]
        category = item["category"]
        record: dict[str, Any] = {
            "id": id_,
            "category": category,
            "question": item["question"],
            "answerable": bool(item["answerable"]),
            "reference_answer": item.get("reference_answer"),
        }
        if category == "permission":
            check = item["permission_check"]
            record["permission_check"] = check
            record["permission_passed"] = permission_results[check]["passed"]
            records.append(record)
            print(f"  {id_} permission {check}={'PASS' if record['permission_passed'] else 'FAIL'}")
            continue

        canonical_refs = list(item.get("relevant_chunk_ids") or [])
        api_relevant: set[str] = set()
        for ref in canonical_refs:
            name, raw_index = ref.rsplit(":", 1)
            api_relevant.add(f"{state['documents'][name]['documentId']}:{raw_index}")
        record["relevant_chunk_ids"] = sorted(api_relevant)
        record["relevant_corpus_refs"] = canonical_refs

        try:
            hits, retrieval_latency, retrieval_grounded = api_retrieve(
                api, owner_token, kb_id, item["question"], args.mode, top_k)
            record["retrieval"] = {
                "latency_ms": retrieval_latency,
                "grounded": retrieval_grounded,
                "hits": [
                    {
                        "refNo": hit.get("refNo"),
                        "chunkId": hit.get("chunkId"),
                        "documentId": hit.get("documentId"),
                        "documentName": hit.get("documentName"),
                        "chunkIndex": hit.get("chunkIndex"),
                        "sectionPath": hit.get("sectionPath"),
                        "pageNo": hit.get("pageNo"),
                        "score": hit.get("score"),
                    }
                    for hit in hits
                ],
            }
            if item["answerable"]:
                record["retrieval"].update(score_retrieval(hits, api_relevant, top_k))
        except Exception as exc:  # noqa: BLE001 - keep per-question failure in the result
            record["retrieval"] = {"error": str(exc)}
            records.append(record)
            print(f"  {id_} retrieval ERROR: {exc}")
            continue

        if args.with_answers:
            max_attempts = 1 + max(0, args.answer_retries)
            for attempt in range(1, max_attempts + 1):
                try:
                    session_id = create_session(api, owner_token, kb_id, f"eval-{id_}")
                    started = time.perf_counter()
                    _, body, text = api.request(
                        "POST", f"/api/v1/chat-sessions/{session_id}/messages?stream=false",
                        token=owner_token, payload={"question": item["question"], "topK": top_k},
                        timeout=args.answer_timeout)
                    elapsed_ms = round((time.perf_counter() - started) * 1000.0, 2)
                    data = ensure_success(body, f"Chat {id_}")
                    answer = str(data.get("answer") or "")
                    citations = data.get("citations") or []
                    answer_record = {
                        "session_id": session_id,
                        "user_message_id": data.get("userMessageId"),
                        "assistant_message_id": data.get("assistantMessageId"),
                        "text": answer,
                        "usage": data.get("usage"),
                        "latency_ms": data.get("latencyMs") or elapsed_ms,
                        "model": data.get("model"),
                        "attempt": attempt,
                        "refusal_detected": bool(REFUSAL_PATTERN.search(answer)),
                        "system_refusal": answer.strip() == REFUSAL_TEXT and not citations,
                        "cited_chunk_ids": sorted(
                            {str(citation.get("chunkId")) for citation in citations if citation.get("chunkId")}),
                    }
                    if item["answerable"]:
                        answer_record.update(citation_correctness(citations, api_relevant))
                    else:
                        answer_record["citations"] = len(citations)
                        answer_record["citations_not_empty"] = bool(citations)
                    record["answer"] = answer_record
                    if attempt > 1:
                        chat_retries += 1
                    break
                except Exception as exc:  # noqa: BLE001
                    if attempt < max_attempts:
                        print(f"  {id_} chat attempt {attempt}/{max_attempts} ERROR: {exc}; retrying")
                        time.sleep(args.answer_retry_delay)
                    else:
                        record["answer"] = {"error": str(exc), "attempts": attempt}
                        print(f"  {id_} chat ERROR after {attempt} attempt(s): {exc}")

        records.append(record)
        if "retrieval" in record and "hit_at_5" in record["retrieval"]:
            extra = f" grounded={record['retrieval'].get('grounded')}"
            if args.with_answers and "answer" in record and "citation_precision" in record["answer"]:
                extra += f" cit_prec={record['answer']['citation_precision']} refusal={record['answer'].get('refusal_detected')}"
            print(f"  {id_} hit@5={record['retrieval']['hit_at_5']} recall@5={record['retrieval']['recall_at_5']} mrr={record['retrieval']['mrr']}{extra}")
        else:
            print(f"  {id_} retrieval_ok grounded={(record.get('retrieval') or {}).get('grounded')}")

    retrieval_records = [r for r in records if r["category"] in {"single_doc", "multi_doc"} and "hit_at_5" in (r.get("retrieval") or {})]
    grounding_records = [
        r for r in records
        if r["category"] in {"single_doc", "multi_doc", "unanswerable"}
        and "grounded" in (r.get("retrieval") or {})
    ]
    grounding_by_category: dict[str, dict[str, Any]] = {}
    for category in ("single_doc", "multi_doc", "unanswerable"):
        subset = [r for r in grounding_records if r["category"] == category]
        if subset:
            grounding_by_category[category] = {
                "questions": len(subset),
                "grounded": sum(1 for r in subset if r["retrieval"]["grounded"]),
                "grounded_rate": round(
                    sum(1 for r in subset if r["retrieval"]["grounded"]) / len(subset), 6),
            }
    tp = sum(1 for r in grounding_records if r["answerable"] and r["retrieval"]["grounded"])
    fn = sum(1 for r in grounding_records if r["answerable"] and not r["retrieval"]["grounded"])
    fp = sum(1 for r in grounding_records if not r["answerable"] and r["retrieval"]["grounded"])
    tn = sum(1 for r in grounding_records if not r["answerable"] and not r["retrieval"]["grounded"])
    aggregate: dict[str, Any] = {
        "retrieval": {
            "evaluated_questions": len(retrieval_records),
            "answerable_questions": sum(1 for r in records if r["answerable"]),
            "hit_at_5": round(sum(r["retrieval"]["hit_at_5"] for r in retrieval_records) / len(retrieval_records), 6) if retrieval_records else 0.0,
            "recall_at_5": round(sum(r["retrieval"]["recall_at_5"] for r in retrieval_records) / len(retrieval_records), 6) if retrieval_records else 0.0,
            "mrr": round(sum(r["retrieval"]["mrr"] for r in retrieval_records) / len(retrieval_records), 6) if retrieval_records else 0.0,
            "by_category": {},
            "latency": latency_stats([r["retrieval"]["latency_ms"] for r in records if "retrieval" in r and "latency_ms" in r["retrieval"]]),
        },
        "grounding": {
            "evaluated_questions": len(grounding_records),
            "expected_grounded": tp + fn,
            "predicted_grounded": tp + fp,
            "true_positive": tp,
            "false_negative": fn,
            "false_positive": fp,
            "true_negative": tn,
            "precision": round(tp / (tp + fp), 6) if (tp + fp) else None,
            "recall": round(tp / (tp + fn), 6) if (tp + fn) else None,
            "accuracy": round((tp + tn) / len(grounding_records), 6) if grounding_records else None,
            "false_grounded_rate": round(fp / (fp + tn), 6) if (fp + tn) else None,
            "by_category": grounding_by_category,
        },
        "permission": {
            "total_checks": len(permission_results),
            "passed": sum(1 for value in permission_results.values() if value["passed"]),
            "checks": permission_results,
        },
        "dataset": {
            "total_items": len(dataset),
            "categories": {name: sum(1 for item in dataset if item["category"] == name) for name in CATEGORIES},
            "sha256": dataset_hash,
        },
        "errors": {
            "retrieval_errors": sum(1 for r in records if "error" in (r.get("retrieval") or {})),
            "chat_errors": sum(1 for r in records if "error" in (r.get("answer") or {})),
            "chat_retries": chat_retries,
        },
    }
    for category in ("single_doc", "multi_doc"):
        subset = [r for r in retrieval_records if r["category"] == category]
        if subset:
            aggregate["retrieval"]["by_category"][category] = {
                "questions": len(subset),
                "hit_at_5": round(sum(r["retrieval"]["hit_at_5"] for r in subset) / len(subset), 6),
                "recall_at_5": round(sum(r["retrieval"]["recall_at_5"] for r in subset) / len(subset), 6),
                "mrr": round(sum(r["retrieval"]["mrr"] for r in subset) / len(subset), 6),
            }

    if args.with_answers:
        answer_records = [r for r in records if "answer" in r and "text" in r["answer"]]
        answerable_answers = [r for r in answer_records if r["answerable"]]
        unanswerable_answers = [r for r in answer_records if not r["answerable"]]
        cited = [r["answer"] for r in answerable_answers if "citation_precision" in r["answer"]]
        total_citations = sum(a["citations"] for a in cited)
        correct_citations = sum(a["correct_citations"] for a in cited)
        aggregate["answer"] = {
            "answered": len(answer_records),
            "answerable_answered": len(answerable_answers),
            "unanswerable_answered": len(unanswerable_answers),
            "answerable_with_citations": sum(1 for r in answerable_answers if r["answer"].get("citations")),
            "citation_precision": round(correct_citations / total_citations, 6) if total_citations else None,
            "citation_coverage": round(
                sum(a["citation_coverage"] for a in cited) / len(cited), 6) if cited else None,
            "citation_totals": {"citations": total_citations, "correct": correct_citations},
            "refusal_accuracy": round(
                sum(1 for r in unanswerable_answers if r["answer"]["refusal_detected"]) / len(unanswerable_answers), 6)
                if unanswerable_answers else None,
            "false_refusal_rate": round(
                sum(1 for r in answerable_answers if r["answer"].get("system_refusal")) / len(answerable_answers), 6)
                if answerable_answers else None,
            "answerable_refusal_mentions": sum(
                1 for r in answerable_answers
                if r["answer"].get("refusal_detected") and not r["answer"].get("system_refusal")),
            "unanswerable_with_citations": sum(1 for r in unanswerable_answers if r["answer"].get("citations_not_empty")),
            "answer_latency": latency_stats([float(r["answer"]["latency_ms"]) for r in answer_records if r["answer"].get("latency_ms") is not None]),
            "usage": {
                "prompt_tokens": sum(int((r["answer"].get("usage") or {}).get("promptTokens") or 0) for r in answer_records),
                "completion_tokens": sum(int((r["answer"].get("usage") or {}).get("completionTokens") or 0) for r in answer_records),
            },
            "models": sorted({str(r["answer"].get("model")) for r in answer_records if r["answer"].get("model")}),
        }

    env = load_dotenv(REPO_ROOT / ".env")
    result = {
        "label": args.label,
        "generated_at": utc_now(),
        "base_url": args.base_url or state["base_url"],
        "kb_id": kb_id,
        "mode": args.mode,
        "top_k": top_k,
        "with_answers": args.with_answers,
        "source_commit": state.get("source_commit"),
        "corpus_sha256": state["corpus_sha256"],
        "manifest_sha256": state["manifest_sha256"],
        "dataset_sha256": dataset_hash,
        "embedding_provider": env.get("EMBEDDING_PROVIDER"),
        "embedding_model": env.get("EMBEDDING_MODEL"),
        "llm_provider": env.get("LLM_PROVIDER"),
        "llm_model": env.get("LLM_MODEL"),
        "probe_session_id": probe_session_id,
        "aggregate": aggregate,
        "records": records,
    }
    output_dir = Path(args.output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    output_path = output_dir / f"{args.label}.json"
    output_path.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(aggregate, ensure_ascii=False, indent=2))
    print(f"Wrote {output_path}")
    return 0


def _check_code(api: Api, method: str, path: str, token: str, payload: dict | None,
                expected_code: int) -> bool:
    _, body, _ = api.request(method, path, token=token, payload=payload, timeout=30.0)
    return bool(body and body.get("code") == expected_code)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Day 5 RAG evaluation harness")
    sub = parser.add_subparsers(dest="command", required=True)

    ingest = sub.add_parser("ingest", help="create the private eval KB and upload the fixed corpus")
    ingest.add_argument("--base-url", default="http://127.0.0.1:8080")
    ingest.add_argument("--state", default=str(DEFAULT_STATE))
    ingest.add_argument("--corpus", default=str(DEFAULT_CORPUS))
    ingest.add_argument("--manifest", default=str(DEFAULT_MANIFEST))
    ingest.add_argument("--timeout", type=float, default=240.0)

    export = sub.add_parser("export-chunks", help="export chunks to a temp JSON for authoring/review")
    export.add_argument("--state", default=str(DEFAULT_STATE))
    export.add_argument("--base-url", default=None)
    export.add_argument("--output", default=str(DEFAULT_CHUNKS))

    run = sub.add_parser("run", help="run retrieval (and optionally chat) over the fixed dataset")
    run.add_argument("--label", required=True)
    run.add_argument("--mode", default="HYBRID", choices=("VECTOR", "HYBRID", "HYBRID_RERANK"))
    run.add_argument("--with-answers", action="store_true")
    run.add_argument("--top-k", type=int, default=5)
    run.add_argument("--state", default=str(DEFAULT_STATE))
    run.add_argument("--dataset", default=str(DEFAULT_DATASET))
    run.add_argument("--corpus", default=str(DEFAULT_CORPUS))
    run.add_argument("--manifest", default=str(DEFAULT_MANIFEST))
    run.add_argument("--output-dir", default=str(DEFAULT_RESULTS))
    run.add_argument("--base-url", default=None)
    run.add_argument("--other-username", default=None)
    run.add_argument("--answer-timeout", type=float, default=240.0)
    run.add_argument("--answer-retries", type=int, default=2)
    run.add_argument("--answer-retry-delay", type=float, default=1.0)
    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    if getattr(args, "other_username", None) is None and hasattr(args, "other_username"):
        args.other_username = "eval_rag_other_" + datetime.now().strftime("%m%d%H%M%S")
    try:
        if args.command == "ingest":
            return cmd_ingest(args)
        if args.command == "export-chunks":
            return cmd_export_chunks(args)
        return cmd_run(args)
    except Exception as exc:  # noqa: BLE001 - CLI failure should be concise
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
