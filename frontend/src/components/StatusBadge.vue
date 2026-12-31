<script setup>
import { computed } from 'vue';
import { statusMeta } from '../utils';

const props = defineProps({
  status: { type: String, default: '' },
});

const meta = computed(() => statusMeta(props.status));
</script>

<template>
  <span :class="['status-pill', meta.tone]">
    <i class="status-dot"></i>
    {{ meta.label }}
  </span>
</template>
