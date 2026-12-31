<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue';
import { api } from '../api';
import { errorMessage, formatDateTime, formatNumber } from '../utils';
import CitationList from './CitationList.vue';

const props = defineProps({
  kbId: { type: Number, required: true },
});

const emit = defineEmits(['jump']);

const MODES = [
  { value: 'HYBRID_RERANK', label: '混合 + Rerank', hint: '精度优先，检索后追加 Rerank' },
  { value: 'HYBRID', label: '混合检索', hint: 'BM25 + kNN，RRF 融合' },
  { value: 'VECTOR', label: '向量检索', hint: '仅按语义相似度召回' },
];

const sessions = ref([]);
const sessionId = ref(null);
const sessionsLoading = ref(false);
const messagesLoading = ref(false);
const messages = ref([]);
const error = ref('');
const question = ref('');
const topK = ref(5);
const mode = ref('HYBRID_RERANK');
const creatingSession = ref(false);
const isStreaming = ref(false);
const streamingQuestion = ref('');
const streamingContent = ref('');
const streamingCitations = ref([]);
const streamingUsage = ref(null);
const streamingLatencyMs = ref(null);
const chatScrollEl = ref(null);
const questionInput = ref(null);

let streamController = null;
let alive = true;

const selectedMode = computed(() => MODES.find((item) => item.value === mode.value) || MODES[0]);
const canSend = computed(() => (
  Boolean(sessionId.value)
  && !isStreaming.value
  && !messagesLoading.value
  && Boolean(question.value.trim())
));
const busy = computed(() => isStreaming.value || creatingSession.value);
const streamingTokens = computed(() => {
  const usage = streamingUsage.value;
  if (!usage) return '';
  return `${formatNumber(usage.promptTokens)} in / ${formatNumber(usage.completionTokens)} out tokens`;
});

function scrollToBottom() {
  nextTick(() => {
    if (!chatScrollEl.value) return;
    chatScrollEl.value.scrollTop = chatScrollEl.value.scrollHeight;
  });
}

async function refreshSessions() {
  const data = await api.listSessions(props.kbId, 1, 50);
  sessions.value = data?.records || [];
}

async function loadMessages(targetId, { silent = false } = {}) {
  if (!targetId) {
    messages.value = [];
    return;
  }
  if (!silent) messagesLoading.value = true;
  try {
    const firstPage = await api.listMessages(targetId, 1, 100);
    let pageResult = firstPage;
    const total = firstPage?.total || 0;
    if (total > 100) {
      pageResult = await api.listMessages(targetId, Math.ceil(total / 100), 100);
    }
    if (sessionId.value !== targetId) return;
    messages.value = pageResult?.records || [];
    scrollToBottom();
  } catch (requestError) {
    if (!silent) error.value = errorMessage(requestError);
  } finally {
    if (!silent) messagesLoading.value = false;
  }
}

async function createSession() {
  if (busy.value) return;
  creatingSession.value = true;
  error.value = '';
  try {
    const created = await api.createSession(props.kbId, '查看页问答');
    sessions.value = [created, ...sessions.value];
    sessionId.value = created.id;
    messages.value = [];
    await nextTick();
    questionInput.value?.focus();
  } catch (requestError) {
    error.value = errorMessage(requestError);
  } finally {
    creatingSession.value = false;
  }
}

async function selectSession(event) {
  const nextId = Number(event?.target?.value);
  if (!nextId || nextId === sessionId.value) return;
  if (isStreaming.value) {
    error.value = '当前回答生成中，请先等待完成或点击“停止”。';
    event.target.value = sessionId.value;
    return;
  }
  sessionId.value = nextId;
  error.value = '';
  messages.value = [];
  streamingQuestion.value = '';
  streamingContent.value = '';
  streamingCitations.value = [];
  streamingUsage.value = null;
  await loadMessages(nextId);
}

async function init() {
  sessionsLoading.value = true;
  error.value = '';
  try {
    await refreshSessions();
    if (!sessions.value.length) {
      const created = await api.createSession(props.kbId, '查看页问答');
      sessions.value = [created];
      sessionId.value = created.id;
    } else {
      sessionId.value = sessions.value[0].id;
    }
    await loadMessages(sessionId.value);
    await nextTick();
    questionInput.value?.focus();
  } catch (requestError) {
    error.value = errorMessage(requestError);
  } finally {
    sessionsLoading.value = false;
  }
}

function useSuggestion(text) {
  if (busy.value) return;
  question.value = text;
  nextTick(() => questionInput.value?.focus());
}

function onComposerKeydown(event) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault();
    sendQuestion();
  }
}

function validateQuestion(text) {
  if (!text) return '请输入问题';
  if (text.length > 2000) return '问题不能超过 2000 个字符';
  const k = Number(topK.value);
  if (!Number.isInteger(k) || k < 1 || k > 20) return 'topK 需为 1–20 的整数';
  return '';
}

function resetStreaming() {
  isStreaming.value = false;
  streamingQuestion.value = '';
  streamingContent.value = '';
  streamingCitations.value = [];
  streamingUsage.value = null;
  streamingLatencyMs.value = null;
  streamController = null;
}

async function sendQuestion() {
  if (busy.value) return;
  const text = question.value.trim();
  const validationError = validateQuestion(text);
  if (validationError) {
    error.value = validationError;
    return;
  }
  if (!sessionId.value) {
    error.value = '当前没有可用会话，请先新建会话';
    return;
  }

  error.value = '';
  question.value = '';
  streamingQuestion.value = text;
  streamingContent.value = '';
  streamingCitations.value = [];
  streamingUsage.value = null;
  streamingLatencyMs.value = null;
  isStreaming.value = true;
  streamController = new AbortController();
  scrollToBottom();

  let receivedDone = false;
  try {
    await api.streamAsk(sessionId.value, {
      question: text,
      topK: Number(topK.value),
      mode: mode.value,
    }, {
      signal: streamController.signal,
      onEvent: ({ event, data }) => {
        if (event === 'delta') {
          streamingContent.value += data?.content || '';
          scrollToBottom();
        } else if (event === 'citations') {
          streamingCitations.value = data?.citations || [];
        } else if (event === 'done') {
          receivedDone = true;
          streamingUsage.value = data?.usage || null;
          streamingLatencyMs.value = data?.latencyMs ?? null;
        }
      },
    });
    if (!receivedDone) {
      error.value = '回答流提前结束，请重试。';
    }
  } catch (requestError) {
    if (requestError?.name === 'AbortError') {
      error.value = '已停止生成。';
    } else {
      error.value = errorMessage(requestError);
    }
  } finally {
    if (alive) {
      await loadMessages(sessionId.value, { silent: true });
      refreshSessions().catch(() => {});
      resetStreaming();
      await nextTick();
      questionInput.value?.focus();
    }
  }
}

function stopStreaming() {
  streamController?.abort();
}

function jumpToCitation(citation) {
  if (!citation?.documentId) return;
  emit('jump', citation);
}

onMounted(() => {
  init();
});

onBeforeUnmount(() => {
  alive = false;
  streamController?.abort();
});
</script>

<template>
  <div class="chat-view">
    <section class="chat-panel panel">
      <header class="chat-panel-head">
        <div>
          <p class="eyebrow">ASK THE KB</p>
          <h2>知识库问答</h2>
          <p class="chat-subtitle">回答只基于命中的切片，并附带可回溯的引用。</p>
        </div>
        <div class="session-controls">
          <label class="field-label compact-label" for="chat-session">会话</label>
          <select
            id="chat-session"
            class="select-input session-select"
            :value="sessionId === null ? '' : String(sessionId)"
            :disabled="sessionsLoading || isStreaming"
            @change="selectSession"
          >
            <option v-if="!sessions.length" value="">暂无会话</option>
            <option v-for="session in sessions" :key="session.id" :value="String(session.id)">
              {{ session.title }} · {{ formatDateTime(session.updatedAt) }}
            </option>
          </select>
          <button class="button ghost small" type="button" :disabled="busy" @click="createSession">
            {{ creatingSession ? '新建中…' : '＋ 新会话' }}
          </button>
        </div>
      </header>

      <div ref="chatScrollEl" class="chat-messages" aria-live="polite">
        <div v-if="sessionsLoading" class="panel-loading chat-loading">
          <span class="spinner"></span>
          <span>正在读取会话…</span>
        </div>

        <div v-else-if="messagesLoading" class="panel-loading chat-loading">
          <span class="spinner"></span>
          <span>正在读取消息…</span>
        </div>

        <div v-else-if="!messages.length && !isStreaming" class="chat-empty">
          <div class="chat-empty-art">✧</div>
          <h2>从一份文档开始提问</h2>
          <p>试试下面的问题，或者直接输入你想了解的流程、概念和细节。证据不足时，系统会主动拒答。</p>
          <div class="suggestion-row">
            <button type="button" class="suggestion-chip" @click="useSuggestion('请总结这份文档的核心内容')">
              请总结这份文档的核心内容
            </button>
            <button type="button" class="suggestion-chip" @click="useSuggestion('文档中描述的主要流程是什么？')">
              文档中描述的主要流程是什么？
            </button>
            <button type="button" class="suggestion-chip" @click="useSuggestion('有哪些关键概念？它们之间是什么关系？')">
              有哪些关键概念？它们之间是什么关系？
            </button>
          </div>
        </div>

        <template v-else>
          <article
            v-for="message in messages"
            :key="message.id"
            class="chat-message"
            :class="(message.role || '').toLowerCase()"
          >
            <header class="chat-message-head">
              <span class="chat-avatar">{{ message.role === 'USER' ? '我' : 'AI' }}</span>
              <strong>{{ message.role === 'USER' ? '你' : '知识库助手' }}</strong>
              <span v-if="message.createdAt" class="message-time">{{ formatDateTime(message.createdAt) }}</span>
            </header>
            <div class="message-content" v-text="message.content"></div>
            <CitationList v-if="message.role !== 'USER'" :citations="message.citations || []" @jump="jumpToCitation" />
            <footer v-if="message.role !== 'USER' && (message.model || message.latencyMs)" class="message-footer">
              <span v-if="message.model">{{ message.model }}</span>
              <span v-if="message.promptTokens || message.completionTokens">
                {{ formatNumber(message.promptTokens) }} in / {{ formatNumber(message.completionTokens) }} out tokens
              </span>
              <span v-if="message.latencyMs">{{ (message.latencyMs / 1000).toFixed(2) }} s</span>
            </footer>
          </article>

          <template v-if="isStreaming">
            <article class="chat-message user optimistic">
              <header class="chat-message-head">
                <span class="chat-avatar">我</span>
                <strong>你</strong>
                <span class="message-time">发送中</span>
              </header>
              <div class="message-content" v-text="streamingQuestion"></div>
            </article>
            <article class="chat-message assistant streaming">
              <header class="chat-message-head">
                <span class="chat-avatar">AI</span>
                <strong>知识库助手</strong>
                <span class="message-time">
                  {{ selectedMode.label }} · topK {{ topK }}
                </span>
              </header>
              <div v-if="!streamingContent" class="typing-indicator" aria-label="正在生成回答">
                <span></span><span></span><span></span>
                <em>正在检索证据并生成回答…</em>
              </div>
              <div v-else class="message-content" v-text="streamingContent"></div>
              <CitationList :citations="streamingCitations" @jump="jumpToCitation" />
              <footer v-if="streamingUsage || streamingLatencyMs" class="message-footer">
                <span v-if="streamingTokens">{{ streamingTokens }}</span>
                <span v-if="streamingLatencyMs">{{ (streamingLatencyMs / 1000).toFixed(2) }} s</span>
              </footer>
            </article>
          </template>
        </template>
      </div>

      <div v-if="error" class="inline-alert error chat-error" role="alert">{{ error }}</div>

      <form class="chat-composer" @submit.prevent="sendQuestion">
        <div class="composer-main">
          <textarea
            ref="questionInput"
            v-model="question"
            class="text-area chat-input"
            rows="2"
            maxlength="2000"
            placeholder="基于当前知识库提问，Enter 发送，Shift+Enter 换行"
            :disabled="isStreaming"
            @keydown="onComposerKeydown"
          ></textarea>
          <div class="composer-side">
            <button v-if="isStreaming" class="button danger-ghost stop-button" type="button" @click="stopStreaming">
              停止
            </button>
            <button v-else class="button primary send-button" type="submit" :disabled="!canSend">
              发送
            </button>
          </div>
        </div>
        <div class="composer-options">
          <label class="composer-option">
            <span>检索策略</span>
            <select v-model="mode" class="select-input compact-select" :disabled="isStreaming">
              <option v-for="item in MODES" :key="item.value" :value="item.value">{{ item.label }}</option>
            </select>
          </label>
          <label class="composer-option">
            <span>topK</span>
            <input v-model.number="topK" class="text-input topk-input compact-input" type="number" min="1" max="20" step="1" :disabled="isStreaming" />
          </label>
          <span class="composer-mode-hint">{{ selectedMode.hint }}</span>
          <span class="composer-char-count">{{ question.length }} / 2000</span>
        </div>
      </form>
    </section>
  </div>
</template>
