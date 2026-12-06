<script setup lang="ts">
defineProps<{ title: string }>()
</script>

<template>
  <section class="auth-page" aria-labelledby="auth-title">
    <div class="auth-card">
      <h1 id="auth-title">{{ title }}</h1>
      <slot />
      <div class="auth-footer">
        <slot name="footer" />
      </div>
    </div>
  </section>
</template>

<style scoped>
.auth-page {
  display: grid;
  justify-items: center;
  align-items: start;
  padding: clamp(var(--space-8), 8vw, 6rem) var(--space-4);
}

.auth-card {
  width: min(100%, 27rem);
  padding: clamp(var(--space-5), 5vw, var(--space-8));
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
}

h1 {
  margin-bottom: var(--space-5);
  font-size: clamp(2rem, 5vw, var(--text-3xl));
  line-height: var(--leading-tight);
}

:slotted(form) {
  display: grid;
  gap: var(--space-4);
}

.auth-card :deep(.field-error),
.auth-card :deep(.field-hint) {
  margin: 0;
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.auth-card :deep(.field-error) {
  color: var(--color-danger-text);
}

.auth-card :deep(.field-hint) {
  color: var(--color-ink-500);
}

.auth-card :deep(input[aria-invalid="true"]) {
  border-color: var(--color-danger-text);
}

.auth-footer {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-1);
  margin-top: var(--space-3);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.auth-footer :slotted(a) {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-target-min);
}
</style>
