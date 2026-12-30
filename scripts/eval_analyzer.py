#!/usr/bin/env python3
"""Elasticsearch analyzer A/B evaluation for the RAG project.

The script is intentionally limited to the Python standard library. It creates
a private evaluation knowledge base, ingests the fixed corpus, and measures
retrieval with the current analyzer. Run ``reindex`` after changing the index
mapping, then run ``run`` again with the same fixed query set.

Typical usage (from the repository root, app already running):
  python -X utf8 scripts/eval_analyzer.py ingest
  python -X utf8 scripts/eval_analyzer.py run --label cjk-baseline
  # after installing IK, changing EsChunkIndexer, rebuilding and restarting:
  python -X utf8 scripts/eval_analyzer.py reindex
  python -X utf8 scripts/eval_analyzer.py run --label ik
"""

from __future__ import annotations

import argparse
import hashlib
import json
import secrets
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parent.parent
WORKSPACE_ROOT = REPO_ROOT.parent
DEFAULT_STATE = WORKSPACE_ROOT / ".tmp" / "analyzer-eval-state.json"
DEFAULT_CORPUS = REPO_ROOT / "eval" / "analyzer" / "corpus"
DEFAULT_QUERIES = REPO_ROOT / "eval" / "analyzer" / "queries.json"
DEFAULT_RESULTS = REPO_ROOT / "eval" / "analyzer" / "results"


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
        status, text = self._send(method, path, token=token, payload=payload,
                                  timeout=timeout)
        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            parsed = None
        return status, parsed, text

    def upload(self, kb_id: int, token: str, filename: str, content: bytes) -> dict:
        boundary = "----RagAnalyzerEval" + secrets.token_hex(12)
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


class Es:
    def __init__(self, url: str) -> None:
        self.url = url.rstrip("/")

    def _send(self, method: str, path: str, payload: dict | None = None,
              timeout: float = 60.0) -> tuple[int, dict | None, float]:
        data = None
        headers: dict[str, str] = {}
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        request = urllib.request.Request(self.url + path, data=data,
                                         headers=headers, method=method)
        started = time.perf_counter()
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                raw = response.read().decode("utf-8", errors="replace")
                elapsed_ms = (time.perf_counter() - started) * 1000.0
                return response.status, json.loads(raw) if raw else None, elapsed_ms
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"ES {method} {path} returned HTTP {exc.code}: {body}") from exc

    def get(self, path: str) -> tuple[int, dict | None, float]:
        return self._send("GET", path)

    def post(self, path: str, payload: dict) -> tuple[int, dict | None, float]:
        return self._send("POST", path, payload)


def register_and_login(api: Api, username: str, password: str) -> str:
    api.request("POST", "/api/v1/auth/register",
                payload={"username": username, "password": password})
    _, body, text = api.request("POST", "/api/v1/auth/login",
                                payload={"username": username, "password": password})
    token = result_data(body).get("token")
    if not token:
        raise RuntimeError(f"Login failed: {body or text}")
    return token


def wait_for_document(api: Api, token: str, document_id: int,
                      timeout: float = 180.0) -> dict:
    detail: dict = {}
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        _, body, _ = api.request("GET", f"/api/v1/documents/{document_id}", token=token,
                                 timeout=20.0)
        if body is not None and body.get("code") == 0:
            detail = result_data(body)
            if detail.get("status") in {"READY", "FAILED"}:
                return detail
        time.sleep(0.4)
    return detail


def create_kb(api: Api, token: str, name: str) -> int:
    _, body, text = api.request(
        "POST", "/api/v1/knowledge-bases", token=token,
        payload={"name": name, "description": "Fixed analyzer evaluation corpus",
                 "visibility": "PRIVATE"})
    value = ensure_success(body, "Create evaluation knowledge base").get("id")
    if not isinstance(value, int):
        raise RuntimeError(f"Knowledge base id missing: {body or text}")
    return value


def load_queries(path: Path) -> tuple[dict, list[dict], str]:
    raw = path.read_bytes()
    parsed = json.loads(raw.decode("utf-8"))
    queries = parsed.get("queries")
    if not isinstance(queries, list) or not queries:
        raise RuntimeError(f"No queries found in {path}")
    return parsed, queries, hashlib.sha256(raw).hexdigest()


def load_corpus(directory: Path) -> list[Path]:
    files = sorted(directory.glob("*.md"))
    if not files:
        raise RuntimeError(f"No corpus documents found in {directory}")
    return files


def cmd_ingest(args: argparse.Namespace) -> int:
    state_path = Path(args.state)
    if state_path.exists():
        raise RuntimeError(f"State file already exists: {state_path}. Delete it first for a fresh corpus upload.")

    corpus_dir = Path(args.corpus)
    files = load_corpus(corpus_dir)
    _, queries, query_hash = load_queries(Path(args.queries))
    file_names = {path.name for path in files}
    for query in queries:
        for name in query.get("relevant_documents") or []:
            if name not in file_names:
                raise RuntimeError(f"Query {query.get('id')} references missing corpus file {name}")

    api = Api(args.base_url)
    stamp = datetime.now().strftime("%m%d%H%M%S") + secrets.token_hex(2)
    username = "eval_analyzer_" + stamp
    password = "RagEvalPass123!"
    token = register_and_login(api, username, password)
    kb_id = create_kb(api, token, "analyzer-eval-" + stamp)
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
        }
        print(f"  READY {path.name} documentId={document_id} chunks={detail.get('chunkCount')}")

    state = {
        "version": 1,
        "created_at": utc_now(),
        "base_url": args.base_url.rstrip("/"),
        "username": username,
        "password": password,
        "kb_id": kb_id,
        "queries_path": str(Path(args.queries).resolve()),
        "queries_sha256": query_hash,
        "corpus_sha256": sha256_corpus(corpus_dir),
        "documents": documents,
    }
    state_path.parent.mkdir(parents=True, exist_ok=True)
    state_path.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"Saved evaluation state to {state_path}")
    print(f"Ready to run: python -X utf8 scripts/eval_analyzer.py run --label cjk-baseline")
    return 0


def cmd_reindex(args: argparse.Namespace) -> int:
    state_path = Path(args.state)
    state = json.loads(state_path.read_text(encoding="utf-8"))
    api = Api(args.base_url or state["base_url"])
    token = register_and_login(api, state["username"], state["password"])
    documents: dict[str, dict] = state["documents"]
    for name, document in documents.items():
        _, body, text = api.request(
            "POST", f"/api/v1/documents/{document['documentId']}/reindex", token=token,
            timeout=30.0)
        ensure_success(body, f"Reindex {name}")
        detail = wait_for_document(api, token, document["documentId"], timeout=args.timeout)
        if detail.get("status") != "READY":
            raise RuntimeError(f"Reindex {name} did not finish READY: {detail}")
        document["status"] = detail.get("status")
        document["chunkCount"] = detail.get("chunkCount")
        print(f"  REINDEXED {name} documentId={document['documentId']} chunks={detail.get('chunkCount')}")
    state["last_reindex_at"] = utc_now()
    state_path.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"All {len(documents)} documents reindexed; state updated in {state_path}")
    return 0


def first_relevant_rank(names: list[str], relevant: set[str]) -> int | None:
    for index, name in enumerate(names, start=1):
        if name in relevant:
            return index
    return None


def score_query(names: list[str], relevant: set[str], k: int) -> dict:
    top_names = names[:k]
    matched = {name for name in top_names if name in relevant}
    rank = first_relevant_rank(top_names, relevant)
    return {
        "hit_at_5": 1 if matched else 0,
        "recall_at_5": round(len(matched) / len(relevant), 6) if relevant else 0.0,
        "reciprocal_rank": round(1.0 / rank, 6) if rank else 0.0,
        "first_relevant_rank": rank,
    }


def aggregate(metrics: list[dict], latencies: list[float]) -> dict:
    if not metrics:
        raise RuntimeError("No metrics to aggregate")
    latencies = sorted(latencies)
    p95_index = min(len(latencies) - 1, max(0, int(round(0.95 * (len(latencies) - 1)))))
    return {
        "queries": len(metrics),
        "hit_at_5": round(sum(item["hit_at_5"] for item in metrics) / len(metrics), 6),
        "recall_at_5": round(sum(item["recall_at_5"] for item in metrics) / len(metrics), 6),
        "mrr": round(sum(item["reciprocal_rank"] for item in metrics) / len(metrics), 6),
        "avg_latency_ms": round(sum(latencies) / len(latencies), 2),
        "p95_latency_ms": round(latencies[p95_index], 2),
    }


def api_retrieve(api: Api, token: str, kb_id: int, question: str, mode: str,
                 top_k: int) -> tuple[list[dict], float]:
    started = time.perf_counter()
    _, body, text = api.request(
        "POST", f"/api/v1/knowledge-bases/{kb_id}/retrieval", token=token,
        payload={"query": question, "topK": top_k, "mode": mode}, timeout=120.0)
    latency_ms = round((time.perf_counter() - started) * 1000.0, 2)
    data = ensure_success(body, f"API retrieval mode={mode}")
    return data.get("hits") or [], data.get("latencyMs") or latency_ms


def es_bm25(es: Es, index: str, kb_id: int, question: str, top_k: int) -> tuple[list[dict], float]:
    payload = {
        "size": top_k,
        "_source": ["documentName", "chunkId"],
        "query": {
            "bool": {
                "filter": [{"term": {"kbId": kb_id}}],
                "must": [{"match": {"content": question}}],
            }
        },
    }
    _, body, latency_ms = es.post(f"/{index}/_search", payload)
    hits = (((body or {}).get("hits") or {}).get("hits")) or []
    return [
        {
            "documentName": (hit.get("_source") or {}).get("documentName"),
            "chunkId": (hit.get("_source") or {}).get("chunkId"),
            "esId": hit.get("_id"),
            "score": hit.get("_score"),
        }
        for hit in hits
    ], round(latency_ms, 2)


def fetch_analyzers(es: Es, index: str) -> dict:
    try:
        _, mapping, _ = es.get(f"/{index}/_mapping")
    except RuntimeError as exc:
        return {"error": str(exc)}
    if not mapping:
        return {}
    index_data = mapping.get(index) or next(iter(mapping.values()), {})
    properties = ((index_data.get("mappings") or {}).get("properties")) or {}
    result: dict[str, dict] = {}
    for field in ("content", "documentName"):
        details = properties.get(field) or {}
        result[field] = {key: details.get(key) for key in ("analyzer", "search_analyzer") if key in details}
    return result


def cmd_run(args: argparse.Namespace) -> int:
    state_path = Path(args.state)
    state = json.loads(state_path.read_text(encoding="utf-8"))
    corpus_path = Path(args.corpus)
    if sha256_corpus(corpus_path) != state["corpus_sha256"]:
        raise RuntimeError("Corpus changed since ingest; fixed evaluation requires the same corpus files.")
    query_doc, queries, query_hash = load_queries(Path(args.queries))
    if query_hash != state["queries_sha256"]:
        raise RuntimeError("Queries changed since ingest; fixed evaluation requires the same query set.")
    top_k = args.top_k or int(query_doc.get("topK") or 5)
    env = load_dotenv(REPO_ROOT / ".env")
    es_url = args.es_url or env.get("ES_URL") or "http://127.0.0.1:9200"
    index = args.index or env.get("ES_INDEX") or "kb_chunks"

    api = Api(args.base_url or state["base_url"])
    token = register_and_login(api, state["username"], state["password"])
    es = Es(es_url)
    kb_id = state["kb_id"]

    systems = ("api_hybrid", "api_vector", "es_bm25")
    metric_lists: dict[str, list[dict]] = {name: [] for name in systems}
    latencies: dict[str, list[float]] = {name: [] for name in systems}
    query_results: list[dict] = []

    print(f"Running {len(queries)} fixed queries against KB {kb_id}, topK={top_k}, mode analyzers={fetch_analyzers(es, index)}")
    for query in queries:
        question = query["question"]
        relevant = set(query["relevant_documents"])
        hybrid_hits, hybrid_latency = api_retrieve(api, token, kb_id, question, "HYBRID", top_k)
        vector_hits, vector_latency = api_retrieve(api, token, kb_id, question, "VECTOR", top_k)
        bm25_hits, bm25_latency = es_bm25(es, index, kb_id, question, top_k)

        named_hits = {
            "api_hybrid": hybrid_hits,
            "api_vector": vector_hits,
            "es_bm25": bm25_hits,
        }
        result_for_query: dict = {
            "id": query.get("id"),
            "question": question,
            "relevant_documents": sorted(relevant),
            "systems": {},
        }
        for system in systems:
            hits = named_hits[system]
            names = [str(hit.get("documentName") or "") for hit in hits]
            metrics = score_query(names, relevant, top_k)
            latency = {
                "api_hybrid": hybrid_latency,
                "api_vector": vector_latency,
                "es_bm25": bm25_latency,
            }[system]
            metric_lists[system].append(metrics)
            latencies[system].append(latency)
            result_for_query["systems"][system] = {
                **metrics,
                "latency_ms": latency,
                "hits": hits,
            }
        query_results.append(result_for_query)
        print(
            f"  {query.get('id')} hybrid_hit={metric_lists['api_hybrid'][-1]['hit_at_5']} "
            f"vector_hit={metric_lists['api_vector'][-1]['hit_at_5']} "
            f"bm25_hit={metric_lists['es_bm25'][-1]['hit_at_5']}"
        )

    summary = {system: aggregate(metric_lists[system], latencies[system]) for system in systems}
    result = {
        "label": args.label,
        "generated_at": utc_now(),
        "base_url": args.base_url or state["base_url"],
        "es_url": es_url,
        "es_index": index,
        "kb_id": kb_id,
        "top_k": top_k,
        "queries_sha256": query_hash,
        "corpus_sha256": state["corpus_sha256"],
        "embedding_provider": env.get("EMBEDDING_PROVIDER"),
        "embedding_model": env.get("EMBEDDING_MODEL"),
        "llm_model": env.get("LLM_MODEL"),
        "analyzers": fetch_analyzers(es, index),
        "summary": summary,
        "queries": query_results,
    }
    output_dir = Path(args.output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    output_path = output_dir / f"{args.label}.json"
    output_path.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"Wrote {output_path}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Analyzer A/B evaluation for the RAG retrieval pipeline")
    sub = parser.add_subparsers(dest="command", required=True)

    ingest = sub.add_parser("ingest", help="create evaluation KB and upload the fixed corpus")
    ingest.add_argument("--base-url", default="http://127.0.0.1:8080")
    ingest.add_argument("--state", default=str(DEFAULT_STATE))
    ingest.add_argument("--corpus", default=str(DEFAULT_CORPUS))
    ingest.add_argument("--queries", default=str(DEFAULT_QUERIES))
    ingest.add_argument("--timeout", type=float, default=180.0)

    reindex = sub.add_parser("reindex", help="reindex all fixed corpus documents")
    reindex.add_argument("--state", default=str(DEFAULT_STATE))
    reindex.add_argument("--base-url", default=None)
    reindex.add_argument("--timeout", type=float, default=180.0)

    run = sub.add_parser("run", help="run the fixed query set and save metrics")
    run.add_argument("--label", required=True)
    run.add_argument("--state", default=str(DEFAULT_STATE))
    run.add_argument("--queries", default=str(DEFAULT_QUERIES))
    run.add_argument("--corpus", default=str(DEFAULT_CORPUS))
    run.add_argument("--output-dir", default=str(DEFAULT_RESULTS))
    run.add_argument("--top-k", type=int, default=None)
    run.add_argument("--base-url", default=None)
    run.add_argument("--es-url", default=None)
    run.add_argument("--index", default=None)
    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    try:
        if args.command == "ingest":
            return cmd_ingest(args)
        if args.command == "reindex":
            return cmd_reindex(args)
        return cmd_run(args)
    except Exception as exc:  # noqa: BLE001 - CLI should print a concise failure and exit non-zero
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
