<script setup>
defineProps({
  citations: { type: Array, default: () => [] },
});

const emit = defineEmits(['jump']);
</script>

<template>
  <div v-if="citations.length" class="citation-block">
    <p class="citation-heading">引用来源 <span>{{ citations.length }}</span></p>
    <div class="citation-grid">
      <button
        v-for="citation in citations"
        :key="`${citation.chunkId}-${citation.refNo}`"
        class="citation-card"
        type="button"
        title="在文档中定位这段引用"
        @click="emit('jump', citation)"
      >
        <span class="citation-ref">[{{ citation.refNo }}]</span>
        <span class="citation-body">
          <span class="citation-title">{{ citation.documentName }}</span>
          <span class="citation-meta">
            <template v-if="citation.pageNo">第 {{ citation.pageNo }} 页</template>
            <template v-if="citation.pageNo && citation.paragraphNo"> · </template>
            <template v-if="citation.paragraphNo">段落 {{ citation.paragraphNo }}</template>
            <template v-if="citation.sectionPath"> · {{ citation.sectionPath }}</template>
          </span>
          <span v-if="citation.quote" class="citation-quote">{{ citation.quote }}</span>
        </span>
        <span class="citation-arrow">→</span>
      </button>
    </div>
  </div>
</template>
