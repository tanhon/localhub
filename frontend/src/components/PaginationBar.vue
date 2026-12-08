<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import IconGlyph from './IconGlyph.vue'

const props = withDefaults(
  defineProps<{
    page: number
    totalPages: number
    showJumper?: boolean
  }>(),
  { showJumper: true },
)

const emit = defineEmits<{ change: [page: number] }>()

const safeTotal = computed(() => Math.max(props.totalPages, 1))
const jumpInput = ref('')

watch(
  () => props.page,
  () => {
    jumpInput.value = ''
  },
)

function goTo(target: number) {
  const clamped = Math.min(Math.max(Math.trunc(target), 1), safeTotal.value)
  if (clamped !== props.page) emit('change', clamped)
}

function submitJump() {
  const raw = jumpInput.value.trim()
  if (!raw) return
  const parsed = Number(raw)
  if (!Number.isFinite(parsed)) {
    jumpInput.value = ''
    return
  }
  const clamped = Math.min(Math.max(Math.trunc(parsed), 1), safeTotal.value)
  jumpInput.value = ''
  if (clamped !== props.page) emit('change', clamped)
}
</script>

<template>
  <nav v-if="totalPages > 1 || page > 1" class="eb-pagination" aria-label="分页">
    <div class="eb-pagination__controls">
      <button
        class="eb-pagination__btn"
        type="button"
        :disabled="page <= 1"
        aria-label="首页"
        title="首页"
        @click="goTo(1)"
      >
        <IconGlyph name="chevronsLeft" :size="16" />
      </button>
      <button
        class="eb-pagination__btn"
        type="button"
        :disabled="page <= 1"
        aria-label="上一页"
        title="上一页"
        @click="goTo(page - 1)"
      >
        <IconGlyph name="chevronLeft" :size="16" />
      </button>
      <span class="eb-pagination__label" aria-current="page">
        {{ page }} / {{ safeTotal }}
      </span>
      <button
        class="eb-pagination__btn"
        type="button"
        :disabled="page >= safeTotal"
        aria-label="下一页"
        title="下一页"
        @click="goTo(page + 1)"
      >
        <IconGlyph name="chevron" :size="16" />
      </button>
      <button
        class="eb-pagination__btn"
        type="button"
        :disabled="page >= safeTotal"
        aria-label="末页"
        title="末页"
        @click="goTo(safeTotal)"
      >
        <IconGlyph name="chevronsRight" :size="16" />
      </button>
    </div>

    <form v-if="showJumper && safeTotal > 1" class="eb-pagination__jump" @submit.prevent="submitJump">
      <label class="eb-pagination__jump-label">
        <span>跳至</span>
        <input
          v-model="jumpInput"
          class="eb-pagination__input"
          type="text"
          inputmode="numeric"
          autocomplete="off"
          aria-label="跳转页码"
        />
        <span>页</span>
      </label>
      <button class="eb-pagination__go" type="submit">跳转</button>
    </form>
  </nav>
</template>

<style scoped>
.eb-pagination {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 0.75rem 1.25rem;
  margin-block: var(--space-6) var(--space-2);
}

.eb-pagination__controls {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
}

.eb-pagination__btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 2.125rem;
  height: 2.125rem;
  padding: 0;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-btn);
  background: var(--color-surface-page);
  color: var(--color-ink-800);
  transition: background-color var(--duration-fast), border-color var(--duration-fast);
}

.eb-pagination__btn:hover:not(:disabled) {
  background: var(--color-surface-subtle);
  border-color: var(--color-border-strong);
}

.eb-pagination__label {
  min-width: 4.25rem;
  padding-inline: 0.35rem;
  text-align: center;
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  font-variant-numeric: tabular-nums;
}

.eb-pagination__jump {
  display: inline-flex;
  align-items: center;
  gap: 0.45rem;
}

.eb-pagination__jump-label {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  font-size: var(--text-sm);
  color: var(--color-ink-500);
}

.eb-pagination__input {
  width: 3.5rem;
  min-height: 2.125rem;
  height: 2.125rem;
  padding: 0 0.45rem;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-btn);
  background: var(--color-surface-page);
  color: var(--color-ink-900);
  font-size: var(--text-sm);
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
  text-align: center;
  transition: border-color var(--duration-fast), box-shadow var(--duration-fast);
}

.eb-pagination__input:focus,
.eb-pagination__input:focus-visible {
  outline: none;
  border-color: var(--color-link);
  box-shadow: 0 0 0 2px rgba(54, 89, 227, 0.16);
}

.eb-pagination__go {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 2.125rem;
  padding: 0 0.7rem;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-btn);
  background: var(--color-surface-page);
  color: var(--color-ink-800);
  font-size: 0.8125rem;
  font-weight: var(--weight-semibold);
  transition: background-color var(--duration-fast), border-color var(--duration-fast);
}

.eb-pagination__go:hover {
  background: var(--color-surface-subtle);
  border-color: var(--color-border-strong);
}
</style>
