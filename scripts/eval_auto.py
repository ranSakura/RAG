#!/usr/bin/env python3
"""Generate a QA set from a knowledge base and compare RAG strategies.

The script is intentionally standard-library only. It:
  1. creates a private knowledge base and uploads a small source corpus;
  2. asks the configured LLM to generate answerable questions + reference answers
     from the real uploaded documents (no hand-written QA file);
  3. reindexes the documents under different chunk settings;
  4. compares VECTOR / HYBRID / HYBRID_RERANK on document Hit@5, answer accuracy
     (an LLM judge), latency, and token usage/cost;
  5. writes the dataset, raw results, and a Markdown report.

It complements eval_rag.py: eval_rag.py runs a fixed 60-question set, while this
script produces a fresh, parameterised auto-evaluated comparison.
"""

from __future__ import annotations

import argparse
import json
import re
import secrets
import statistics
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CORPUS = REPO_ROOT / "eval" / "rag" / "corpus"
DEFAULT_OUT = REPO_ROOT / "eval" / "rag" / "auto"
DEFAULT_DOCUMENTS = [
    "14-learning-day2-ingest.md",
    "15-learning-day3-retrieval.md",
    "16-learning-day4-chat.md",
    "07-day3-report.md",
    "08-day4-report.md",
    "09-resume-project.md",
]
DEFAULT_MULTI_PAIRS = [(0, 1), (1, 2)]
DEFAULT_CONFIGS = "default:600:80:1200,compact:400:60:800"
DEFAULT_MODES = "VECTOR,HYBRID,HYBRID_RERANK"
DEFAULT_INPUT_PRICE = 1.0  # CNY / million non-cached input tokens (DeepSeek flash)
DEFAULT_OUTPUT_PRICE = 4.0  # CNY / million output tokens (DeepSeek flash)
PROHIBITED_QUESTION_PHRASES = ("这段资料", "本文", "上述资料", "资料 A", "资料 B")
VERDICTS = ("correct", "partial", "wrong")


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


ENV = load_dotenv(REPO_ROOT / ".env")


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}", flush=True)


class EvalError(RuntimeError):
    pass


def parse_json_object(text: str) -> dict:
    cleaned = (text or "").strip()
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```(?:json)?\s*", "", cleaned)
        cleaned = re.sub(r"\s*```$", "", cleaned)
    start = cleaned.find("{")
    end = cleaned.rfind("}")
    if start < 0 or end < start:
        raise ValueError(f"No JSON object in response: {text[:300]!r}")
    return json.loads(cleaned[start : end + 1])


def usage_of(payload: dict | None) -> dict:
    usage = (payload or {}).get("usage") or {}
    return {
        "prompt_tokens": int(usage.get("prompt_tokens") or 0),
        "completion_tokens": int(usage.get("completion_tokens") or 0),
    }


def llm_json(messages: list[dict[str, str]], *, max_tokens: int = 700,
             temperature: float = 0.2, attempts: int = 3) -> tuple[dict, dict]:
    """Call the configured OpenAI-compatible endpoint and parse one JSON object."""
    base_url = ENV.get("LLM_BASE_URL", "").rstrip("/")
    api_key = ENV.get("LLM_API_KEY", "")
    model = ENV.get("LLM_MODEL", "deepseek-flash")
    if not base_url or not api_key or not model:
        raise EvalError("LLM_BASE_URL / LLM_API_KEY / LLM_MODEL are required in RAG/.env")
    last_error: Exception | None = None
    for attempt in range(1, attempts + 1):
        payload = {
            "model": model,
            "messages": messages,
            "temperature": temperature,
            "max_tokens": max_tokens,
            "stream": False,
            "thinking": {"type": "disabled"},
            "response_format": {"type": "json_object"},
        }
        request = urllib.request.Request(
            base_url + "/chat/completions",
            data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            method="POST",
            headers={
                "Authorization": f"Bearer {api_key}",
                "Content-Type": "application/json",
                "Accept": "application/json",
            },
        )
        try:
            with urllib.request.urlopen(request, timeout=120) as response:
                body = json.loads(response.read().decode("utf-8"))
            content = body["choices"][0]["message"]["content"]
            return parse_json_object(content), usage_of(body)
        except Exception as exc:  # noqa: BLE001
            last_error = exc
            log(f"LLM JSON attempt {attempt}/{attempts} failed: {exc}")
            time.sleep(1.5 * attempt)
    raise EvalError(f"LLM JSON call failed: {last_error}")


def call_judge(question: str, reference: str, candidate: str) -> tuple[str, dict]:
    messages = [
        {
            "role": "system",
            "content": "你是严格但务实的技术回答评分员。只输出 JSON，不要 Markdown，不要解释。",
        },
        {
            "role": "user",
            "content": (
                "请判断候选回答是否准确回答了问题，并与参考答案的关键事实一致。\n"
                "允许候选回答使用不同措辞和引用编号 [1]；只要关键事实正确、没有明显错答即可。\n"
                "判定只能是：correct（关键事实正确且完整）、partial（部分正确/有遗漏）、"
                "wrong（错误或答非所问）。\n"
                "只输出 JSON：{\"verdict\": \"correct|partial|wrong\"}\n\n"
                f"问题：{question}\n\n参考答案：{reference}\n\n候选回答：{candidate}\n"
            ),
        },
    ]
    last_error: Exception | None = None
    for attempt in range(1, 4):
        try:
            data, usage = llm_json(messages, max_tokens=160, temperature=0.0, attempts=1)
            verdict = str(data.get("verdict", "")).strip().lower()
            if verdict not in VERDICTS:
                raise ValueError(f"Invalid verdict: {verdict!r}")
            return verdict, usage
        except Exception as exc:  # noqa: BLE001
            last_error = exc
            log(f"Judge attempt {attempt}/3 failed: {exc}")
            time.sleep(1.0 * attempt)
    raise EvalError(f"Judge failed: {last_error}")


class Api:
    def __init__(self, base_url: str) -> None:
        self.base_url = base_url.rstrip("/")

    def send(self, method: str, path: str, *, token: str | None = None,
             payload: dict | None = None, raw_body: bytes | None = None,
             content_type: str | None = None, timeout: float = 300.0) -> tuple[int, str]:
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
        request = urllib.request.Request(self.base_url + path, data=data, headers=headers,
                                         method=method)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, response.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            return exc.code, exc.read().decode("utf-8", errors="replace")

    def request(self, method: str, path: str, *, token: str | None = None,
                payload: dict | None = None, timeout: float = 300.0) -> tuple[int, dict | None, str]:
        status, text = self.send(method, path, token=token, payload=payload, timeout=timeout)
        try:
            body = json.loads(text)
        except json.JSONDecodeError:
            body = None
        return status, body, text

    def raw_text(self, token: str, path: str, timeout: float = 120.0) -> str:
        status, text = self.send("GET", path, token=token, timeout=timeout)
        if status != 200:
            raise EvalError(f"GET {path} failed HTTP {status}: {text[:300]}")
        return text

    def upload(self, kb_id: int, token: str, filename: str, content: bytes) -> dict:
        boundary = "----RagAuto" + secrets.token_hex(12)
        suffix = Path(filename).suffix.lower()
        content_type = {
            ".md": "text/markdown", ".txt": "text/plain", ".pdf": "application/pdf",
            ".docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        }.get(suffix, "application/octet-stream")
        head = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: {content_type}\r\n\r\n"
        ).encode("utf-8")
        tail = f"\r\n--{boundary}--\r\n".encode("utf-8")
        status, text = self.send(
            "POST", f"/api/v1/knowledge-bases/{kb_id}/documents", token=token,
            raw_body=head + content + tail,
            content_type=f"multipart/form-data; boundary={boundary}", timeout=120.0,
        )
        try:
            body = json.loads(text)
        except json.JSONDecodeError as exc:
            raise EvalError(f"Upload {filename} returned HTTP {status}: {text[:300]}") from exc
        if body.get("code") != 0:
            raise EvalError(f"Upload {filename} failed: {body}")
        return body.get("data") or {}


def result_data(body: dict | None) -> dict:
    if not isinstance(body, dict) or body.get("code") != 0:
        raise EvalError(f"API call failed: {body}")
    return body.get("data") or {}


def register_and_login(api: Api, username: str, password: str) -> str:
    api.request("POST", "/api/v1/auth/register", payload={"username": username, "password": password})
    status, body, text = api.request(
        "POST", "/api/v1/auth/login", payload={"username": username, "password": password})
    token = result_data(body).get("token")
    if not token:
        raise EvalError(f"Login failed: {status} {body or text}")
    return token


def create_kb(api: Api, token: str, name: str) -> int:
    _, body, _ = api.request(
        "POST", "/api/v1/knowledge-bases", token=token,
        payload={"name": name, "description": "Automatically generated evaluation corpus",
                 "visibility": "PRIVATE"},
    )
    value = result_data(body).get("id")
    if not isinstance(value, int):
        raise EvalError(f"Knowledge base id missing: {body}")
    return value


def wait_document_ready(api: Api, token: str, document_id: int, timeout: float = 600.0) -> dict:
    deadline = time.monotonic() + timeout
    last: dict = {}
    while time.monotonic() < deadline:
        _, body, _ = api.request("GET", f"/api/v1/documents/{document_id}", token=token, timeout=30.0)
        if isinstance(body, dict) and body.get("code") == 0:
            last = body.get("data") or {}
            status = last.get("status")
            if status == "READY":
                return last
            if status == "FAILED":
                raise EvalError(f"Document {document_id} failed: {last.get('errorMessage')}")
        time.sleep(0.5)
    raise EvalError(f"Timed out waiting for document {document_id}: {last}")


def create_chat_session(api: Api, token: str, kb_id: int, title: str) -> int:
    _, body, _ = api.request(
        "POST", f"/api/v1/knowledge-bases/{kb_id}/chat-sessions", token=token,
        payload={"title": title[:100]},
    )
    value = result_data(body).get("id")
    if not isinstance(value, int):
        raise EvalError(f"Chat session id missing: {body}")
    return value


def retrieve(api: Api, token: str, kb_id: int, question: str, mode: str, top_k: int) -> dict:
    payload: dict[str, Any] = {"query": question, "topK": top_k}
    if mode == "HYBRID_RERANK":
        payload.update({"mode": "HYBRID", "rerank": True})
    else:
        payload.update({"mode": mode, "rerank": False})
    started = time.perf_counter()
    _, body, _ = api.request(
        "POST", f"/api/v1/knowledge-bases/{kb_id}/retrieval", token=token,
        payload=payload, timeout=300.0,
    )
    data = result_data(body)
    data["client_latency_ms"] = round((time.perf_counter() - started) * 1000.0, 2)
    return data


def ask(api: Api, token: str, kb_id: int, question: str, mode: str, top_k: int) -> dict:
    session_id = create_chat_session(api, token, kb_id, f"auto-eval {mode} {question[:30]}")
    payload: dict[str, Any] = {"question": question, "topK": top_k, "mode": mode}
    if mode == "HYBRID_RERANK":
        payload["rerank"] = True
    else:
        payload["rerank"] = False
    started = time.perf_counter()
    _, body, _ = api.request(
        "POST", f"/api/v1/chat-sessions/{session_id}/messages?stream=false",
        token=token, payload=payload, timeout=300.0,
    )
    data = result_data(body)
    data["client_latency_ms"] = round((time.perf_counter() - started) * 1000.0, 2)
    data["session_id"] = session_id
    return data


def doc_excerpt(text: str, limit: int) -> str:
    text = (text or "").strip()
    if len(text) <= limit:
        return text
    # Use a head slice; the generated questions still refer only to this excerpt.
    return text[:limit]


def generate_single_question(doc: dict, text: str, position: int) -> tuple[dict, dict]:
    excerpt = doc_excerpt(text, 6000)
    messages = [
        {"role": "system",
         "content": "你是严谨的 RAG 评测数据标注员。只输出一个 JSON 对象，不要 Markdown，不要解释。"},
        {"role": "user",
         "content": (
             "请根据下面这段项目资料，设计 1 道中文事实问答题。\n"
             "要求：\n"
             "1. 问题必须能只依据这段资料回答，不依赖外部知识，也不要考资料里没有的内容。\n"
             "2. 问题要具体、自然，像真实用户会问的检索问题；不要使用“这段资料/本文/上述”等指代。\n"
             "3. 参考答案简短准确（1–3 句），关键事实必须来自资料。\n"
             "4. 只输出 JSON：{\"question\": \"...\", \"reference_answer\": \"...\"}\n\n"
             f"资料标题：{doc['fileName']}\n资料内容：\n{excerpt}\n"
         )},
    ]
    data, usage = llm_json(messages, max_tokens=600, temperature=0.25)
    question = str(data.get("question") or "").strip()
    answer = str(data.get("reference_answer") or "").strip()
    if len(question) < 8 or len(answer) < 3:
        raise EvalError(f"Too-short QA for {doc['fileName']}: {data}")
    if any(phrase in question for phrase in PROHIBITED_QUESTION_PHRASES):
        raise EvalError(f"Question uses prohibited self-reference: {question}")
    return {
        "id": f"s{position:02d}",
        "category": "single_doc",
        "question": question,
        "reference_answer": answer,
        "source_document_ids": [doc["documentId"]],
        "source_document_names": [doc["fileName"]],
    }, usage


def generate_multi_question(docs: list[dict], texts: dict[int, str], pair: tuple[int, int],
                            position: int) -> tuple[dict, dict]:
    a, b = docs[pair[0]], docs[pair[1]]
    messages = [
        {"role": "system",
         "content": "你是严谨的 RAG 评测数据标注员。只输出一个 JSON 对象，不要 Markdown，不要解释。"},
        {"role": "user",
         "content": (
             "请根据下面两段来自不同文档的项目资料 A、B，设计 1 道中文问答题。\n"
             "要求：\n"
             "1. 完整回答问题必须同时用到 A 和 B 中的具体信息，不能只靠其中一段回答。\n"
             "2. 问题要自然、具体；不要使用“这段话/上述资料/资料 A/资料 B”等指代。\n"
             "3. 参考答案简短准确（1–3 句），必须结合两段资料的关键事实。\n"
             "4. 只输出 JSON：{\"question\": \"...\", \"reference_answer\": \"...\"}\n\n"
             f"资料 A（{a['fileName']}）：\n{doc_excerpt(texts[a['documentId']], 3000)}\n\n"
             f"资料 B（{b['fileName']}）：\n{doc_excerpt(texts[b['documentId']], 3000)}\n"
         )},
    ]
    data, usage = llm_json(messages, max_tokens=600, temperature=0.25)
    question = str(data.get("question") or "").strip()
    answer = str(data.get("reference_answer") or "").strip()
    if len(question) < 8 or len(answer) < 3:
        raise EvalError(f"Too-short multi-doc QA for {a['fileName']} + {b['fileName']}: {data}")
    return {
        "id": f"m{position:02d}",
        "category": "multi_doc",
        "question": question,
        "reference_answer": answer,
        "source_document_ids": [a["documentId"], b["documentId"]],
        "source_document_names": [a["fileName"], b["fileName"]],
    }, usage


def parse_configs(spec: str) -> list[dict]:
    configs: list[dict] = []
    for raw in spec.split(","):
        parts = raw.strip().split(":")
        if len(parts) != 4:
            raise EvalError(f"Invalid config {raw!r}; expected name:chunkSize:overlap:parentSize")
        name, size, overlap, parent = parts
        configs.append({"name": name, "chunkSize": int(size), "chunkOverlap": int(overlap),
                        "parentSize": int(parent)})
    if not configs:
        raise EvalError("At least one chunk config is required")
    return configs


def parse_modes(spec: str) -> list[str]:
    modes = [item.strip().upper() for item in spec.split(",") if item.strip()]
    for mode in modes:
        if mode not in {"VECTOR", "HYBRID", "HYBRID_RERANK"}:
            raise EvalError(f"Unsupported mode: {mode}")
    return modes


def upload_documents(api: Api, token: str, kb_id: int, corpus: Path,
                     names: list[str]) -> list[dict]:
    docs: list[dict] = []
    for name in names:
        path = corpus / name
        if not path.is_file():
            raise EvalError(f"Corpus file not found: {path}")
        uploaded = api.upload(kb_id, token, name, path.read_bytes())
        doc_id = uploaded.get("documentId")
        if not isinstance(doc_id, int):
            raise EvalError(f"Upload {name} did not return documentId: {uploaded}")
        detail = wait_document_ready(api, token, doc_id)
        docs.append({
            "documentId": doc_id,
            "fileName": name,
            "chunkCount": detail.get("chunkCount"),
            "summary": detail.get("summary"),
        })
        log(f"READY {name} documentId={doc_id} chunks={detail.get('chunkCount')}")
    return docs


def build_dataset(api: Api, token: str, docs: list[dict],
                  multi_pairs: list[tuple[int, int]]) -> tuple[list[dict], dict]:
    texts: dict[int, str] = {}
    for doc in docs:
        texts[doc["documentId"]] = api.raw_text(
            token, f"/api/v1/documents/{doc['documentId']}/file")
    questions: list[dict] = []
    usage = {"prompt_tokens": 0, "completion_tokens": 0}
    for index, doc in enumerate(docs):
        for attempt in range(1, 4):
            try:
                item, used = generate_single_question(doc, texts[doc["documentId"]], index + 1)
                break
            except Exception as exc:  # noqa: BLE001
                log(f"single question {doc['fileName']} attempt {attempt} failed: {exc}")
                if attempt == 3:
                    raise
                time.sleep(1.2 * attempt)
        questions.append(item)
        usage["prompt_tokens"] += used["prompt_tokens"]
        usage["completion_tokens"] += used["completion_tokens"]
        log(f"dataset {item['id']} {item['question'][:70]}")
    for index, pair in enumerate(multi_pairs, start=1):
        if pair[0] >= len(docs) or pair[1] >= len(docs):
            log(f"skip multi-doc pair {pair}: only {len(docs)} documents uploaded")
            continue
        for attempt in range(1, 4):
            try:
                item, used = generate_multi_question(docs, texts, pair, index)
                break
            except Exception as exc:  # noqa: BLE001
                log(f"multi question pair {pair} attempt {attempt} failed: {exc}")
                if attempt == 3:
                    raise
                time.sleep(1.2 * attempt)
        questions.append(item)
        usage["prompt_tokens"] += used["prompt_tokens"]
        usage["completion_tokens"] += used["completion_tokens"]
        log(f"dataset {item['id']} {item['question'][:70]}")
    return questions, usage


def maybe_reindex(api: Api, token: str, docs: list[dict], config: dict,
                  initial_chunk_counts: dict[int, int]) -> dict[int, int]:
    is_default = (config["chunkSize"], config["chunkOverlap"], config["parentSize"]) == (600, 80, 1200)
    if is_default:
        log(f"config {config['name']}: default upload settings, keep initial indexing")
        return dict(initial_chunk_counts)
    log(f"config {config['name']}: reindexing {len(docs)} documents "
        f"chunkSize={config['chunkSize']} overlap={config['chunkOverlap']} "
        f"parentSize={config['parentSize']}")
    for doc in docs:
        doc_id = doc["documentId"]
        _, body, _ = api.request(
            "POST",
            f"/api/v1/documents/{doc_id}/reindex?chunkSize={config['chunkSize']}"
            f"&chunkOverlap={config['chunkOverlap']}&parentSize={config['parentSize']}",
            token=token, timeout=120.0)
        if not isinstance(body, dict) or body.get("code") != 0:
            raise EvalError(f"Reindex {doc_id} failed: {body}")
    counts: dict[int, int] = {}
    for doc in docs:
        detail = wait_document_ready(api, token, doc["documentId"])
        counts[doc["documentId"]] = int(detail.get("chunkCount") or 0)
        log(f"  reindexed {doc['fileName']} chunks={counts[doc['documentId']]}")
    return counts


def score_retrieval(hits: list[dict], source_ids: list[int], top_k: int) -> tuple[float, list[int]]:
    returned = {
        int(hit.get("documentId")) for hit in hits[:top_k]
        if hit.get("documentId") is not None
    }
    required = {int(doc_id) for doc_id in source_ids}
    return (1.0 if required.issubset(returned) else 0.0), sorted(returned)


def cost_cny(usage: dict, input_price: float, output_price: float) -> float:
    return round(
        usage.get("prompt_tokens", 0) * input_price / 1_000_000.0
        + usage.get("completion_tokens", 0) * output_price / 1_000_000.0, 6)


def evaluate_question(api: Api, token: str, kb_id: int, item: dict, mode: str,
                      top_k: int, judge: bool) -> dict:
    record: dict[str, Any] = {
        "id": item["id"], "category": item["category"], "question": item["question"],
        "reference_answer": item["reference_answer"],
        "source_document_ids": item["source_document_ids"],
        "source_document_names": item["source_document_names"],
        "mode": mode,
    }
    try:
        retrieval_data = retrieve(api, token, kb_id, item["question"], mode, top_k)
        hits = retrieval_data.get("hits") or []
        hit, returned_docs = score_retrieval(hits, item["source_document_ids"], top_k)
        record.update({
            "retrieval_hit_at_k": hit,
            "returned_document_ids": returned_docs,
            "grounded": retrieval_data.get("grounded"),
            "retrieval_latency_ms": retrieval_data.get("latencyMs"),
            "top_hits": [
                {"documentId": h.get("documentId"), "documentName": h.get("documentName"),
                 "chunkIndex": h.get("chunkIndex"), "pageNo": h.get("pageNo"),
                 "paragraphNo": h.get("paragraphNo"), "score": h.get("score")}
                for h in hits[:top_k]
            ],
        })
    except Exception as exc:  # noqa: BLE001
        record.update({"retrieval_error": str(exc)})
    try:
        answer_data = ask(api, token, kb_id, item["question"], mode, top_k)
        record.update({
            "answer": answer_data.get("answer"),
            "citations": answer_data.get("citations") or [],
            "answer_latency_ms": answer_data.get("latencyMs"),
            "answer_usage": {
                "prompt_tokens": int((answer_data.get("usage") or {}).get("promptTokens") or 0),
                "completion_tokens": int((answer_data.get("usage") or {}).get("completionTokens") or 0),
            },
            "grounded": answer_data.get("grounded", record.get("grounded")),
        })
    except Exception as exc:  # noqa: BLE001
        record.update({"answer_error": str(exc)})
        return record
    if not judge:
        return record
    if not (record.get("answer") or "").strip():
        record.update({"verdict": "wrong", "judge_error": "empty answer"})
        record["judge_usage"] = {"prompt_tokens": 0, "completion_tokens": 0}
        return record
    try:
        verdict, used = call_judge(item["question"], item["reference_answer"], record["answer"])
        record["verdict"] = verdict
        record["judge_usage"] = used
    except Exception as exc:  # noqa: BLE001
        record["verdict"] = "error"
        record["judge_error"] = str(exc)
        record["judge_usage"] = {"prompt_tokens": 0, "completion_tokens": 0}
    return record


def run_evaluation(api: Api, token: str, kb_id: int, dataset: list[dict], docs: list[dict],
                   configs: list[dict], modes: list[str], top_k: int,
                   input_price: float, output_price: float, judge: bool,
                   workers: int) -> tuple[list[dict], dict[int, dict[int, int]]]:
    initial_counts = {doc["documentId"]: int(doc.get("chunkCount") or 0) for doc in docs}
    records: list[dict] = []
    chunk_counts_by_config: dict[int, dict[int, int]] = {}
    for config in configs:
        counts = maybe_reindex(api, token, docs, config, initial_counts)
        chunk_counts_by_config[config["name"]] = counts
        for mode in modes:
            log(f"evaluating config={config['name']} mode={mode} questions={len(dataset)}")
            tasks = [
                (item, mode) for item in dataset
            ]
            config_records: list[dict] = []
            # Each chat session is independent; a small worker pool cuts wall time.
            with ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
                futures = [
                    pool.submit(evaluate_question, api, token, kb_id, item, mode, top_k, judge)
                    for item, mode in tasks
                ]
                for future in futures:
                    config_records.append(future.result())
            for rec in config_records:
                rec["config"] = config["name"]
                rec["chunkSize"] = config["chunkSize"]
                rec["chunkOverlap"] = config["chunkOverlap"]
                rec["parentSize"] = config["parentSize"]
            records.extend(config_records)
            log(f"  done {len(config_records)} records")
    return records, chunk_counts_by_config


def summarize(records: list[dict], dataset: list[dict], configs: list[dict],
              modes: list[str], chunk_counts: dict[int, dict[int, int]],
              input_price: float, output_price: float, judge_enabled: bool) -> list[dict]:
    summary: list[dict] = []
    for config in configs:
        for mode in modes:
            subset = [r for r in records if r.get("config") == config["name"] and r.get("mode") == mode]
            answer_usage = {"prompt_tokens": 0, "completion_tokens": 0}
            judge_usage = {"prompt_tokens": 0, "completion_tokens": 0}
            verdicts = {"correct": 0, "partial": 0, "wrong": 0, "error": 0}
            hits = 0
            latencies: list[float] = []
            errors = 0
            for record in subset:
                used = record.get("answer_usage") or {}
                answer_usage["prompt_tokens"] += int(used.get("prompt_tokens") or 0)
                answer_usage["completion_tokens"] += int(used.get("completion_tokens") or 0)
                used = record.get("judge_usage") or {}
                judge_usage["prompt_tokens"] += int(used.get("prompt_tokens") or 0)
                judge_usage["completion_tokens"] += int(used.get("completion_tokens") or 0)
                verdict = record.get("verdict")
                if verdict in verdicts:
                    verdicts[verdict] += 1
                elif judge_enabled:
                    verdicts["error"] += 1
                if record.get("retrieval_hit_at_k") == 1.0:
                    hits += 1
                if record.get("answer_latency_ms") is not None:
                    latencies.append(float(record["answer_latency_ms"]))
                if record.get("answer_error") or record.get("retrieval_error"):
                    errors += 1
            total = len(subset)
            # The judge is configured to avoid treating partial answers as fully wrong.
            correct = verdicts["correct"]
            summary.append({
                "config": config["name"],
                "chunkSize": config["chunkSize"],
                "chunkOverlap": config["chunkOverlap"],
                "parentSize": config["parentSize"],
                "mode": mode,
                "questions": total,
                "retrieval_hit_at_k": round(hits / total, 6) if total else 0.0,
                "answer_accuracy": (round(correct / total, 6) if total else 0.0) if judge_enabled else None,
                "partial_rate": round(verdicts["partial"] / total, 6) if total else 0.0,
                "verdicts": verdicts,
                "errors": errors,
                "avg_answer_latency_ms": round(statistics.mean(latencies), 2) if latencies else None,
                "answer_usage": answer_usage,
                "judge_usage": judge_usage,
                "total_tokens": sum(answer_usage.values()) + sum(judge_usage.values()),
                "estimated_cost_cny": cost_cny(answer_usage, input_price, output_price)
                + cost_cny(judge_usage, input_price, output_price),
                "chunk_counts": chunk_counts.get(config["name"], {}),
            })
    return summary


def render_report(dataset: list[dict], docs: list[dict], configs: list[dict],
                  modes: list[str], summary: list[dict], generation_usage: dict,
                  args: argparse.Namespace, started: str) -> str:
    lines: list[str] = []
    lines.append("# RAG 自动评测报告")
    lines.append("")
    lines.append(f"- 生成时间：{started}")
    lines.append(f"- 被测服务：{args.base_url}")
    lines.append(f"- 知识库：{args.kb_name}")
    lines.append(f"- 自动生成问题数：{len(dataset)}（{sum(1 for q in dataset if q['category']=='single_doc')} 单文档 + "
                 f"{sum(1 for q in dataset if q['category']=='multi_doc')} 多文档）")
    lines.append(f"- 文档数：{len(docs)}；切片配置："
                 + "、".join(f"`{c['name']}`={c['chunkSize']}/{c['chunkOverlap']}/{c['parentSize']}" for c in configs))
    lines.append(f"- 检索策略：{', '.join(modes)}；topK={args.top_k}")
    lines.append("- 评测方式：问题由 LLM 根据知识库中的文档自动生成；检索命中按来源文档是否全部出现在 topK 判定；"
                 "答案由独立 LLM judge 按参考答案判 `correct/partial/wrong`。")
    lines.append(f"- 成本：按输入 {args.input_price:g} 元/百万 token、输出 {args.output_price:g} 元/百万 token 估算，"
                 "未计缓存折扣、Embedding/Rerank 费用和索引重建费用；实际账单以平台为准。")
    lines.append("")
    lines.append("## 1. 文档与数据集")
    lines.append("")
    lines.append("| 文档 | documentId | 初始 chunks |")
    lines.append("|---|---:|---:|")
    for doc in docs:
        lines.append(f"| {doc['fileName']} | {doc['documentId']} | {doc.get('chunkCount')} |")
    lines.append("")
    lines.append(f"数据集生成 token：{generation_usage.get('prompt_tokens', 0)} input + "
                 f"{generation_usage.get('completion_tokens', 0)} output。")
    lines.append("")
    lines.append("| ID | 类型 | 问题 | 参考答案 | 来源文档 |")
    lines.append("|---|---|---|---|---|")
    for item in dataset:
        question = item["question"].replace("|", "\\|")
        answer = item["reference_answer"].replace("|", "\\|")
        docs_label = "、".join(item["source_document_names"])
        lines.append(f"| {item['id']} | {item['category']} | {question} | {answer} | {docs_label} |")
    lines.append("")
    lines.append("## 2. 切片配置对比")
    lines.append("")
    lines.append("| 配置 | chunkSize | overlap | parentSize | 各文档 chunks |")
    lines.append("|---|---:|---:|---:|---|")
    for config in configs:
        # chunk counts are stored on each summary row; pick the first row for the config.
        row = next((s for s in summary if s["config"] == config["name"]), None)
        counts_label = ",".join(f"{k}:{v}" for k, v in (row or {}).get("chunk_counts", {}).items())
        lines.append(f"| {config['name']} | {config['chunkSize']} | {config['chunkOverlap']} | "
                     f"{config['parentSize']} | {counts_label} |")
    lines.append("")
    lines.append("## 3. 检索策略与答案质量")
    lines.append("")
    lines.append("| 配置 | 模式 | Hit@5 | 答案准确率 | correct/partial/wrong | 平均回答延迟(ms) | 回答 tokens | judge tokens | 估算成本(元) |")
    lines.append("|---|---|---:|---:|---|---:|---|---:|---:|")
    for row in summary:
        verdicts = row["verdicts"]
        v = f"{verdicts['correct']}/{verdicts['partial']}/{verdicts['wrong']}"
        if verdicts.get("error"):
            v += f" (error={verdicts['error']})"
        usage = row["answer_usage"]
        judge = row["judge_usage"]
        accuracy = "-" if row["answer_accuracy"] is None else f"{row['answer_accuracy']:.3f}"
        lines.append(
            f"| {row['config']} | {row['mode']} | {row['retrieval_hit_at_k']:.3f} | "
            f"{accuracy} | {v} | "
            f"{row['avg_answer_latency_ms'] if row['avg_answer_latency_ms'] is not None else '-'} | "
            f"{usage['prompt_tokens']}+{usage['completion_tokens']} | "
            f"{judge['prompt_tokens']}+{judge['completion_tokens']} | "
            f"{row['estimated_cost_cny']:.4f} |")
    lines.append("")
    lines.append("## 4. 解读与限制")
    lines.append("")
    lines.append("- 这是自动生成的小样本回归评测，用于快速比较参数/策略，不能替代固定 60 题人工标注评测；"
                 "生成问题、judge 和被测 LLM 都可能引入偏差。")
    lines.append("- `default` 配置复用上传时的初始索引（600/80/1200）；其余配置通过 reindex 参数重建。"
                 "重建索引本身也会调用 LLM 重新生成摘要，因此不在上表的回答 token 成本中。")
    lines.append("- `HYBRID_RERANK` 需要服务启动时 `RERANK_ENABLED=true` 并配置 Rerank 服务。")
    lines.append("- 最可靠的对比应固定数据集、重复运行并关注置信区间；当前结果适合做工程回归与面试说明。")
    lines.append("")
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--corpus", default=str(DEFAULT_CORPUS))
    parser.add_argument("--documents", default=",".join(DEFAULT_DOCUMENTS))
    parser.add_argument("--configs", default=DEFAULT_CONFIGS)
    parser.add_argument("--modes", default=DEFAULT_MODES)
    parser.add_argument("--top-k", type=int, default=5)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--no-judge", action="store_true")
    parser.add_argument("--kb-name", default="auto-eval")
    parser.add_argument("--out-dir", default=str(DEFAULT_OUT))
    parser.add_argument("--input-price", type=float, default=DEFAULT_INPUT_PRICE)
    parser.add_argument("--output-price", type=float, default=DEFAULT_OUTPUT_PRICE)
    args = parser.parse_args()
    if not (1 <= args.top_k <= 20):
        raise EvalError("--top-k must be between 1 and 20")
    if args.workers < 1:
        raise EvalError("--workers must be positive")
    corpus = Path(args.corpus)
    doc_names = [name.strip() for name in args.documents.split(",") if name.strip()]
    configs = parse_configs(args.configs)
    modes = parse_modes(args.modes)
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = datetime.now().strftime("%m%d%H%M%S") + secrets.token_hex(2)
    api = Api(args.base_url)
    username = "auto_eval_" + stamp
    password = "AutoEvalPass123!"
    token = register_and_login(api, username, password)
    kb_id = create_kb(api, token, f"{args.kb_name}-{stamp}")
    args.kb_name = f"{args.kb_name}-{stamp}"
    log(f"created KB {kb_id} user={username}")
    docs = upload_documents(api, token, kb_id, corpus, doc_names)
    log(f"uploaded {len(docs)} documents; fetching texts and generating QA")
    dataset, generation_usage = build_dataset(api, token, docs, DEFAULT_MULTI_PAIRS)
    dataset_payload = {
        "generated_at": now_iso(),
        "kb_id": kb_id,
        "username": username,
        "base_url": args.base_url,
        "documents": docs,
        "questions": dataset,
        "generation_usage": generation_usage,
        "generator_model": ENV.get("LLM_MODEL"),
    }
    dataset_path = out_dir / "dataset.json"
    dataset_path.write_text(json.dumps(dataset_payload, ensure_ascii=False, indent=2) + "\n",
                            encoding="utf-8", newline="\n")
    log(f"wrote dataset {dataset_path}")
    started = now_iso()
    records, chunk_counts = run_evaluation(
        api, token, kb_id, dataset, docs, configs, modes, args.top_k,
        args.input_price, args.output_price, not args.no_judge, args.workers)
    summary = summarize(records, dataset, configs, modes, chunk_counts,
                        args.input_price, args.output_price, not args.no_judge)
    # Fill per-config chunk counts on each summary row (for rendering and raw JSON).
    for row in summary:
        row["chunk_counts"] = chunk_counts.get(row["config"], {})
    result_payload = {
        "started_at": started,
        "finished_at": now_iso(),
        "kb_id": kb_id,
        "username": username,
        "base_url": args.base_url,
        "documents": docs,
        "configs": configs,
        "modes": modes,
        "top_k": args.top_k,
        "judge": not args.no_judge,
        "generation_usage": generation_usage,
        "summary": summary,
        "records": records,
        "price": {"input_cny_per_million": args.input_price,
                  "output_cny_per_million": args.output_price},
    }
    results_path = out_dir / "results.json"
    results_path.write_text(json.dumps(result_payload, ensure_ascii=False, indent=2) + "\n",
                            encoding="utf-8", newline="\n")
    report_path = out_dir / "auto-eval-report.md"
    report_path.write_text(
        render_report(dataset, docs, configs, modes, summary, generation_usage, args,
                      started) + "\n",
        encoding="utf-8", newline="\n")
    log(f"wrote {results_path}")
    log(f"wrote {report_path}")
    for row in summary:
        log(f"summary {row['config']} {row['mode']} hit@5={row['retrieval_hit_at_k']:.3f} "
            f"accuracy={row['answer_accuracy']:.3f} "
            f"cost={row['estimated_cost_cny']:.4f} CNY")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except EvalError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
