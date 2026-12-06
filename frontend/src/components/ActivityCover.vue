<script setup lang="ts">
import { ref, watch } from 'vue'

const props = defineProps<{
  coverUrl?: string | null
  categoryName: string
  title?: string
  priority?: boolean
}>()

const broken = ref(false)
watch(() => props.coverUrl, () => { broken.value = false })
</script>

<template>
  <div class="activity-cover">
    <img
      v-if="coverUrl && !broken"
      :src="coverUrl"
      :alt="title ? `${title}封面` : ''"
      :loading="priority ? 'eager' : 'lazy'"
      decoding="async"
      @error="broken = true"
    />
    <template v-else>
      <svg class="cover-art" viewBox="0 0 400 225" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
        <path class="cover-lines" d="M198 240V125a85 85 0 0 1 170 0v115m-145 0V125a60 60 0 0 1 120 0v115m-95 0V125a35 35 0 0 1 70 0v115M-16 62h119m-119 18h92m-92 18h65"/>
        <path class="cover-mark" d="M285 27v32m-16-16h32M122 119l13-22 13 22-13 22Z" />
        <circle class="cover-mark" cx="344" cy="67" r="6" />
      </svg>
      <span>{{ categoryName }}</span>
    </template>
    <slot />
  </div>
</template>

<style scoped>
.activity-cover {
  position: relative;
  display: flex;
  align-items: end;
  width: 100%;
  aspect-ratio: 16 / 9;
  overflow: hidden;
  background: var(--color-surface-dark);
  color: var(--color-ink-inverse);
}
.activity-cover img, .cover-art { position: absolute; inset: 0; width: 100%; height: 100%; }
.activity-cover img { object-fit: cover; }
.cover-lines { fill: none; stroke: var(--color-ink-terminal); stroke-width: 2; }
.cover-mark { fill: none; stroke: var(--color-brand-mark); stroke-width: 3; }
.activity-cover span {
  position: relative;
  max-width: 100%;
  padding: var(--space-4);
  font-size: clamp(var(--text-md), 2.4vw, var(--text-3xl));
  font-weight: var(--weight-bold);
  overflow-wrap: anywhere;
}
</style>
