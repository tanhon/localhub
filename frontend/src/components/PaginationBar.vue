<script setup lang="ts">
defineProps<{ page: number; totalPages: number }>()
const emit = defineEmits<{ change: [page: number] }>()
</script>

<template>
  <nav v-if="totalPages > 1 || page > 1" class="pagination" aria-label="分页">
    <button class="btn btn--secondary" type="button" :disabled="page <= 1" @click="emit('change', page - 1)">
      上一页
    </button>
    <span aria-current="page">{{ page }} / {{ Math.max(totalPages, 1) }} 页</span>
    <button class="btn btn--secondary" type="button" :disabled="page >= totalPages" @click="emit('change', page + 1)">
      下一页
    </button>
  </nav>
</template>

<style scoped>
.pagination {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: var(--space-3);
  margin-block: var(--space-6) var(--space-3);
}
.pagination span {
  color: var(--color-link);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  font-variant-numeric: tabular-nums;
}
</style>
