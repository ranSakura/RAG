<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import * as pdfjsLib from 'pdfjs-dist';
import workerSrc from 'pdfjs-dist/build/pdf.worker.min.mjs?url';
import { api } from '../api';
import { cleanQuote, errorMessage, normalizeForMatch } from '../utils';

pdfjsLib.GlobalWorkerOptions.workerSrc = workerSrc;

const props = defineProps({
  documentId: { type: Number, required: true },
  jump: { type: Object, default: null },
});

const loading = ref(true);
const rendering = ref(false);
const error = ref('');
const pageCount = ref(0);
const pageNumber = ref(1);
const pageInput = ref(1);
const stageRef = ref(null);
const canvasRef = ref(null);
const overlayRef = ref(null);
const canvasWidth = ref(0);
const canvasHeight = ref(0);
const highlightRects = ref([]);
const matchState = ref('none');

let pdfDocument = null;
let loadSequence = 0;
let renderSequence = 0;
let activeRenderTask = null;
let appliedJumpNonce = null;
let resizeTimer = null;

const jumpQuote = computed(() => props.jump?.quote || '');
const jumpPage = computed(() => {
  const raw = Number(props.jump?.pageNo);
  if (!Number.isFinite(raw)) return null;
  return Math.max(1, Math.trunc(raw));
});
const isTargetPage = computed(() => jumpPage.value !== null && pageNumber.value === jumpPage.value);
const showMatchNotice = computed(() => {
  if (!jumpQuote.value || !isTargetPage.value) return false;
  return matchState.value !== 'matched';
});
const quotePreview = computed(() => {
  const text = cleanQuote(jumpQuote.value);
  return text.length > 80 ? `${text.slice(0, 80)}…` : text;
});

function disposePdf() {
  if (activeRenderTask) {
    activeRenderTask.cancel();
    activeRenderTask = null;
  }
  if (pdfDocument) {
    pdfDocument.destroy();
    pdfDocument = null;
  }
}

function clampPage(value) {
  const page = Number(value);
  if (!Number.isFinite(page)) return 1;
  return Math.min(Math.max(1, Math.trunc(page)), Math.max(1, pageCount.value));
}

async function renderHighlights(page, viewport) {
  highlightRects.value = [];
  matchState.value = 'none';
  const targetRaw = cleanQuote(jumpQuote.value);
  const target = normalizeForMatch(targetRaw);
  if (!target) return;

  const textContent = await page.getTextContent();
  const entries = [];
  let combined = '';
  for (const item of textContent.items) {
    if (typeof item.str !== 'string') continue;
    const normalized = normalizeForMatch(item.str);
    if (!normalized) continue;
    const start = combined.length;
    combined += normalized;
    entries.push({ item, start, end: combined.length });
  }
  if (!entries.length) return;

  let matchStart = -1;
  let matchEnd = -1;
  const candidates = [target];
  if (target.length > 80) candidates.push(target.slice(0, 80));
  if (target.length > 40) candidates.push(target.slice(0, 40));
  for (const candidate of candidates) {
    const index = combined.indexOf(candidate);
    if (index >= 0) {
      matchStart = index;
      matchEnd = index + candidate.length;
      break;
    }
  }
  if (matchStart < 0) {
    matchState.value = 'page-only';
    return;
  }

  const rectangles = [];
  for (const entry of entries) {
    if (entry.end <= matchStart || entry.start >= matchEnd) continue;
    const transformed = pdfjsLib.Util.transform(viewport.transform, entry.item.transform);
    const fontHeight = Math.hypot(transformed[2], transformed[3]);
    if (!Number.isFinite(fontHeight) || fontHeight <= 0) continue;
    const width = Math.max((entry.item.width || 0) * viewport.scale, 6);
    rectangles.push({
      left: transformed[4],
      top: transformed[5] - fontHeight,
      width,
      height: Math.max(fontHeight, 8),
    });
    if (rectangles.length >= 40) break;
  }
  highlightRects.value = rectangles;
  matchState.value = rectangles.length ? 'matched' : 'page-only';
}

async function renderPage(rawPage, { scroll = false } = {}) {
  if (!pdfDocument) return;
  const targetPage = clampPage(rawPage);
  const sequence = ++renderSequence;
  rendering.value = true;
  try {
    if (activeRenderTask) {
      activeRenderTask.cancel();
      activeRenderTask = null;
    }
    const [page] = await Promise.all([pdfDocument.getPage(targetPage)]);
    if (sequence !== renderSequence) return;

    pageNumber.value = targetPage;
    pageInput.value = targetPage;

    const canvas = canvasRef.value;
    const stage = stageRef.value;
    if (!canvas || !stage) return;

    const baseViewport = page.getViewport({ scale: 1 });
    const available = Math.max(280, Math.min(stage.clientWidth - 32, 880));
    const scale = Math.min(2.5, Math.max(0.35, available / baseViewport.width));
    const viewport = page.getViewport({ scale });
    const pixelRatio = Math.min(window.devicePixelRatio || 1, 2);

    canvasWidth.value = Math.floor(viewport.width);
    canvasHeight.value = Math.floor(viewport.height);
    canvas.width = Math.floor(viewport.width * pixelRatio);
    canvas.height = Math.floor(viewport.height * pixelRatio);
    canvas.style.width = `${canvasWidth.value}px`;
    canvas.style.height = `${canvasHeight.value}px`;

    const context = canvas.getContext('2d', { alpha: false });
    context.setTransform(pixelRatio, 0, 0, pixelRatio, 0, 0);
    context.fillStyle = '#ffffff';
    context.fillRect(0, 0, viewport.width, viewport.height);

    activeRenderTask = page.render({
      canvasContext: context,
      viewport,
      background: '#ffffff',
    });
    await activeRenderTask.promise;
    if (sequence !== renderSequence) return;
    activeRenderTask = null;

    await renderHighlights(page, viewport);
    await nextTick();
    if (scroll) {
      stageRef.value?.scrollIntoView({ behavior: 'smooth', block: 'center' });
    }
  } catch (renderError) {
    if (renderError?.name !== 'RenderingCancelledException') {
      error.value = errorMessage(renderError) || 'PDF 页面渲染失败';
    }
  } finally {
    if (sequence === renderSequence) rendering.value = false;
  }
}

async function loadPdf() {
  const sequence = ++loadSequence;
  loading.value = true;
  error.value = '';
  pageCount.value = 0;
  pageNumber.value = 1;
  pageInput.value = 1;
  highlightRects.value = [];
  matchState.value = 'none';
  appliedJumpNonce = null;
  disposePdf();

  try {
    const { blob } = await api.getDocumentFile(props.documentId);
    if (sequence !== loadSequence) return;
    const data = await blob.arrayBuffer();
    if (sequence !== loadSequence) return;

    const task = pdfjsLib.getDocument({ data });
    const document = await task.promise;
    if (sequence !== loadSequence) {
      document.destroy();
      return;
    }
    pdfDocument = document;
    pageCount.value = document.numPages;
    appliedJumpNonce = props.jump?.nonce ?? null;
    loading.value = false;
    await nextTick();

    const initialPage = jumpPage.value ? clampPage(jumpPage.value) : 1;
    await renderPage(initialPage, { scroll: Boolean(jumpPage.value) });
  } catch (loadError) {
    if (sequence === loadSequence) {
      error.value = errorMessage(loadError) || 'PDF 加载失败';
      loading.value = false;
    }
  }
}

async function applyJump(jump) {
  if (!jump || jump.nonce === appliedJumpNonce) return;
  appliedJumpNonce = jump.nonce;
  if (!pdfDocument) return;
  const target = jumpPage.value ? clampPage(jumpPage.value) : 1;
  await renderPage(target, { scroll: true });
}

function changePage(nextPage) {
  if (!pdfDocument) return;
  const target = clampPage(nextPage);
  if (target === pageNumber.value) return;
  renderPage(target);
}

function onPageInput() {
  const target = clampPage(pageInput.value);
  pageInput.value = target;
  changePage(target);
}

function onResize() {
  if (!pdfDocument) return;
  window.clearTimeout(resizeTimer);
  resizeTimer = window.setTimeout(() => {
    renderPage(pageNumber.value);
  }, 250);
}

onMounted(() => {
  window.addEventListener('resize', onResize);
});

onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize);
  window.clearTimeout(resizeTimer);
  loadSequence += 1;
  renderSequence += 1;
  disposePdf();
});

watch(
  () => props.documentId,
  () => {
    loadPdf();
  },
  { immediate: true },
);

watch(
  () => props.jump?.nonce,
  () => {
    applyJump(props.jump);
  },
);

watch(
  () => [props.jump?.pageNo, props.jump?.quote],
  () => {
    if (!pdfDocument) return;
    if (props.jump?.nonce === appliedJumpNonce) {
      renderPage(pageNumber.value);
    }
  },
);
</script>

<template>
  <div class="pdf-viewer">
    <div v-if="loading" class="viewer-placeholder">
      <span class="spinner"></span>
      <p>正在加载 PDF…</p>
    </div>

    <div v-else-if="error" class="viewer-placeholder error-state">
      <p class="viewer-title">PDF 暂时无法预览</p>
      <p>{{ error }}</p>
    </div>

    <template v-else>
      <div class="pdf-toolbar">
        <div class="pdf-nav">
          <button
            class="icon-button"
            type="button"
            aria-label="上一页"
            :disabled="pageNumber <= 1 || rendering"
            @click="changePage(pageNumber - 1)"
          >
            ‹
          </button>
          <label class="page-jump">
            <span>第</span>
            <input
              v-model.number="pageInput"
              type="number"
              min="1"
              :max="pageCount"
              aria-label="页码"
              @change="onPageInput"
              @keydown.enter.prevent="onPageInput"
            />
            <span>/ {{ pageCount }} 页</span>
          </label>
          <button
            class="icon-button"
            type="button"
            aria-label="下一页"
            :disabled="pageNumber >= pageCount || rendering"
            @click="changePage(pageNumber + 1)"
          >
            ›
          </button>
        </div>

        <div class="pdf-status">
          <span v-if="rendering" class="muted">渲染中…</span>
          <span v-else-if="jumpQuote" class="locator-note">
            引用定位：{{ jumpPage ? `第 ${jumpPage} 页` : '相关页面' }}
          </span>
        </div>
      </div>

      <div v-if="quotePreview" class="quote-banner">
        <span class="quote-label">引用片段</span>
        <span class="quote-text">{{ quotePreview }}</span>
      </div>
      <p v-if="showMatchNotice" class="locator-warning">
        已定位到目标页面，但未能在当前页精确匹配引用文本；请结合下方引用片段人工核对。
      </p>

      <div ref="stageRef" class="pdf-stage-wrap">
        <div
          class="pdf-page"
          :style="{ width: `${canvasWidth}px`, height: `${canvasHeight}px` }"
        >
          <canvas ref="canvasRef"></canvas>
          <div ref="overlayRef" class="pdf-highlight-layer">
            <span
              v-for="(rect, index) in highlightRects"
              :key="index"
              class="pdf-highlight"
              :style="{ left: `${rect.left}px`, top: `${rect.top}px`, width: `${rect.width}px`, height: `${rect.height}px` }"
            ></span>
          </div>
        </div>
      </div>
    </template>
  </div>
</template>
