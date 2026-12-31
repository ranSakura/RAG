<script setup>
import { computed, nextTick, ref, watch } from 'vue';
import { api } from '../api';
import { errorMessage, highlightSegments, statusMeta } from '../utils';
import PdfViewer from './PdfViewer.vue';

const props = defineProps({
  document: { type: Object, required: true },
  jump: { type: Object, default: null },
});

const textLoading = ref(false);
const textError = ref('');
const textContent = ref('');
const textViewerEl = ref(null);
let textLoadId = 0;

const fileExt = computed(() => (props.document?.fileExt || '').toLowerCase());
const isPdf = computed(() => fileExt.value === 'pdf');
const isText = computed(() => fileExt.value === 'md' || fileExt.value === 'txt');
const status = computed(() => statusMeta(props.document?.status));
const isReady = computed(() => props.document?.status === 'READY');
const segments = computed(() => highlightSegments(textContent.value, props.jump?.quote));
const hasHighlight = computed(() => segments.value.some((segment) => segment.highlight));
const jumpQuote = computed(() => (props.jump?.quote || '').trim());

async function loadText() {
  const requestId = ++textLoadId;
  textError.value = '';
  textContent.value = '';
  if (!isText.value || !isReady.value) return;
  textLoading.value = true;
  try {
    const { blob } = await api.getDocumentFile(props.document.id);
    const text = await blob.text();
    if (requestId === textLoadId) {
      textContent.value = text;
    }
  } catch (requestError) {
    if (requestId === textLoadId) {
      textError.value = errorMessage(requestError);
    }
  } finally {
    if (requestId === textLoadId) textLoading.value = false;
  }
}

function scrollToHighlight() {
  if (!hasHighlight.value) return;
  nextTick(() => {
    textViewerEl.value?.querySelector('.text-highlight')?.scrollIntoView({ behavior: 'smooth', block: 'center' });
  });
}

watch(
  () => [props.document?.id, props.document?.status, props.document?.activeVersionId],
  () => {
    loadText();
  },
  { immediate: true },
);

watch(
  () => [props.jump?.quote, props.jump?.nonce, textContent.value],
  () => {
    scrollToHighlight();
  },
  { flush: 'post' },
);
</script>

<template>
  <div class="document-viewer">
    <div v-if="!isReady" class="viewer-placeholder">
      <span v-if="document.status !== 'FAILED'" class="spinner"></span>
      <p class="viewer-title">
        {{ document.status === 'FAILED' ? '这份文档入库失败' : '文档正在入库' }}
      </p>
      <p v-if="document.status === 'FAILED'">{{ document.errorMessage || '未返回详细错误' }}</p>
      <p v-else class="muted">当前状态：{{ status.label }}。页面会自动刷新，完成后即可预览与引用定位。</p>
    </div>

    <PdfViewer
      v-else-if="isPdf"
      :key="`${document.id}-${document.activeVersionId || 'v'}`"
      :document-id="document.id"
      :jump="jump"
    />

    <template v-else-if="isText">
      <div v-if="jumpQuote" class="quote-banner text-quote-banner">
        <span class="quote-label">引用片段</span>
        <span class="quote-text">{{ jumpQuote }}</span>
      </div>
      <div v-if="textLoading" class="viewer-placeholder">
        <span class="spinner"></span>
        <p>正在读取文本…</p>
      </div>
      <div v-else-if="textError" class="viewer-placeholder error-state">
        <p class="viewer-title">文本暂时无法预览</p>
        <p>{{ textError }}</p>
      </div>
      <div v-else ref="textViewerEl" class="text-viewer">
        <pre><template v-for="(segment, index) in segments" :key="index"><mark v-if="segment.highlight" class="text-highlight">{{ segment.text }}</mark><template v-else>{{ segment.text }}</template></template></pre>
        <p v-if="jumpQuote && !hasHighlight" class="locator-warning inline-warning">
          未能在文本中匹配引用片段，请结合上方引用内容人工核对。
        </p>
      </div>
    </template>

    <div v-else class="viewer-placeholder">
      <p class="viewer-title">该格式暂不支持直接预览</p>
      <p class="muted">
        {{ fileExt ? `.${fileExt}` : '当前文件' }} 已参与解析、切片和检索。你可以切换到“切片”查看入库后的内容。
      </p>
    </div>
  </div>
</template>
