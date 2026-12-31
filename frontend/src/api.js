const API_BASE = (import.meta.env.VITE_API_BASE || '/api/v1').replace(/\/$/, '');
const AUTH_KEY = 'rag-viewer-auth';

export class ApiError extends Error {
  constructor(message, code = null, status = 0, traceId = null) {
    super(message);
    this.name = 'ApiError';
    this.code = code;
    this.status = status;
    this.traceId = traceId;
  }
}

export function getStoredAuth() {
  try {
    const raw = localStorage.getItem(AUTH_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw);
    if (parsed && parsed.token && parsed.user) return parsed;
  } catch {
    // ignore malformed local state
  }
  return null;
}

export function setStoredAuth(auth) {
  localStorage.setItem(AUTH_KEY, JSON.stringify(auth));
}

export function clearStoredAuth() {
  localStorage.removeItem(AUTH_KEY);
}

function setToken(token) {
  const auth = getStoredAuth();
  if (auth) {
    setStoredAuth({ ...auth, token });
  }
}

function requestUrl(path, query) {
  const base = API_BASE.startsWith('http')
    ? new URL(API_BASE + path)
    : new URL(`${API_BASE}${path}`, window.location.origin);
  if (query) {
    for (const [key, value] of Object.entries(query)) {
      if (value !== undefined && value !== null && value !== '') {
        base.searchParams.set(key, String(value));
      }
    }
  }
  return base;
}

async function request(path, options = {}) {
  const {
    method = 'GET',
    body,
    query,
    raw = false,
    auth = true,
  } = options;

  const headers = { Accept: raw ? '*/*' : 'application/json' };
  const authState = getStoredAuth();
  if (auth && authState?.token) {
    headers.Authorization = `Bearer ${authState.token}`;
  }

  let payload;
  if (body instanceof FormData) {
    payload = body;
  } else if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    payload = JSON.stringify(body);
  }

  let response;
  try {
    response = await fetch(requestUrl(path, query), {
      method,
      headers,
      body: payload,
    });
  } catch {
    throw new ApiError('无法连接后端服务，请确认 RAG 后端已启动并在 8080 端口监听');
  }

  if (response.status === 401) {
    clearStoredAuth();
    setToken('');
    window.dispatchEvent(new CustomEvent('rag-auth-expired'));
  }

  if (!response.ok) {
    let errorBody = null;
    try {
      errorBody = await response.json();
    } catch {
      // response body may be empty or non-JSON
    }
    const message = errorBody?.message
      || (response.status === 401 ? '登录已失效，请重新登录' : `请求失败（HTTP ${response.status}）`);
    throw new ApiError(message, errorBody?.code ?? null, response.status, errorBody?.traceId ?? null);
  }

  if (raw) {
    return {
      blob: await response.blob(),
      contentType: response.headers.get('Content-Type') || '',
    };
  }

  const text = await response.text();
  if (!text) return null;

  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    throw new ApiError('服务端返回了无法解析的数据', null, response.status);
  }

  if (parsed && typeof parsed === 'object' && Object.prototype.hasOwnProperty.call(parsed, 'code')) {
    if (parsed.code !== 0) {
      if (parsed.code === 4010) {
        clearStoredAuth();
        window.dispatchEvent(new CustomEvent('rag-auth-expired'));
      }
      throw new ApiError(parsed.message || '请求失败', parsed.code, response.status, parsed.traceId ?? null);
    }
    return parsed.data;
  }

  return parsed;
}

export const api = {
  register: (payload) => request('/auth/register', { method: 'POST', body: payload, auth: false }),
  login: (payload) => request('/auth/login', { method: 'POST', body: payload, auth: false }),
  me: () => request('/auth/me'),

  listKnowledgeBases: (page = 1, size = 100) => request('/knowledge-bases', { query: { page, size } }),
  createKnowledgeBase: (payload) => request('/knowledge-bases', { method: 'POST', body: payload }),
  deleteKnowledgeBase: (kbId) => request(`/knowledge-bases/${kbId}`, { method: 'DELETE' }),

  listDocuments: (kbId, page = 1, size = 20) =>
    request(`/knowledge-bases/${kbId}/documents`, { query: { page, size } }),
  uploadDocument: (kbId, file) => {
    const form = new FormData();
    form.append('file', file);
    return request(`/knowledge-bases/${kbId}/documents`, { method: 'POST', body: form });
  },
  getDocument: (documentId) => request(`/documents/${documentId}`),
  deleteDocument: (documentId) => request(`/documents/${documentId}`, { method: 'DELETE' }),
  listChunks: (documentId, page = 1, size = 20) =>
    request(`/documents/${documentId}/chunks`, { query: { page, size } }),
  getDocumentFile: (documentId) => request(`/documents/${documentId}/file`, { raw: true }),
  listVersions: (documentId) => request(`/documents/${documentId}/versions`),
  uploadVersion: (documentId, file) => {
    const form = new FormData();
    form.append('file', file);
    return request(`/documents/${documentId}/versions`, { method: 'POST', body: form });
  },
  rollbackVersion: (documentId, versionId) =>
    request(`/documents/${documentId}/versions/${versionId}/rollback`, { method: 'POST' }),
  reindexDocument: (documentId, params) => request(`/documents/${documentId}/reindex`, {
    method: 'POST',
    query: {
      chunkSize: params?.chunkSize,
      chunkOverlap: params?.chunkOverlap,
      parentSize: params?.parentSize,
    },
  }),

  retrieve: (kbId, payload) => request(`/knowledge-bases/${kbId}/retrieval`, { method: 'POST', body: payload }),

  createSession: (kbId, title = '查看页会话') =>
    request(`/knowledge-bases/${kbId}/chat-sessions`, { method: 'POST', body: { title } }),
  listSessions: (kbId, page = 1, size = 50) =>
    request(`/knowledge-bases/${kbId}/chat-sessions`, { query: { page, size } }),
  listMessages: (sessionId, page = 1, size = 50) =>
    request(`/chat-sessions/${sessionId}/messages`, { query: { page, size } }),
  ask: (sessionId, payload) =>
    request(`/chat-sessions/${sessionId}/messages`, { method: 'POST', body: payload, query: { stream: 'false' } }),
  streamAsk,
};

async function streamAsk(sessionId, payload, { signal, onEvent } = {}) {
  const authState = getStoredAuth();
  const headers = {
    Accept: 'text/event-stream',
    'Content-Type': 'application/json',
  };
  if (authState?.token) headers.Authorization = `Bearer ${authState.token}`;

  let response;
  try {
    response = await fetch(requestUrl(`/chat-sessions/${sessionId}/messages`, { stream: 'true' }), {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
      signal,
    });
  } catch (error) {
    if (error?.name === 'AbortError') throw error;
    throw new ApiError('无法连接后端服务，请确认 RAG 后端已启动并在 8080 端口监听');
  }

  if (response.status === 401) {
    clearStoredAuth();
    window.dispatchEvent(new CustomEvent('rag-auth-expired'));
  }
  if (!response.ok) {
    let errorBody = null;
    try {
      errorBody = await response.json();
    } catch {
      // response may not be JSON
    }
    throw new ApiError(
      errorBody?.message || `请求失败（HTTP ${response.status}）`,
      errorBody?.code ?? null,
      response.status,
      errorBody?.traceId ?? null,
    );
  }
  if (!response.body) {
    throw new ApiError('当前浏览器不支持流式响应');
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  const dispatchBlock = (block) => {
    let event = 'message';
    const dataLines = [];
    for (const line of block.split('\n')) {
      if (line.startsWith('event:')) event = line.slice(6).trim();
      if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart());
    }
    if (!dataLines.length) return;
    let data = dataLines.join('\n');
    try {
      data = JSON.parse(data);
    } catch {
      throw new ApiError('流式响应解析失败', null, response.status);
    }
    if (event === 'error') {
      throw new ApiError(data?.message || '生成回答失败', data?.code ?? null, response.status, data?.traceId ?? null);
    }
    onEvent?.({ event, data });
  };

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n');
      let boundary = buffer.indexOf('\n\n');
      while (boundary !== -1) {
        const block = buffer.slice(0, boundary);
        buffer = buffer.slice(boundary + 2);
        if (block.trim()) dispatchBlock(block);
        boundary = buffer.indexOf('\n\n');
      }
    }
    buffer += decoder.decode().replace(/\r\n/g, '\n');
    if (buffer.trim()) dispatchBlock(buffer);
  } catch (error) {
    try {
      await reader.cancel();
    } catch {
      // reader already closed
    }
    throw error;
  }
}
