<script setup lang="ts">
import { computed } from 'vue'
import { RouterLink } from 'vue-router'
import type { PublicActivityListItemResponse } from '../types/api'
import { formatDateTime } from '../utils/format'
import ActivityCover from './ActivityCover.vue'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{ activity: PublicActivityListItemResponse }>()

const location = computed(() => {
  const { venueName, city, district } = props.activity
  return [venueName, [city, district].filter(Boolean).join(' ')].filter(Boolean).join(' · ')
})

const startingSoon = computed(() => {
  if (!props.activity.nextSessionStartTime) return false
  const diff = new Date(props.activity.nextSessionStartTime).getTime() - Date.now()
  return diff > 0 && diff <= 72 * 60 * 60 * 1000
})
</script>

<template>
  <article class="eb-card">
    <div class="eb-card__media">
      <ActivityCover
        :cover-url="activity.coverUrl ?? undefined"
        :category-name="activity.categoryName"
        :title="activity.title"
        ratio="2/1"
      />
      <div class="eb-card__actions">
        <button
          class="eb-icon-circle"
          type="button"
          disabled
          aria-disabled="true"
          aria-label="分享活动，暂未开放"
          title="分享功能暂未开放"
        >
          <IconGlyph name="share" :size="16" />
        </button>
        <button
          class="eb-icon-circle"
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

    <div class="eb-card__body">
      <div class="eb-card__pill-row">
        <span v-if="activity.hasHotSession" class="badge badge--hot">热门</span>
        <span v-else-if="startingSoon" class="badge badge--peach">即将开始</span>
        <span v-else class="badge badge--mint">{{ activity.categoryName }}</span>
      </div>
      <h3 class="eb-card__title">
        <RouterLink class="eb-card__link" :to="'/activities/' + activity.id">
          {{ activity.title }}
        </RouterLink>
      </h3>
      <p class="eb-card__time">
        {{ activity.nextSessionStartTime ? formatDateTime(activity.nextSessionStartTime) : '待公布场次' }}
      </p>
      <p class="eb-card__venue" :title="activity.address">{{ location }}</p>
      <p class="eb-card__meta">在线预约</p>
    </div>
  </article>
</template>

<style scoped>
.eb-card {
  position: relative;
  display: flex;
  flex-direction: column;
  height: 100%;
  min-width: 0;
  border-radius: 12px;
  background: var(--color-surface-card);
}
.eb-card__media {
  position: relative;
  overflow: hidden;
  border-radius: var(--radius-media);
  background: var(--color-surface-dark);
}
.eb-card:hover :deep(.activity-cover img) {
  transform: scale(1.03);
}
.eb-card__actions {
  position: absolute;
  right: 8px;
  bottom: 8px;
  z-index: 2;
  display: flex;
  gap: 6px;
}
.eb-icon-circle {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  padding: 0;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-pill);
  background: var(--color-surface-page);
  color: var(--color-ink-800);
  box-shadow: var(--shadow-sm);
  transition: opacity var(--duration-fast);
}
@media (hover: hover) {
  .eb-card__actions {
    opacity: 0;
    transition: opacity var(--duration-fast);
  }
  .eb-card:hover .eb-card__actions,
  .eb-card:focus-within .eb-card__actions {
    opacity: 1;
  }
}

.eb-card__body {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
  padding: 12px 4px 6px;
}
.eb-card__pill-row {
  min-height: 22px;
  margin-bottom: 2px;
}
.eb-card__title {
  margin: 0;
  font-family: var(--font-sans);
  font-size: var(--text-md);
  font-weight: var(--weight-semibold);
  line-height: 1.38;
  color: var(--color-ink-800);
  display: -webkit-box;
  height: calc(1.38em * 2);
  overflow: hidden;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}
.eb-card__link {
  color: inherit;
  text-decoration: none;
}
.eb-card__link::after {
  content: '';
  position: absolute;
  inset: 0;
  z-index: 1;
}
.eb-card:hover .eb-card__link {
  text-decoration: underline;
  text-underline-offset: 2px;
}
.eb-card__time {
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  font-variant-numeric: tabular-nums;
  line-height: 1.4;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.eb-card__venue {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-regular);
  line-height: 1.4;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.eb-card__meta {
  margin-top: auto;
  padding-top: 2px;
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
}
</style>
