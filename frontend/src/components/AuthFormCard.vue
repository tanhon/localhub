<script setup lang="ts">
import { RouterLink } from 'vue-router'
import authSideUrl from '../assets/images/auth-side.jpg'

defineProps<{ title: string }>()
</script>

<template>
  <section class="auth-split" aria-labelledby="auth-title">
    <div class="auth-split__form-col">
      <div class="auth-card">
        <RouterLink class="auth-card__brand" to="/">localhub</RouterLink>
        <h1 id="auth-title">{{ title }}</h1>
        <slot />
        <div class="auth-footer">
          <slot name="footer" />
        </div>
      </div>
    </div>

    <aside class="auth-split__media-col" aria-hidden="true">
      <img :src="authSideUrl" alt="" />
      <div class="auth-split__scrim" />
      <div class="auth-split__caption">
        <p class="auth-split__quote">把周末留给真实的人与热爱</p>
        <p class="auth-split__meta">LocalHub · 发现身边的运动、音乐、手工课与同城好去处</p>
      </div>
    </aside>
  </section>
</template>

<style scoped>
.auth-split {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  min-height: calc(100dvh - var(--shell-header-height) - 1px);
  background: var(--color-surface-page);
}
.auth-split__form-col {
  display: grid;
  place-items: center;
  padding: clamp(2rem, 5vw, 4rem) clamp(1.25rem, 4vw, 3rem);
}
.auth-card {
  width: min(100%, 24.5rem);
}
.auth-card__brand {
  display: inline-block;
  margin-bottom: var(--space-4);
  color: var(--color-brand-mark);
  font-family: var(--font-brand);
  font-size: 1.42rem;
  font-weight: var(--weight-heavy);
  letter-spacing: var(--tracking-brand);
  text-decoration: none;
}
h1 {
  margin: 0 0 var(--space-6);
  color: var(--color-ink-900);
  font-family: var(--font-display);
  font-size: clamp(1.85rem, 3.2vw, 2.35rem);
  font-weight: var(--weight-bold);
  line-height: var(--leading-tight);
  letter-spacing: var(--tracking-display);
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
.auth-card :deep(.field-error) { color: var(--color-danger-text); }
.auth-card :deep(.field-hint) { color: var(--color-ink-500); }
.auth-card :deep(input[aria-invalid="true"]) { border-color: var(--color-danger-text); }

.auth-footer {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-1);
  margin-top: var(--space-5);
  padding-top: var(--space-4);
  border-top: 1px solid var(--color-border-subtle);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.auth-footer :slotted(a) {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-target-min);
  font-weight: var(--weight-bold);
}

.auth-split__media-col {
  position: relative;
  overflow: hidden;
  background: var(--color-surface-dark);
}
.auth-split__media-col img {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.auth-split__scrim {
  position: absolute;
  inset: 0;
  background: linear-gradient(180deg, rgba(30, 10, 60, 0.08) 45%, rgba(30, 10, 60, 0.82) 100%);
}
.auth-split__caption {
  position: absolute;
  inset: auto var(--space-8) var(--space-8) var(--space-8);
  color: var(--color-ink-inverse);
}
.auth-split__quote {
  font-size: 1.5rem;
  font-weight: var(--weight-heavy);
  line-height: 1.3;
  margin-bottom: var(--space-2);
}
.auth-split__meta {
  color: rgba(255, 255, 255, 0.86);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

@media (max-width: 960px) {
  .auth-split { grid-template-columns: minmax(0, 1fr); }
  .auth-split__media-col { display: none; }
}
</style>
