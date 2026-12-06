<script setup lang="ts">
import { computed } from 'vue'
import type { ActivityCategoryResponse } from '../types/api'

const props = defineProps<{
  categories: ActivityCategoryResponse[]
  selected?: number
}>()
const emit = defineEmits<{ select: [categoryId: number | undefined] }>()
const orderedCategories = computed(() =>
  [...props.categories].sort((left, right) => left.sortOrder - right.sortOrder),
)
</script>

<template>
  <nav class="category-bar" aria-label="活动分类快捷筛选">
    <div class="category-bar__track">
      <button class="category-pill" type="button" :aria-pressed="!selected" @click="emit('select', undefined)">
        全部分类
      </button>
      <button
        v-for="category in orderedCategories"
        :key="category.id"
        class="category-pill"
        type="button"
        :aria-pressed="selected === category.id"
        @click="emit('select', category.id)"
      >
        {{ category.name }}
      </button>
    </div>
  </nav>
</template>

<style scoped>
.category-bar {
  border-bottom: 1px solid var(--color-border-subtle);
}

.category-bar__track {
  display: flex;
  gap: var(--space-2);
  max-width: var(--container-max-width);
  margin-inline: auto;
  padding: var(--space-3) clamp(var(--space-4), 3vw, var(--space-8));
  overflow-x: auto;
}

.category-pill {
  flex: none;
  min-height: var(--touch-target-min);
  padding-inline: var(--space-4);
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-pill);
  background: var(--color-surface-page);
  color: var(--color-ink-700);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  transition: background var(--duration-fast) var(--ease-standard),
    transform var(--duration-fast) var(--ease-standard);
}

.category-pill:hover {
  background: var(--color-surface-muted);
}

.category-pill:active {
  transform: translateY(0.5px);
}

.category-pill[aria-pressed="true"] {
  border-color: var(--color-brand-text);
  background: var(--color-brand-subtle);
  color: var(--color-brand-text);
}
</style>
