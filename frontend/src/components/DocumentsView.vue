<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { api } from '../api';
import {
  ACTIVE_STATUSES,
  errorMessage,
  fileExtLabel,
  formatBytes,
  formatDateTime,
  formatNumber,
  statusMeta,
} from '../utils';
import DocumentViewer from './DocumentViewer.vue';
import StatusBadge from './StatusBadge.vue';

const props = defineProps({
  kbId: { type: Number, required: true },
  canWrite: { type: Boolean, default: false },
  jumpTarget: { type: Object, default: null },
});

const emit = defineEmits(['documents-changed']);

const page = ref(1);
const pageSize = 20;
const totalDocs = ref(0);
const documents = ref([]);
const loadingDocs = ref(false);
const error = ref('');

const selectedId = ref(null);
const detail = ref(null);
const versions = ref([]);
const detailLoading = ref(false);
const detailError = ref('');

const detailTab = ref('preview');
const chunks = ref([]);
const chunksTotal = ref(0);
const chunkPage = ref(1);
const chunksLoaded = ref(false);
const chunksLoading = ref(false);
const chunksError = ref('');
const CHUNK_PAGE_SIZE = 8;

const uploadInput = ref(null);
const versionInput = ref(null);
const uploading = ref(false);
const uploadingVersion = ref(false);
const rollingBack = ref(null);
const deleting = ref(false);
const notice = ref('');
const viewerJump = ref(null);
const consumedJump = ref(null);

let pollTimer = null;
let noticeTimer = null;
let alive = true;

const selectedListItem = computed(() => documents.value.find((item) => item.id === selectedId.value) || null);
const canUpload = computed(() => props.canWrite && !uploading.value);
const hasMoreChunks = computed(() => chunks.value.length < chunksTotal.value);
const activeVersion = computed(() => versions.value.find((item) => item.active) || null);

function showNotice(message) {
  notice.value = message;
  window.clearTimeout(noticeTimer);
  noticeTimer = window.setTimeout(() => {
    notice.value = '';
  }, 5000);
}

function hasActiveWork() {
  if (documents.value.some((item) => ACTIVE_STATUSES.has(item.status))) return true;
  if (detail.value && ACTIVE_STATUSES.has(detail.value.status)) return true;
  return versions.value.some((item) => ACTIVE_STATUSES.has(item.status));
}

function clearPoll() {
  window.clearTimeout(pollTimer);
  pollTimer = null;
}

function schedulePoll() {
  clearPoll();
  if (!alive || !hasActiveWork()) return;
  pollTimer = window.setTimeout(async () => {
    try {
      await loadDocuments({ silent: true });
      if (selectedId.value) await refreshDetail({ silent: true });
    } catch {
      // errors are already recorded by loaders
    } finally {
      schedulePoll();
    }
  }, 2500);
}

async function loadDocuments({ silent = false } = {}) {
  if (!silent) loadingDocs.value = true;
  error.value = '';
  try {
    const result = await api.listDocuments(props.kbId, page.value, pageSize);
    documents.value = result?.records || [];
    totalDocs.value = result?.total || 0;
    schedulePoll();
  } catch (requestError) {
    if (!silent) error.value = errorMessage(requestError);
  } finally {
    if (!silent) loadingDocs.value = false;
  }
}

async function loadVersions() {
  if (!selectedId.value) return;
  const list = await api.listVersions(selectedId.value);
  versions.value = list || [];
}

async function refreshDetail({ silent = false } = {}) {
  if (!selectedId.value) return;
  const requestId = selectedId.value;
  if (!silent) detailLoading.value = true;
  try {
    const [doc, versionList] = await Promise.all([
      api.getDocument(requestId),
      api.listVersions(requestId),
    ]);
    if (selectedId.value !== requestId) return;
    detail.value = doc;
    versions.value = versionList || [];
    detailError.value = '';
    // A version/reindex may have changed the slice list.
    if (chunksLoaded.value) {
      await loadChunks(chunkPage.value, { silent: true });
    }
    schedulePoll();
  } catch (requestError) {
    if (!silent) detailError.value = errorMessage(requestError);
  } finally {
    if (!silent) detailLoading.value = false;
  }
}

async function selectDocument(id, { keepJump = false } = {}) {
  const targetId = Number(id);
  if (!targetId) return;
  if (!keepJump) viewerJump.value = null;
  selectedId.value = targetId;
  detail.value = null;
  versions.value = [];
  chunks.value = [];
  chunksTotal.value = 0;
  chunkPage.value = 1;
  chunksLoaded.value = false;
  chunksError.value = '';
  detailTab.value = 'preview';
  detailError.value = '';
  await refreshDetail();
}

async function loadChunks(targetPage = 1, { silent = false } = {}) {
  if (!selectedId.value) return;
  const requestId = selectedId.value;
  if (!silent) chunksLoading.value = true;
  chunksError.value = '';
  try {
    const result = await api.listChunks(requestId, targetPage, CHUNK_PAGE_SIZE);
    if (selectedId.value !== requestId) return;
    chunks.value = result?.records || [];
    chunksTotal.value = result?.total || 0;
    chunkPage.value = result?.page || targetPage;
    chunksLoaded.value = true;
  } catch (requestError) {
    if (selectedId.value === requestId) chunksError.value = errorMessage(requestError);
  } finally {
    if (!silent) chunksLoading.value = false;
  }
}

function switchDetailTab(tab) {
  detailTab.value = tab;
  if (tab === 'chunks' && !chunksLoaded.value) {
    loadChunks(1);
  }
  if (tab === 'versions' && selectedId.value) {
    loadVersions().catch(() => {});
  }
}

async function handleJump(target) {
  if (!target || !target.documentId) return;
  const nonce = target.nonce || `jump-${Date.now()}`;
  if (nonce === consumedJump.value) return;
  consumedJump.value = nonce;
  const targetId = Number(target.documentId);
  if (selectedId.value !== targetId || !detail.value) {
    await selectDocument(targetId, { keepJump: true });
  }
  detailTab.value = 'preview';
  viewerJump.value = { ...target, documentId: targetId, nonce };
}

function validateFile(file) {
  if (!file) return '请选择文件';
  const ext = (file.name.split('.').pop() || '').toLowerCase();
  if (!['pdf', 'docx', 'md', 'txt'].includes(ext)) return '仅支持 pdf、docx、md、txt 格式';
  if (file.size > 20 * 1024 * 1024) return '单个文件不能超过 20 MB';
  return '';
}

async function handleUpload(event) {
  const input = event.target;
  const file = input.files?.[0];
  if (!file) return;
  const validationError = validateFile(file);
  if (validationError) {
    error.value = validationError;
    input.value = '';
    return;
  }
  uploading.value = true;
  error.value = '';
  try {
    const result = await api.uploadDocument(props.kbId, file);
    showNotice(`已提交「${result.fileName || file.name}」，正在异步入库。`);
    await loadDocuments({ silent: true });
    await selectDocument(result.documentId);
    emit('documents-changed');
  } catch (requestError) {
    error.value = errorMessage(requestError);
  } finally {
    uploading.value = false;
    input.value = '';
  }
}

async function handleVersionUpload(event) {
  const input = event.target;
  const file = input.files?.[0];
  if (!file || !detail.value) return;
  const validationError = validateFile(file);
  if (validationError) {
    detailError.value = validationError;
    input.value = '';
    return;
  }
  uploadingVersion.value = true;
  detailError.value = '';
  try {
    const result = await api.uploadVersion(detail.value.id, file);
    showNotice(`新版本「${result.fileName || file.name}」已提交入库。`);
    detailTab.value = 'versions';
    await refreshDetail();
    emit('documents-changed');
  } catch (requestError) {
    detailError.value = errorMessage(requestError);
  } finally {
    uploadingVersion.value = false;
    input.value = '';
  }
}

async function handleRollback(version) {
  if (!detail.value) return;
  if (!window.confirm(`确认将「${detail.value.fileName}」回滚到 v${version.versionNo}？系统会按该版本重新入库。`)) return;
  rollingBack.value = version.id;
  detailError.value = '';
  try {
    await api.rollbackVersion(detail.value.id, version.id);
    showNotice(`已提交回滚到 v${version.versionNo}，正在重新入库。`);
    await refreshDetail();
    emit('documents-changed');
  } catch (requestError) {
    detailError.value = errorMessage(requestError);
  } finally {
    rollingBack.value = null;
  }
}

async function handleDelete() {
  if (!detail.value || deleting.value) return;
  if (!window.confirm(`确认删除「${detail.value.fileName}」？其切片、版本和检索索引也会被清理。`)) return;
  deleting.value = true;
  detailError.value = '';
  try {
    await api.deleteDocument(detail.value.id);
    selectedId.value = null;
    detail.value = null;
    versions.value = [];
    chunks.value = [];
    viewerJump.value = null;
    detailTab.value = 'preview';
    showNotice('文档已删除。');
    await loadDocuments({ silent: true });
    if (documents.value.length) await selectDocument(documents.value[0].id);
    emit('documents-changed');
  } catch (requestError) {
    detailError.value = errorMessage(requestError);
  } finally {
    deleting.value = false;
  }
}

async function changePage(nextPage) {
  page.value = nextPage;
  await loadDocuments();
  if (documents.value.length) await selectDocument(documents.value[0].id);
}

function triggerUpload() {
  if (props.canWrite) uploadInput.value?.click();
}

function triggerVersionUpload() {
  if (props.canWrite) versionInput.value?.click();
}

function onWindowFocus() {
  if (alive && hasActiveWork()) {
    schedulePoll();
  }
}

onMounted(async () => {
  window.addEventListener('focus', onWindowFocus);
  await loadDocuments();
  if (props.jumpTarget) {
    await handleJump(props.jumpTarget);
  } else if (documents.value.length) {
    await selectDocument(documents.value[0].id);
  }
});

onBeforeUnmount(() => {
  alive = false;
  clearPoll();
  window.clearTimeout(noticeTimer);
  window.removeEventListener('focus', onWindowFocus);
});

watch(
  () => props.jumpTarget,
  (target) => {
    if (target) handleJump(target);
  },
);
</script>

<template>
  <div class="documents-view">
    <div v-if="notice" class="toast" role="status">{{ notice }}</div>

    <div class="documents-layout">
      <aside class="panel doc-list-panel">
        <div class="panel-head">
          <div>
            <p class="eyebrow">DOCUMENTS</p>
            <h2>文档 <span class="count">{{ formatNumber(totalDocs) }}</span></h2>
          </div>
          <button class="icon-button" type="button" aria-label="刷新文档列表" :disabled="loadingDocs" @click="loadDocuments()">
            ↻
          </button>
        </div>

        <div v-if="canWrite" class="upload-control">
          <input ref="uploadInput" class="sr-only" type="file" accept=".pdf,.docx,.md,.txt" @change="handleUpload" />
          <button class="button primary soft block" type="button" :disabled="!canUpload" @click="triggerUpload">
            {{ uploading ? '正在上传…' : '＋ 上传文档' }}
          </button>
          <p class="field-hint">支持 PDF / DOCX / MD / TXT，≤ 20 MB</p>
        </div>
        <p v-else class="read-only-note">公开知识库 · 只读查看</p>

        <p v-if="error" class="inline-alert error" role="alert">{{ error }}</p>

        <div v-if="loadingDocs && !documents.length" class="panel-loading">
          <span class="spinner"></span>
          <span>正在加载文档…</span>
        </div>
        <div v-else-if="!documents.length" class="empty-panel">
          <div class="empty-icon">∅</div>
          <p>还没有文档</p>
          <span v-if="canWrite">上传第一份文档开始构建知识库</span>
          <span v-else>这个知识库暂时为空</span>
        </div>
        <div v-else class="doc-list" role="list">
          <button
            v-for="doc in documents"
            :key="doc.id"
            class="doc-item"
            :class="{ active: doc.id === selectedId }"
            type="button"
            role="listitem"
            @click="selectDocument(doc.id)"
          >
            <span class="file-tile" :class="`ext-${(doc.fileExt || '').toLowerCase()}`">{{ fileExtLabel(doc.fileExt) }}</span>
            <span class="doc-item-body">
              <span class="doc-item-name">{{ doc.fileName }}</span>
              <span class="doc-item-meta">
                <StatusBadge :status="doc.status" />
                <span>{{ formatNumber(doc.chunkCount) }} 个切片</span>
              </span>
            </span>
          </button>
        </div>

        <div v-if="totalDocs > pageSize" class="pager compact">
          <button class="button ghost" type="button" :disabled="page <= 1" @click="changePage(page - 1)">上一页</button>
          <span>{{ page }} / {{ Math.ceil(totalDocs / pageSize) }}</span>
          <button class="button ghost" type="button" :disabled="page * pageSize >= totalDocs" @click="changePage(page + 1)">下一页</button>
        </div>
      </aside>

      <section class="doc-detail-panel">
        <div v-if="detailError" class="inline-alert error detail-alert" role="alert">{{ detailError }}</div>
        <div v-if="detailLoading" class="panel doc-loading">
          <span class="spinner"></span>
          <span>正在加载文档详情…</span>
        </div>
        <div v-else-if="!detail" class="panel empty-detail">
          <div class="empty-icon large">⌕</div>
          <h2>选择一份文档</h2>
          <p v-if="canWrite">从左侧选择文档查看摘要和原文，或者先上传一份资料。</p>
          <p v-else>从左侧选择文档查看摘要、原文和检索切片。</p>
        </div>

        <template v-else>
          <header class="doc-detail-header">
            <div class="detail-title">
              <p class="eyebrow">DOCUMENT DETAIL</p>
              <h2>{{ detail.fileName }}</h2>
              <p class="detail-meta">
                <StatusBadge :status="detail.status" />
                <span>{{ formatBytes(detail.fileSize) }}</span>
                <span>·</span>
                <span>{{ formatNumber(detail.chunkCount) }} 个切片</span>
                <span>·</span>
                <span>更新于 {{ formatDateTime(detail.updatedAt) }}</span>
              </p>
            </div>
            <div class="detail-actions">
              <input
                ref="versionInput"
                class="sr-only"
                type="file"
                accept=".pdf,.docx,.md,.txt"
                @change="handleVersionUpload"
              />
              <button
                v-if="canWrite"
                class="button ghost"
                type="button"
                :disabled="uploadingVersion"
                @click="triggerVersionUpload"
              >
                {{ uploadingVersion ? '上传中…' : '上传新版本' }}
              </button>
              <button class="button ghost" type="button" @click="refreshDetail()">刷新</button>
              <button
                v-if="canWrite"
                class="button danger-ghost"
                type="button"
                :disabled="deleting"
                @click="handleDelete"
              >
                {{ deleting ? '删除中…' : '删除' }}
              </button>
            </div>
          </header>

          <article class="summary-card">
            <div class="summary-head">
              <div>
                <p class="eyebrow">AUTO SUMMARY</p>
                <h3>文档摘要</h3>
              </div>
              <span v-if="detail.indexedAt" class="summary-time">入库 {{ formatDateTime(detail.indexedAt) }}</span>
            </div>
            <p v-if="detail.summary" class="summary-text">{{ detail.summary }}</p>
            <p v-else class="summary-text muted">暂无摘要。摘要会在真实 LLM 可用的入库流程中自动生成，也可能回退为抽取式摘要。</p>
            <p v-if="detail.errorMessage" class="inline-alert error">{{ detail.errorMessage }}</p>
          </article>

          <div class="detail-tabs" role="tablist" aria-label="文档查看维度">
            <button
              class="detail-tab"
              :class="{ active: detailTab === 'preview' }"
              type="button"
              role="tab"
              :aria-selected="detailTab === 'preview'"
              @click="switchDetailTab('preview')"
            >
              原文预览
            </button>
            <button
              class="detail-tab"
              :class="{ active: detailTab === 'versions' }"
              type="button"
              role="tab"
              :aria-selected="detailTab === 'versions'"
              @click="switchDetailTab('versions')"
            >
              版本历史 <span>{{ versions.length }}</span>
            </button>
            <button
              class="detail-tab"
              :class="{ active: detailTab === 'chunks' }"
              type="button"
              role="tab"
              :aria-selected="detailTab === 'chunks'"
              @click="switchDetailTab('chunks')"
            >
              切片内容 <span>{{ formatNumber(chunksTotal || detail.chunkCount) }}</span>
            </button>
          </div>

          <div v-show="detailTab === 'preview'" class="doc-panel panel">
            <DocumentViewer
              :key="`${detail.id}-${detail.activeVersionId || 'none'}`"
              :document="detail"
              :jump="viewerJump"
            />
          </div>

          <div v-show="detailTab === 'versions'" class="doc-panel panel">
            <div v-if="!versions.length" class="empty-panel small">
              <p>暂无版本记录</p>
            </div>
            <div v-else class="version-list">
              <div
                v-for="version in versions"
                :key="version.id"
                class="version-item"
                :class="{ active: version.active }"
              >
                <div class="version-main">
                  <div class="version-title-line">
                    <strong>v{{ version.versionNo }}</strong>
                    <span v-if="version.active" class="pill current">当前版本</span>
                    <StatusBadge :status="version.status" />
                    <span class="version-file">{{ version.fileName }} · {{ formatBytes(version.fileSize) }}</span>
                  </div>
                  <p v-if="version.summary" class="version-summary">{{ version.summary }}</p>
                  <p class="version-meta">
                    创建 {{ formatDateTime(version.createdAt) }}
                    <template v-if="version.activatedAt"> · 生效 {{ formatDateTime(version.activatedAt) }}</template>
                    <template v-if="version.chunkCount"> · {{ formatNumber(version.chunkCount) }} 个切片</template>
                  </p>
                </div>
                <button
                  v-if="canWrite && !version.active && version.status === 'READY'"
                  class="button ghost small"
                  type="button"
                  :disabled="rollingBack === version.id"
                  @click="handleRollback(version)"
                >
                  {{ rollingBack === version.id ? '处理中…' : '回滚到此版本' }}
                </button>
              </div>
            </div>
          </div>

          <div v-show="detailTab === 'chunks'" class="doc-panel panel">
            <div v-if="chunksError" class="inline-alert error">{{ chunksError }}</div>
            <div v-if="chunksLoading && !chunks.length" class="panel-loading">
              <span class="spinner"></span>
              <span>正在加载切片…</span>
            </div>
            <div v-else-if="!chunks.length" class="empty-panel small">
              <p>暂无切片。文档完成解析与切片后，这里会显示检索单元。</p>
            </div>
            <div v-else class="chunk-list">
              <article v-for="chunk in chunks" :key="chunk.id" class="chunk-item">
                <div class="chunk-head">
                  <span class="chunk-index">#{{ chunk.chunkIndex }}</span>
                  <span v-if="chunk.pageNo" class="meta-chip">第 {{ chunk.pageNo }} 页</span>
                  <span v-if="chunk.paragraphNo" class="meta-chip">段落 {{ chunk.paragraphNo }}</span>
                  <span v-if="chunk.tokenCount" class="meta-chip">{{ chunk.tokenCount }} tokens</span>
                  <span v-if="chunk.sectionPath" class="chunk-section">{{ chunk.sectionPath }}</span>
                </div>
                <p class="chunk-content">{{ chunk.content }}</p>
                <details v-if="chunk.parentContent && chunk.parentContent !== chunk.content" class="parent-context">
                  <summary>父块上下文（检索命中子块，生成时使用父块）</summary>
                  <p>{{ chunk.parentContent }}</p>
                </details>
              </article>
            </div>
            <div v-if="chunksTotal > CHUNK_PAGE_SIZE" class="pager">
              <button
                class="button ghost"
                type="button"
                :disabled="chunkPage <= 1 || chunksLoading"
                @click="loadChunks(chunkPage - 1)"
              >
                上一页
              </button>
              <span>{{ chunkPage }} / {{ Math.ceil(chunksTotal / CHUNK_PAGE_SIZE) }}</span>
              <button
                class="button ghost"
                type="button"
                :disabled="!hasMoreChunks || chunksLoading"
                @click="loadChunks(chunkPage + 1)"
              >
                下一页
              </button>
            </div>
          </div>
        </template>
      </section>
    </div>
  </div>
</template>
