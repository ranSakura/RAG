const STATUS_META = {
  PENDING: { label: '排队中', tone: 'waiting' },
  PARSING: { label: '解析中', tone: 'waiting' },
  CHUNKING: { label: '切片中', tone: 'waiting' },
  EMBEDDING: { label: '向量化中', tone: 'waiting' },
  INDEXING: { label: '建索引中', tone: 'waiting' },
  READY: { label: '已就绪', tone: 'ready' },
  FAILED: { label: '失败', tone: 'failed' },
  DELETING: { label: '删除中', tone: 'waiting' },
  DELETED: { label: '已删除', tone: 'muted' },
};

export function statusMeta(status) {
  return STATUS_META[status] || { label: status || '未知', tone: 'muted' };
}

export function terminalStatus(status) {
  return status === 'READY' || status === 'FAILED' || status === 'DELETED';
}

export const ACTIVE_STATUSES = new Set(['PENDING', 'PARSING', 'CHUNKING', 'EMBEDDING', 'INDEXING', 'DELETING']);

export function formatDateTime(value) {
  if (!value) return '—';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return String(value);
  const pad = (part) => String(part).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

export function formatBytes(bytes) {
  if (bytes === null || bytes === undefined) return '—';
  const size = Number(bytes);
  if (!Number.isFinite(size)) return '—';
  if (size < 1024) return `${size} B`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`;
  if (size < 1024 * 1024 * 1024) return `${(size / 1024 / 1024).toFixed(2)} MB`;
  return `${(size / 1024 / 1024 / 1024).toFixed(2)} GB`;
}

export function formatNumber(value) {
  if (value === null || value === undefined) return '—';
  const number = Number(value);
  if (!Number.isFinite(number)) return '—';
  return new Intl.NumberFormat('zh-CN').format(number);
}

export function formatScore(value) {
  if (value === null || value === undefined) return '—';
  const number = Number(value);
  if (!Number.isFinite(number)) return '—';
  return number >= 10 ? number.toFixed(1) : number.toFixed(4);
}

export function formatPercent(value) {
  if (value === null || value === undefined) return '—';
  const number = Number(value);
  if (!Number.isFinite(number)) return '—';
  return `${(number * 100).toFixed(1)}%`;
}

export function errorMessage(error) {
  if (!error) return '请求失败';
  const base = error.message || '请求失败';
  return error.traceId ? `${base}（traceId: ${error.traceId}）` : base;
}

export function normalizeForMatch(text) {
  if (!text) return '';
  let normalized = '';
  for (let index = 0; index < text.length; index += 1) {
    const character = text[index];
    if (!/\s/.test(character)) normalized += character.toLowerCase();
  }
  return normalized;
}

export function cleanQuote(quote) {
  return (quote || '').replace(/(?:…|\.{3,})\s*$/u, '').trim();
}

/**
 * Find a quote in plain text while ignoring whitespace and case.
 * Returns UTF-16 boundaries in the original text, or null when nothing matched.
 */
export function findQuoteRange(text, quote) {
  if (!text || !quote) return null;
  const target = normalizeForMatch(cleanQuote(quote));
  if (!target) return null;

  const normalizedChars = [];
  const originalIndexes = [];
  for (let index = 0; index < text.length; index += 1) {
    const character = text[index];
    if (!/\s/.test(character)) {
      normalizedChars.push(character.toLowerCase());
      originalIndexes.push(index);
    }
  }
  const normalized = normalizedChars.join('');

  const candidates = [target];
  if (target.length > 80) candidates.push(target.slice(0, 80));
  if (target.length > 40) candidates.push(target.slice(0, 40));

  for (const candidate of candidates) {
    const start = normalized.indexOf(candidate);
    if (start < 0) continue;
    const startOriginal = originalIndexes[start];
    const endOriginal = originalIndexes[start + candidate.length - 1] + 1;
    return { start: startOriginal, end: endOriginal };
  }
  return null;
}

export function highlightSegments(text, quote) {
  if (!text) return [];
  const range = findQuoteRange(text, quote);
  if (!range) return [{ text, highlight: false }];
  const segments = [];
  if (range.start > 0) segments.push({ text: text.slice(0, range.start), highlight: false });
  segments.push({ text: text.slice(range.start, range.end), highlight: true });
  if (range.end < text.length) segments.push({ text: text.slice(range.end), highlight: false });
  return segments.filter((segment) => segment.text);
}

export function visibilityLabel(visibility) {
  return visibility === 'PUBLIC' ? '公开' : '私有';
}

export function fileExtLabel(fileExt) {
  return (fileExt || 'file').toUpperCase();
}
