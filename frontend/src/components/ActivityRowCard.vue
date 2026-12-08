<script setup lang="ts">
import { computed } from 'vue'
import { RouterLink } from 'vue-router'
import type { PublicActivityListItemResponse } from '../types/api'
import { formatDateTime } from '../utils/format'
import ActivityCover from './ActivityCover.vue'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{ activity: PublicActivityListItemResponse }>()

const location = computed(() => {
  const { city, district, venueName } = props.activity
  const area = [city, district].filter(Boolean).join(' ')
  return [area, venueName].filter(Boolean).join(' · ')
})

const startingSoon = computed(() => {
  if (!props.activity.nextSessionStartTime) return false
  const diff = new Date(props.activity.nextSessionStartTime).getTime() - Date.now()
  return diff > 0 && diff <= 72 * 60 * 60 * 1000
})
</script>

<template>
  <article class="eb-row-card">
    <div class="eb-row-card__media">
      <ActivityCover
        :cover-url="activity.coverUrl ?? undefined"
        :category-name="activity.categoryName"
        :title="activity.title"
        ratio="2/1"
      />
    </div>

    <div class="eb-row-card__body">
      <div class="eb-row-card__top">
        <span v-if="activity.hasHotSession" class="badge badge--hot">热门</span>
        <span v-else-if="startingSoon" class="badge badge--peach">即将开始</span>
        <span v-else class="badge badge--neutral">{{ activity.categoryName }}</span>
      </div>

      <h3 class="eb-row-card__title">
        <RouterLink class="eb-row-card__link" :to="'/activities/' + activity.id">
          {{ activity.title }}
        </RouterLink>
      </h3>

      <p class="eb-row-card__time">
        {{ activity.nextSessionStartTime ? formatDateTime(activity.nextSessionStartTime) : '待公布场次' }}
      </p>
      <p class="eb-row-card__venue" :title="activity.address">{{ location }}</p>

      <div class="eb-row-card__bottom">
        <span class="eb-row-card__meta">在线预约</span>
        <div class="eb-row-card__actions">
          <button
            class="eb-row-action"
            type="button"
            disabled
            aria-disabled="true"
            aria-label="分享活动，暂未开放"
            title="分享功能暂未开放"
          >
            <IconGlyph name="share" :size="16" />
          </button>
          <button
            class="eb-row-action"
            type="button"
            disabled
            aria-disabled="true"
            aria-label="收藏活动，暂未开放"
            title="收藏功能暂未开放"
          >
            <IconGlyph name="heart" :size="16" />
          </button>
        </div>
      </div>
    </div>
  </article>
</template>

<style scoped>
.eb-row-card {
  position: relative;
  display: flex;
  align-items: flex-start;
  gap: 20px;
  padding: 16px;
  border-radius: var(--radius-card);
  background: var(--color-surface-card);
  transition: box-shadow var(--duration-normal) var(--ease-standard);
}
.eb-row-card:hover {
  box-shadow: var(--shadow-md);
}
.eb-row-card__media {
  flex: none;
  width: 220px;
  overflow: hidden;
  border-radius: var(--radius-media);
  background: var(--color-surface-dark);
}
.eb-row-card:hover :deep(.activity-cover img) {
  transform: scale(1.03);
}
.eb-row-card__body {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.eb-row-card__top {
  margin-bottom: 2px;
}
.eb-row-card__title {
  margin: 0;
  color: var(--color-ink-800);
  font-family: var(--font-sans);
  font-size: var(--text-md);
  font-weight: var(--weight-semibold);
  line-height: 1.38;
  display: -webkit-box;
  overflow: hidden;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}
.eb-row-card__link {
  color: inherit;
  text-decoration: none;
}
.eb-row-card__link::after {
  content: '';
  position: absolute;
  inset: 0;
  z-index: 1;
}
.eb-row-card:hover .eb-row-card__link {
  text-decoration: underline;
  text-underline-offset: 2px;
}
.eb-row-card__time {
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  font-variant-numeric: tabular-nums;
  line-height: 1.4;
}
.eb-row-card__venue {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-regular);
  line-height: 1.4;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.eb-row-card__bottom {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  margin-top: 4px;
  min-height: 36px;
}
.eb-row-card__meta {
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
}
.eb-row-card__actions {
  position: relative;
  z-index: 2;
  display: flex;
  gap: 6px;
}
.eb-row-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  padding: 0;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-pill);
  background: var(--color-surface-page);
  color: var(--color-ink-800);
}
@media (hover: hover) {
  .eb-row-card__actions {
    opacity: 0;
    transition: opacity var(--duration-fast);
  }
  .eb-row-card:hover .eb-row-card__actions,
  .eb-row-card:focus-within .eb-row-card__actions {
    opacity: 1;
  }
}

@media (max-width: 640px) {
  .eb-row-card {
    flex-direction: column;
    gap: 12px;
    padding: 12px 0;
    border-radius: 0;
    border-bottom: 1px solid var(--color-border-subtle);
  }
  .eb-row-card:hover { box-shadow: none; }
  .eb-row-card__media { width: 100%; }
}
</style>
