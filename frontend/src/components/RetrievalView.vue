<script setup>
import { ref } from 'vue';
import { api } from '../api';
import { errorMessage, formatScore } from '../utils';

const props = defineProps({
  kbId: { type: Number, required: true },
});

const emit = defineEmits(['jump']);

const STRATEGIES = [
  {
    value: 'HYBRID_RERANK',
    label: '混合检索 + Rerank',
    hint: 'BM25 + kNN，RRF 融合后重排，精度优先',
  },
  {
    value: 'HYBRID',
    label: '混合检索',
    hint: 'BM25 + kNN，RRF 融合，不加 Rerank',
  },
  {
    value: 'VECTOR',
    label: '向量检索',
    hint: '仅按语义相似度召回',
  },
];

const query = ref('');
const topK = ref(5);
const strategy = ref('HYBRID_RERANK');
const loading = ref(false);
const error = ref('');
const result = ref(null);
const hasSearched = ref(false);
let requestSeq = 0;

function buildRequest() {
  const payload = {
    query: query.value.trim(),
    topK: Number(topK.value),
  };
  if (strategy.value === 'HYBRID_RERANK') {
    payload.mode = 'HYBRID';
    payload.rerank = true;
  } else if (strategy.value === 'HYBRID') {
    payload.mode = 'HYBRID';
    payload.rerank = false;
  } else {
    payload.mode = 'VECTOR';
    payload.rerank = false;
  }
  return payload;
}

function validate() {
  const text = query.value.trim();
  if (!text) return '请输入要检索的问题或关键词';
  if (text.length > 2000) return '检索内容不能超过 2000 个字符';
  const k = Number(topK.value);
  if (!Number.isInteger(k) || k < 1 || k > 20) return 'topK 需为 1–20 的整数';
  return '';
}

async function search() {
  const validationError = validate();
  if (validationError) {
    error.value = validationError;
    return;
  }
  const seq = ++requestSeq;
  loading.value = true;
  error.value = '';
  try {
    const response = await api.retrieve(props.kbId, buildRequest());
    if (seq !== requestSeq) return;
    result.value = response;
    hasSearched.value = true;
  } catch (requestError) {
    if (seq === requestSeq) error.value = errorMessage(requestError);
  } finally {
    if (seq === requestSeq) loading.value = false;
  }
}

function jumpTo(hit) {
  if (!hit?.documentId) return;
  emit('jump', {
    documentId: hit.documentId,
    documentName: hit.documentName,
    pageNo: hit.pageNo,
    paragraphNo: hit.paragraphNo,
    quote: hit.content,
    chunkId: hit.chunkId,
    refNo: hit.refNo,
  });
}

function clearResult() {
  query.value = '';
  result.value = null;
  error.value = '';
  hasSearched.value = false;
}
</script>

<template>
  <div class="retrieval-view">
    <section class="panel retrieval-form-card">
      <div class="retrieval-intro">
        <p class="eyebrow">RETRIEVAL LAB</p>
        <h2>检索测试</h2>
        <p>直接观察知识库召回了哪些切片，对比 VECTOR、HYBRID 与 Rerank 的命中结果。</p>
      </div>

      <form class="retrieval-form" @submit.prevent="search">
        <label class="field-label" for="retrieval-query">问题或关键词</label>
        <textarea
          id="retrieval-query"
          v-model="query"
          class="text-area query-area"
          rows="3"
          maxlength="2000"
          placeholder="例如：这个系统的文档入库流程是什么？"
        ></textarea>
        <div class="query-foot">
          <span class="field-hint">最多 2000 字</span>
          <span class="field-hint">{{ query.length }} / 2000</span>
        </div>

        <div class="retrieval-options">
          <fieldset class="strategy-fieldset">
            <legend class="field-label">检索策略</legend>
            <div class="strategy-options">
              <label v-for="item in STRATEGIES" :key="item.value" class="strategy-option">
                <input v-model="strategy" type="radio" :value="item.value" />
                <span>
                  <strong>{{ item.label }}</strong>
                  <small>{{ item.hint }}</small>
                </span>
              </label>
            </div>
          </fieldset>

          <div class="topk-control">
            <label class="field-label" for="retrieval-topk">返回数量 topK</label>
            <input id="retrieval-topk" v-model.number="topK" class="text-input topk-input" type="number" min="1" max="20" step="1" />
            <span class="field-hint">1–20，默认 5</span>
          </div>
        </div>

        <div class="retrieval-actions">
          <button class="button ghost" type="button" :disabled="loading" @click="clearResult">清空</button>
          <button class="button primary" type="submit" :disabled="loading">
            {{ loading ? '正在检索…' : '开始检索' }}
          </button>
        </div>
        <p v-if="error" class="inline-alert error" role="alert">{{ error }}</p>
      </form>
    </section>

    <section class="retrieval-results" aria-live="polite">
      <div v-if="loading" class="panel retrieval-loading">
        <span class="spinner"></span>
        <div>
          <strong>正在召回并打分…</strong>
          <p>如果是 Rerank 策略，候选切片会经过重排后再返回。</p>
        </div>
      </div>

      <div v-else-if="!hasSearched" class="panel empty-retrieval">
        <div class="empty-illustration">⌕</div>
        <h2>检索结果会出现在这里</h2>
        <p>输入一个问题，选择召回策略，就可以查看每个切片的来源、页码、段落和父块上下文。</p>
      </div>

      <template v-else-if="result">
        <header class="retrieval-summary panel">
          <div>
            <p class="eyebrow">RESULTS</p>
            <h2>命中 <strong>{{ result.hits?.length || 0 }}</strong> 个切片</h2>
          </div>
          <div class="retrieval-stats">
            <span :class="['pill', result.grounded ? 'success' : 'warning']">
              {{ result.grounded ? '证据充分 grounded' : '证据不足' }}
            </span>
            <span class="stat">耗时 {{ result.latencyMs }} ms</span>
            <span class="stat">{{ result.mode || strategy }} · topK {{ topK }}</span>
          </div>
        </header>

        <div v-if="!result.hits?.length" class="panel empty-retrieval">
          <h2>没有找到合适的切片</h2>
          <p>可以尝试更具体的问题、换一种召回策略，或确认文档已经入库完成。</p>
        </div>

        <article v-for="hit in result.hits" :key="hit.chunkId || hit.refNo" class="panel retrieval-hit">
          <div class="hit-head">
            <span class="hit-ref">[{{ hit.refNo }}]</span>
            <div class="hit-title">
              <h3>{{ hit.documentName }}</h3>
              <p class="hit-meta">
                <span v-if="hit.pageNo">第 {{ hit.pageNo }} 页</span>
                <span v-if="hit.pageNo && hit.paragraphNo">·</span>
                <span v-if="hit.paragraphNo">段落 {{ hit.paragraphNo }}</span>
                <span v-if="hit.sectionPath">· {{ hit.sectionPath }}</span>
              </p>
            </div>
            <span class="hit-score">score <strong>{{ formatScore(hit.score) }}</strong></span>
            <button class="button ghost small" type="button" :disabled="!hit.documentId" @click="jumpTo(hit)">
              定位原文
            </button>
          </div>

          <div class="hit-content">
            <span class="content-label">命中子块</span>
            <p>{{ hit.content }}</p>
          </div>
          <details v-if="hit.parentContent && hit.parentContent !== hit.content" class="hit-parent">
            <summary>查看父块上下文</summary>
            <p>{{ hit.parentContent }}</p>
          </details>
        </article>
      </template>
    </section>
  </div>
</template>
