<script setup lang="ts">
import { computed } from 'vue'
import type { PublicActivityListItemResponse } from '../types/api'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{ activities: PublicActivityListItemResponse[] }>()

const areaCounts = computed(() => {
  const counts = new Map<string, number>()
  for (const item of props.activities) {
    const label = [item.city, item.district].filter(Boolean).join(' · ') || item.venueName
    counts.set(label, (counts.get(label) ?? 0) + 1)
  }
  return [...counts.entries()].sort((a, b) => b[1] - a[1]).slice(0, 5)
})
</script>

<template>
  <div class="eb-map" aria-label="地图视图占位">
    <svg class="eb-map__art" viewBox="0 0 360 720" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
      <rect width="360" height="720" fill="#EDECF1" />
      <polygon points="-20,380 210,490 380,620 380,654 195,522 -20,412" fill="#B9CEFF" />
      <polygon points="150,410 232,452 195,525 112,482" fill="#CEE4D4" />
      <polygon points="82,535 162,576 125,650 45,608" fill="#CEE4D4" />
      <polygon points="-10,120 96,174 58,248 -10,214" fill="#FBE8E4" />
      <polygon points="240,86 355,144 316,220 202,162" fill="#CEE4D4" />
      <g stroke="#FFFFFF" stroke-linecap="round">
        <line x1="-20" y1="60" x2="380" y2="260" stroke-width="10" />
        <line x1="-20" y1="190" x2="380" y2="390" stroke-width="8" />
        <line x1="-20" y1="320" x2="380" y2="520" stroke-width="9" />
        <line x1="-20" y1="470" x2="380" y2="670" stroke-width="8" />
        <line x1="120" y1="-20" x2="-40" y2="300" stroke-width="9" />
        <line x1="250" y1="-20" x2="30" y2="420" stroke-width="10" />
        <line x1="360" y1="40" x2="100" y2="560" stroke-width="9" />
        <line x1="390" y1="210" x2="170" y2="660" stroke-width="8" />
        <line x1="390" y1="390" x2="240" y2="710" stroke-width="7" />
        <line x1="-20" y1="125" x2="380" y2="325" stroke-width="4" />
        <line x1="-20" y1="255" x2="380" y2="455" stroke-width="4" />
        <line x1="-20" y1="540" x2="380" y2="740" stroke-width="4" />
        <line x1="185" y1="-20" x2="-15" y2="380" stroke-width="4" />
        <line x1="315" y1="-20" x2="70" y2="470" stroke-width="4" />
      </g>
    </svg>

    <div class="eb-map__center">
      <button
        class="eb-map__btn"
        type="button"
        disabled
        aria-disabled="true"
        title="互动地图视图暂未开放"
      >
        <IconGlyph name="map" :size="17" />
        <span>查看地图</span>
      </button>
    </div>

    <div class="eb-map__sheet">
      <p class="eb-map__status">地图找活动功能暂未开放</p>
      <div class="map-panel__summary">
        <template v-if="areaCounts.length">
          <p class="eb-map__summary-title">已加载活动场馆分布</p>
          <ul>
            <li v-for="[area, count] in areaCounts" :key="area">
              <span>{{ area }}</span>
              <strong>{{ count }} 场</strong>
            </li>
          </ul>
        </template>
        <p v-else class="eb-map__empty">筛选结果加载后将展示场馆所在城区分布。</p>
      </div>
    </div>
  </div>
</template>

<style scoped>
.eb-map {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  min-height: 480px;
  height: calc(100vh - var(--shell-header-height) - var(--space-8));
  max-height: 760px;
  overflow: hidden;
  border-radius: 12px;
  background: var(--color-surface-map);
  border: 1px solid var(--color-border-subtle);
}
.eb-map__art {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
}
.eb-map__center {
  position: relative;
  z-index: 1;
  display: grid;
  place-items: center;
  flex: 1;
  padding: var(--space-4);
}
.eb-map__btn {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  min-height: 44px;
  padding: 0 1.25rem;
  border: 1px solid var(--color-border-default);
  border-radius: 8px;
  background: var(--color-surface-page);
  color: var(--color-ink-900);
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
  box-shadow: var(--shadow-md);
}
.eb-map__btn:disabled {
  opacity: 0.92;
  color: var(--color-ink-500);
  cursor: not-allowed;
}
.eb-map__sheet {
  position: relative;
  z-index: 1;
  margin: var(--space-3);
  padding: var(--space-3) var(--space-4);
  border: 1px solid var(--color-border-subtle);
  border-radius: 12px;
  background: var(--color-surface-page);
  box-shadow: var(--shadow-sm);
}
.eb-map__status {
  margin-bottom: var(--space-2);
  color: var(--color-ink-500);
  font-size: var(--text-badge);
  font-weight: var(--weight-semibold);
  line-height: 1.45;
  text-wrap: balance;
}
.eb-map__summary-title {
  margin-bottom: var(--space-2);
  color: var(--color-ink-900);
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
}
.map-panel__summary ul {
  display: grid;
  gap: 0.35rem;
  margin: 0;
  padding: 0;
  list-style: none;
  font-size: var(--text-sm);
}
.map-panel__summary li {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  color: var(--color-ink-700);
}
.map-panel__summary strong {
  color: var(--color-ink-900);
  font-weight: var(--weight-bold);
}
.eb-map__empty {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
</style>
