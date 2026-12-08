<script setup lang="ts">
import { computed, ref } from 'vue'
import type { ActivityCategoryResponse, ActivityQuery, VenueResponse } from '../types/api'
import { datePresetRange } from '../utils/format'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{
  filters: ActivityQuery
  categories: ActivityCategoryResponse[]
  venues: VenueResponse[]
  hideHeading?: boolean
}>()
const emit = defineEmits<{
  change: [filters: Partial<ActivityQuery>]
  clear: []
}>()

const collator = new Intl.Collator('zh-CN')
const showAllCategories = ref(false)
const customDateOpen = ref(false)

const categoriesByOrder = computed(() =>
  [...props.categories].sort((a, b) => a.sortOrder - b.sortOrder),
)
const visibleCategories = computed(() =>
  showAllCategories.value ? categoriesByOrder.value : categoriesByOrder.value.slice(0, 5),
)
const hasMoreCategories = computed(() => categoriesByOrder.value.length > 5)

const cities = computed(() =>
  [...new Set(props.venues.map((v) => v.city).filter(Boolean))].sort(collator.compare),
)
const districts = computed(() => {
  if (!props.filters.city) return []
  return [
    ...new Set(
      props.venues
        .filter((v) => v.city === props.filters.city)
        .map((v) => v.district)
        .filter(Boolean),
    ),
  ].sort(collator.compare)
})

const datePresets = [
  { id: 'all', label: '全部日期' },
  { id: 'today', label: '今天' },
  { id: 'tomorrow', label: '明天' },
  { id: 'weekend', label: '本周末' },
] as const
type DatePreset = (typeof datePresets)[number]['id']

function datesFor(preset: DatePreset) {
  return preset === 'all' ? { beginDate: undefined, endDate: undefined } : datePresetRange(preset)
}

const selectedDateMode = computed<'all' | 'today' | 'tomorrow' | 'weekend' | 'custom'>(() => {
  const hit = datePresets.find(({ id }) => {
    const { beginDate, endDate } = datesFor(id)
    return props.filters.beginDate === beginDate && props.filters.endDate === endDate
  })
  if (hit && !(hit.id === 'all' && customDateOpen.value)) return hit.id
  return 'custom'
})

function chooseDate(mode: 'all' | 'today' | 'tomorrow' | 'weekend' | 'custom') {
  if (mode === 'custom') {
    customDateOpen.value = true
    return
  }
  customDateOpen.value = false
  emit('change', datesFor(mode))
}

function selectValue(event: Event) {
  return (event.target as HTMLSelectElement).value || undefined
}

function updateDate(field: 'beginDate' | 'endDate', event: Event) {
  const input = event.target as HTMLInputElement
  if (input.reportValidity()) emit('change', { [field]: input.value || undefined })
}

const hasActiveFilters = computed(() =>
  Boolean(
    props.filters.categoryId || props.filters.city || props.filters.district ||
    props.filters.beginDate || props.filters.endDate || props.filters.keyword ||
    props.filters.hotOnly,
  ),
)

function toggleHotOnly(event: Event) {
  const checked = (event.target as HTMLInputElement).checked
  emit('change', { hotOnly: checked ? true : undefined })
}

const unavailableGroups = [
  { name: '价格', type: 'radio' as const, options: ['免费', '付费'] },
  { name: '活动形式', type: 'checkbox' as const, options: ['仅看线上活动', '线下场馆活动'] },
  { name: '语言', type: 'checkbox' as const, options: ['中文', '其他语言'] },
]
</script>

<template>
  <div class="eb-filters">
    <div v-if="!hideHeading" class="eb-filters__head">
      <h2>筛选</h2>
      <button v-if="hasActiveFilters" class="eb-link-btn" type="button" @click="emit('clear')">清空全部</button>
    </div>

    <section class="eb-filter-section" aria-label="按分类筛选">
      <h3>分类</h3>
      <ul class="eb-cat-list">
        <li>
          <button
            type="button"
            class="eb-cat-item"
            :class="{ 'is-active': !filters.categoryId }"
            :aria-pressed="!filters.categoryId"
            @click="emit('change', { categoryId: undefined })"
          >
            <IconGlyph name="compass" :size="16" />
            <span>全部分类</span>
          </button>
        </li>
        <li v-for="category in visibleCategories" :key="category.id">
          <button
            type="button"
            class="eb-cat-item"
            :class="{ 'is-active': filters.categoryId === category.id }"
            :aria-pressed="filters.categoryId === category.id"
            @click="emit('change', { categoryId: category.id })"
          >
            <IconGlyph name="tag" :size="15" />
            <span>{{ category.name }}</span>
          </button>
        </li>
      </ul>
      <button
        v-if="hasMoreCategories"
        type="button"
        class="eb-link-btn eb-more-toggle"
        @click="showAllCategories = !showAllCategories"
      >
        {{ showAllCategories ? '收起分类' : '查看更多' }}
      </button>
    </section>

    <fieldset class="eb-filter-section">
      <legend>热度</legend>
      <label class="eb-choice">
        <input
          type="checkbox"
          name="hotOnly"
          :checked="Boolean(filters.hotOnly)"
          @change="toggleHotOnly"
        />
        <span>仅看热门活动</span>
      </label>
    </fieldset>

    <fieldset class="eb-filter-section">
      <legend>日期</legend>
      <div class="eb-radio-list">
        <label v-for="preset in datePresets" :key="preset.id" class="eb-choice">
          <input
            type="radio"
            name="datePreset"
            :value="preset.id"
            :checked="selectedDateMode === preset.id"
            @change="chooseDate(preset.id)"
          />
          <span>{{ preset.label }}</span>
        </label>
        <label class="eb-choice">
          <input
            type="radio"
            name="datePreset"
            value="custom"
            :checked="selectedDateMode === 'custom'"
            @change="chooseDate('custom')"
          />
          <span>自选日期…</span>
        </label>
      </div>

      <div v-if="selectedDateMode === 'custom'" class="eb-custom-dates">
        <label class="eb-field">
          <span>开始日期</span>
          <input
            type="date"
            name="beginDate"
            :value="filters.beginDate ?? ''"
            :max="filters.endDate"
            @change="updateDate('beginDate', $event)"
          />
        </label>
        <label class="eb-field">
          <span>结束日期</span>
          <input
            type="date"
            name="endDate"
            :value="filters.endDate ?? ''"
            :min="filters.beginDate"
            @change="updateDate('endDate', $event)"
          />
        </label>
      </div>
    </fieldset>

    <fieldset class="eb-filter-section">
      <legend>地点</legend>
      <div class="eb-select-stack">
        <label class="eb-field">
          <span>城市</span>
          <select
            name="city"
            :value="filters.city ?? ''"
            @change="emit('change', { city: selectValue($event), district: undefined })"
          >
            <option value="">全部城市</option>
            <option v-if="filters.city && !cities.includes(filters.city)" :value="filters.city">{{ filters.city }}</option>
            <option v-for="city in cities" :key="city" :value="city">{{ city }}</option>
          </select>
        </label>
        <label class="eb-field">
          <span>区县</span>
          <select
            name="district"
            :value="filters.district ?? ''"
            :disabled="!filters.city"
            @change="emit('change', { district: selectValue($event) })"
          >
            <option value="">{{ filters.city ? '全部区县' : '请先选择城市' }}</option>
            <option v-if="filters.district && !districts.includes(filters.district)" :value="filters.district">
              {{ filters.district }}
            </option>
            <option v-for="district in districts" :key="district" :value="district">{{ district }}</option>
          </select>
        </label>
      </div>
    </fieldset>

    <fieldset v-for="group in unavailableGroups" :key="group.name" class="eb-filter-section eb-filter-section--disabled">
      <legend>
        <span>{{ group.name }}</span>
        <span class="badge badge--neutral">暂未开放</span>
      </legend>
      <div class="eb-radio-list">
        <label v-for="option in group.options" :key="option" class="eb-choice eb-choice--disabled">
          <input :type="group.type" disabled aria-disabled="true" />
          <span>{{ option }}</span>
        </label>
      </div>
    </fieldset>
  </div>
</template>

<style scoped>
.eb-filters {
  display: grid;
  gap: var(--space-8);
}
.eb-filters__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-2);
}
.eb-filters__head h2 {
  font-family: var(--font-display);
  font-size: var(--text-xl);
  font-weight: var(--weight-bold);
  color: var(--color-ink-900);
  letter-spacing: var(--tracking-display);
}
.eb-link-btn {
  padding: 4px 2px;
  border: 0;
  background: transparent;
  color: var(--color-link);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
}
.eb-link-btn:hover { color: var(--color-link-hover); text-decoration: underline; }

.eb-filter-section {
  display: grid;
  gap: var(--space-2);
  margin: 0;
  padding: 0;
  border: 0;
}
.eb-filter-section h3,
.eb-filter-section legend {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  width: 100%;
  margin-bottom: var(--space-1);
  padding: 0;
  color: var(--color-ink-900);
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
}

.eb-cat-list {
  display: grid;
  gap: 2px;
  margin: 0;
  padding: 0;
  list-style: none;
}
.eb-cat-item {
  display: flex;
  align-items: center;
  gap: 0.65rem;
  width: 100%;
  min-height: 38px;
  padding: 0.4rem 0.75rem;
  border: 0;
  border-radius: 10px;
  background: transparent;
  color: var(--color-link);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
  text-align: left;
  transition: background-color var(--duration-fast);
}
.eb-cat-item:hover { background: var(--color-surface-subtle); text-decoration: underline; }
.eb-cat-item.is-active {
  background: var(--color-brand-subtle);
  color: var(--color-brand-text);
  font-weight: var(--weight-bold);
}
.eb-more-toggle { justify-self: start; margin-top: 2px; }

.eb-radio-list { display: grid; gap: 2px; }
.eb-choice {
  display: flex;
  align-items: center;
  gap: 0.65rem;
  min-height: 38px;
  color: var(--color-ink-700);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
  cursor: pointer;
}
.eb-choice input {
  width: 18px;
  height: 18px;
  margin: 0;
  accent-color: var(--color-link);
}
.eb-choice--disabled {
  color: var(--color-ink-500);
  cursor: not-allowed;
}
.eb-choice--disabled span { opacity: var(--opacity-disabled); }

.eb-custom-dates,
.eb-select-stack {
  display: grid;
  gap: var(--space-3);
  margin-top: var(--space-1);
}
.eb-field {
  display: grid;
  gap: 4px;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.eb-field select,
.eb-field input {
  width: 100%;
  min-width: 0;
  min-height: 40px;
  border-color: var(--color-border-default);
}
</style>
