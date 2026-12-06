<script setup lang="ts">
import { computed, ref } from 'vue'
import type { PublicActivityListItemResponse } from '../types/api'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{ activities: PublicActivityListItemResponse[] }>()
const expanded = ref(false)
const availability = '互动地图视图暂未开放（待后端补充场馆经纬度）'

const distribution = computed(() => {
  const grouped = new Map<string, Set<number>>()
  for (const activity of props.activities) {
    const area = [activity.city, activity.district].filter(Boolean).join(' · ') || '地区待补充'
    const venues = grouped.get(area) ?? new Set<number>()
    venues.add(activity.venueId)
    grouped.set(area, venues)
  }
  return [...grouped].map(([area, venues]) => ({ area, count: venues.size }))
    .sort((left, right) => right.count - left.count || left.area.localeCompare(right.area, 'zh-CN'))
})
const venueCount = computed(() => new Set(props.activities.map((activity) => activity.venueId)).size)
</script>

<template>
  <section class="map-panel" aria-label="场馆分布">
    <button
      class="btn btn--ghost map-panel__toggle"
      type="button"
      :aria-expanded="expanded"
      aria-controls="map-panel-content"
      @click="expanded = !expanded"
    >
      <IconGlyph name="map" />
      <span>场馆分布 <span class="badge badge--neutral">地图暂未开放</span></span>
      <IconGlyph name="chevron" class="map-panel__chevron" />
    </button>

    <div id="map-panel-content" class="map-panel__content" :class="{ 'map-panel__content--expanded': expanded }">
      <div class="map-preview">
        <svg class="map-preview__grid" viewBox="0 0 360 400" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
          <path class="map-preview__park" d="M13 28h78v58H13zM255 253h88v80h-88zM55 297h55v69H55zM237 45h48v44h-48z" />
          <path class="map-preview__water" d="M-24 226C56 90 106 281 197 187S301 139 387 51" />
          <path class="map-preview__road" d="M17-5v410M98-5v410M168-5v410M234-5v410M326-5v410M-5 53h370M-5 124h370M-5 223h370M-5 284h370M-5 363h370" />
          <path class="map-preview__avenue" d="M-24 373 248-16M8-10l358 249" />
        </svg>
        <div class="map-preview__notice">
          <IconGlyph name="map" />
          <p>{{ availability }}</p>
        </div>
        <div class="map-preview__controls" role="group" aria-label="地图操作">
          <button class="btn btn--secondary" type="button" disabled aria-disabled="true" aria-label="放大地图，暂未开放" title="暂未开放">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14" /></svg>
          </button>
          <button class="btn btn--secondary" type="button" disabled aria-disabled="true" aria-label="缩小地图，暂未开放" title="暂未开放">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 12h14" /></svg>
          </button>
          <button class="btn btn--secondary" type="button" disabled aria-disabled="true" aria-label="在地图上定位，暂未开放" title="暂未开放">
            <IconGlyph name="pin" />
          </button>
        </div>
      </div>
      <div class="map-panel__summary">
        <div class="map-panel__header">
          <h2>本页场馆分布</h2>
          <span class="badge badge--neutral">{{ venueCount }} 个场馆</span>
        </div>
        <ul v-if="distribution.length">
          <li v-for="{ area, count } in distribution" :key="area">
            <span>{{ area }}</span>
            <span>{{ count }} 个</span>
          </li>
        </ul>
        <p v-else>当前页暂无场馆。</p>
      </div>
    </div>
  </section>
</template>

<style scoped>
.map-panel {
  overflow: hidden;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-page);
}

.map-panel__toggle {
  width: 100%;
  padding: var(--space-2) var(--space-4);
  text-align: left;
}

.map-panel__toggle > span {
  flex: 1;
}

.map-panel__chevron {
  flex: none;
  rotate: 90deg;
}

.map-panel__toggle[aria-expanded="true"] .map-panel__chevron {
  rotate: -90deg;
}

.map-panel__content {
  display: none;
}

.map-panel__content--expanded {
  display: flex;
  flex-direction: column;
}

.map-preview {
  position: relative;
  display: grid;
  grid-template-columns: minmax(0, 1fr) var(--touch-target-min);
  place-items: center;
  gap: var(--space-3);
  min-height: 12rem;
  padding: var(--space-3);
  isolation: isolate;
  overflow: hidden;
  background: var(--color-surface-muted);
}

.map-preview__grid {
  position: absolute;
  inset: 0;
  z-index: -1;
  width: 100%;
  height: 100%;
  fill: none;
}

.map-preview__park {
  fill: var(--color-success-bg);
}

.map-preview__water {
  stroke: var(--color-info-bg);
  stroke-width: 32;
}

.map-preview__road {
  stroke: var(--color-surface-page);
  stroke-width: 5;
}

.map-preview__avenue {
  stroke: var(--color-surface-page);
  stroke-width: 10;
}

.map-preview__notice {
  display: grid;
  justify-items: center;
  gap: var(--space-2);
  max-width: 16rem;
  padding: var(--space-4);
  border-radius: var(--radius-well);
  background: var(--color-surface-page);
  color: var(--color-ink-700);
  text-align: center;
}

.map-preview__notice p {
  margin: 0;
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
}

.map-preview__notice > svg {
  color: var(--color-brand-text);
}

.map-preview__controls {
  align-self: end;
  display: grid;
  gap: var(--space-1);
}

.map-preview__controls .btn {
  width: var(--touch-target-min);
  padding: 0;
}

.map-preview__controls svg {
  width: 1.25rem;
  fill: none;
  stroke: currentColor;
  stroke-width: 2;
  stroke-linecap: round;
}

.map-panel__summary {
  min-height: 0;
  padding: var(--space-4);
  border-top: 1px solid var(--color-border-subtle);
  overflow-y: auto;
}

.map-panel__header,
.map-panel__summary li {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-3);
}

.map-panel__header h2 {
  margin: 0;
  color: var(--color-ink-900);
  font-size: var(--text-md);
}

.map-panel__summary ul,
.map-panel__summary p {
  margin: var(--space-2) 0 0;
  padding: 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.map-panel__summary li {
  padding-block: var(--space-2);
  border-bottom: 1px solid var(--color-border-subtle);
}

.map-panel__summary li:last-child {
  border-bottom: 0;
}

.map-panel__summary li > :first-child {
  overflow-wrap: anywhere;
}

.map-panel__summary li > :last-child {
  flex: none;
}

@media (min-width: 1280px) {
  .map-panel__toggle {
    display: none;
  }

  .map-panel__content {
    display: flex;
    flex-direction: column;
    height: calc(100vh - 88px);
  }

  .map-preview {
    flex: 1;
  }
}
</style>
