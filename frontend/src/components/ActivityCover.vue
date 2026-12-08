<script setup lang="ts">
import { computed, ref, watch } from 'vue'

const props = withDefaults(defineProps<{
  coverUrl?: string | null
  categoryName: string
  title?: string
  priority?: boolean
  ratio?: '2/1' | '16/9'
}>(), {
  ratio: '2/1',
})

const palettes = [
  { bg: '#1E0A3C', mid: '#3A1E6B', stroke: '#6E529E', accent: '#F05537' },
  { bg: '#3E162A', mid: '#6B2441', stroke: '#9E5470', accent: '#FF9466' },
  { bg: '#15224A', mid: '#253C7D', stroke: '#5472BA', accent: '#75A5FF' },
  { bg: '#13322B', mid: '#1E5245', stroke: '#4A8273', accent: '#6ED4A8' },
  { bg: '#3A2115', mid: '#633822', stroke: '#946247', accent: '#F7A960' },
]

const palette = computed(() => {
  let hash = 0
  for (const ch of props.categoryName || 'LocalHub') {
    hash = (hash * 31 + ch.charCodeAt(0)) >>> 0
  }
  return palettes[hash % palettes.length]
})

const broken = ref(false)
watch(() => props.coverUrl, () => { broken.value = false })
</script>

<template>
  <div
    class="activity-cover"
    :class="ratio === '16/9' ? 'activity-cover--16-9' : 'activity-cover--2-1'"
    :style="{
      '--cover-bg': palette.bg,
      '--cover-mid': palette.mid,
      '--cover-stroke': palette.stroke,
      '--cover-accent': palette.accent,
    }"
  >
    <img
      v-if="coverUrl && !broken"
      :src="coverUrl"
      :alt="title ? `${title}封面` : ''"
      :loading="priority ? 'eager' : 'lazy'"
      decoding="async"
      @error="broken = true"
    />
    <template v-else>
      <svg class="cover-art" viewBox="0 0 400 200" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
        <rect width="400" height="200" fill="var(--cover-bg)" />
        <circle cx="330" cy="40" r="118" fill="var(--cover-mid)" />
        <circle cx="330" cy="40" r="82" fill="none" stroke="var(--cover-stroke)" stroke-width="1.5" />
        <circle cx="330" cy="40" r="46" fill="none" stroke="var(--cover-stroke)" stroke-width="1.5" />
        <path d="M-12 152h124m-124 16h86" stroke="var(--cover-stroke)" stroke-width="1.5" />
        <circle cx="294" cy="142" r="7" fill="var(--cover-accent)" />
        <path d="M262 66v22m-11-11h22" stroke="var(--cover-accent)" stroke-width="2.5" stroke-linecap="round" />
      </svg>
      <span class="cover-label">{{ categoryName }}</span>
    </template>
    <slot />
  </div>
</template>

<style scoped>
.activity-cover {
  position: relative;
  display: flex;
  align-items: flex-end;
  width: 100%;
  overflow: hidden;
  background: var(--cover-bg, var(--color-surface-dark));
  color: var(--color-ink-inverse);
}
.activity-cover--2-1 { aspect-ratio: 2 / 1; }
.activity-cover--16-9 { aspect-ratio: 16 / 9; }
.activity-cover img,
.cover-art {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
}
.activity-cover img {
  object-fit: cover;
  transition: transform var(--duration-normal) var(--ease-standard);
}
.cover-label {
  position: relative;
  max-width: 100%;
  padding: var(--space-3) var(--space-4);
  font-family: var(--font-display);
  font-size: clamp(1.05rem, 1.8vw, 1.38rem);
  font-weight: var(--weight-bold);
  letter-spacing: 0.01em;
  overflow-wrap: anywhere;
}
</style>
