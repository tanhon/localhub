<script setup lang="ts">
import { computed } from 'vue'
import type { PublicActivityListItemResponse } from '../types/api'
import { formatDateTime } from '../utils/format'
import ActivityCover from './ActivityCover.vue'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{ activity: PublicActivityListItemResponse }>()

const location = computed(() => {
  const { venueName, city, district } = props.activity
  return [venueName, [city, district].filter(Boolean).join(' ')].filter(Boolean).join(' · ')
})
</script>

<template>
  <article class="activity-card">
    <div class="activity-card__media">
      <ActivityCover :cover-url="activity.coverUrl ?? undefined" :category-name="activity.categoryName" />
      <div class="activity-card__tools">
        <button class="btn btn--ghost" type="button" disabled aria-disabled="true" aria-label="收藏活动，暂未开放" title="暂未开放">
          <IconGlyph name="heart" />
        </button>
        <button class="btn btn--ghost" type="button" disabled aria-disabled="true" aria-label="分享活动，暂未开放" title="暂未开放">
          <IconGlyph name="share" />
        </button>
      </div>
    </div>
    <div class="activity-card__body">
      <div class="activity-card__category">
        <span class="badge badge--neutral">{{ activity.categoryName }}</span>
      </div>
      <h3 class="activity-card__title">{{ activity.title }}</h3>
      <p class="activity-card__time">
        <IconGlyph name="calendar" />
        <span>{{ activity.nextSessionStartTime ? formatDateTime(activity.nextSessionStartTime) : '待公布场次' }}</span>
      </p>
      <p class="activity-card__location" :title="activity.address">
        <IconGlyph name="pin" />
        <span>{{ location }}</span>
      </p>
      <footer class="activity-card__footer">
        <span>名额预约制</span>
        <RouterLink :to="'/activities/' + activity.id" :aria-label="'查看场次 · ' + activity.title">查看场次 →</RouterLink>
      </footer>
    </div>
  </article>
</template>

<style scoped>
.activity-card {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-width: 0;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-card);
  transition: box-shadow var(--duration-normal) var(--ease-standard);
}

.activity-card:hover {
  box-shadow: var(--shadow-md);
}

.activity-card__media {
  position: relative;
  aspect-ratio: 16 / 9;
  overflow: hidden;
  border-radius: calc(var(--radius-card) - 1px) calc(var(--radius-card) - 1px) 0 0;
  background: var(--color-surface-dark);
}

.activity-card__media > :first-child {
  height: 100%;
}

.activity-card__tools {
  position: absolute;
  inset: var(--space-2) var(--space-2) auto auto;
  display: flex;
  gap: var(--space-1);
}

.activity-card__tools .btn {
  width: var(--touch-target-min);
  min-height: var(--touch-target-min);
  padding: 0;
  background: var(--color-surface-page);
  color: var(--color-ink-900);
}

.activity-card__body {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: var(--space-2);
  min-width: 0;
  padding: var(--space-4);
}

.activity-card__category {
  min-height: 1.5rem;
}

.activity-card__category .badge {
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  vertical-align: top;
  white-space: nowrap;
  color: var(--color-ink-700);
}

.activity-card__title {
  display: -webkit-box;
  min-height: calc(1.35em * 2);
  max-height: calc(1.35em * 2);
  margin: 0;
  overflow: hidden;
  color: var(--color-ink-900);
  font-size: var(--text-md);
  font-weight: var(--weight-bold);
  line-height: 1.35;
  overflow-wrap: anywhere;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

.activity-card__time,
.activity-card__location {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  min-width: 0;
  margin: 0;
  font-size: var(--text-sm);
}

.activity-card__time {
  color: var(--color-brand-text);
  font-weight: var(--weight-semibold);
}

.activity-card__location {
  color: var(--color-ink-500);
  font-weight: var(--weight-medium);
}

.activity-card__time svg,
.activity-card__location svg {
  flex: none;
  width: 1rem;
  height: 1rem;
}

.activity-card__time span,
.activity-card__location span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.activity-card__footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  min-height: var(--touch-target-min);
  margin-top: auto;
  border-top: 1px solid var(--color-border-subtle);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.activity-card__footer a {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-target-min);
  color: var(--color-link);
  font-weight: var(--weight-bold);
  text-decoration: none;
}

.activity-card__footer a:hover {
  text-decoration: underline;
}
</style>
