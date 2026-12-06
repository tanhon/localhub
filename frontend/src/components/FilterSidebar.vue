<script setup lang="ts">
import { computed } from 'vue'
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
const categoriesByOrder = computed(() =>
  [...props.categories].sort((left, right) => left.sortOrder - right.sortOrder),
)
const cities = computed(() =>
  [...new Set(props.venues.map((venue) => venue.city).filter(Boolean))].sort(collator.compare),
)
const districts = computed(() => {
  if (!props.filters.city) return []
  return [
    ...new Set(
      props.venues
        .filter((venue) => venue.city === props.filters.city)
        .map((venue) => venue.district)
        .filter(Boolean),
    ),
  ].sort(collator.compare)
})

const datePresets = [
  { id: 'all', label: '全部' },
  { id: 'today', label: '今天' },
  { id: 'tomorrow', label: '明天' },
  { id: 'weekend', label: '本周末' },
] as const
type DatePreset = (typeof datePresets)[number]['id']

function datesFor(preset: DatePreset) {
  return preset === 'all' ? { beginDate: undefined, endDate: undefined } : datePresetRange(preset)
}

const selectedPreset = computed(() =>
  datePresets.find(({ id }) => {
    const { beginDate, endDate } = datesFor(id)
    return props.filters.beginDate === beginDate && props.filters.endDate === endDate
  })?.id,
)

function selectValue(event: Event) {
  return (event.target as HTMLSelectElement).value || undefined
}

function updateCategory(event: Event) {
  const value = selectValue(event)
  emit('change', { categoryId: value ? Number(value) : undefined })
}

function updateDate(field: 'beginDate' | 'endDate', event: Event) {
  const input = event.target as HTMLInputElement
  if (input.reportValidity()) emit('change', { [field]: input.value || undefined })
}

const unavailableGroups = [
  { name: '价格', options: ['免费', '付费'] },
  { name: '活动形式', options: ['线上', '线下'] },
  { name: '语言', options: ['中文', '其他语言'] },
]
</script>

<template>
  <div class="filter-panel">
    <div v-if="!hideHeading" class="filter-panel__heading">
      <h2><IconGlyph name="filter" />筛选条件</h2>
      <button class="btn btn--ghost filter-panel__reset" type="button" @click="emit('clear')">清空</button>
    </div>

    <div class="filter-group">
      <label class="filter-field">
        分类
        <select name="categoryId" :value="filters.categoryId ?? ''" @change="updateCategory">
          <option value="">全部分类</option>
          <option
            v-if="filters.categoryId && !categoriesByOrder.some(({ id }) => id === filters.categoryId)"
            :value="filters.categoryId"
          >分类 #{{ filters.categoryId }}</option>
          <option v-for="category in categoriesByOrder" :key="category.id" :value="category.id">
            {{ category.name }}
          </option>
        </select>
      </label>
    </div>

    <fieldset class="filter-group">
      <legend>地点</legend>
      <label class="filter-field">
        城市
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
      <label class="filter-field">
        区县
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
    </fieldset>

    <fieldset class="filter-group">
      <legend>日期</legend>
      <div class="date-presets">
        <button
          v-for="preset in datePresets"
          :key="preset.id"
          class="btn btn--secondary"
          type="button"
          :aria-pressed="selectedPreset === preset.id"
          @click="emit('change', datesFor(preset.id))"
        >{{ preset.label }}</button>
      </div>
      <label class="filter-field">
        开始日期
        <input
          type="date"
          name="beginDate"
          :value="filters.beginDate ?? ''"
          :max="filters.endDate"
          @change="updateDate('beginDate', $event)"
        />
      </label>
      <label class="filter-field">
        结束日期
        <input
          type="date"
          name="endDate"
          :value="filters.endDate ?? ''"
          :min="filters.beginDate"
          @change="updateDate('endDate', $event)"
        />
      </label>
    </fieldset>

    <fieldset v-for="group in unavailableGroups" :key="group.name" class="filter-group filter-group--unavailable">
      <legend>{{ group.name }} <span class="badge badge--neutral">暂未开放</span></legend>
      <div class="unavailable-options">
        <label v-for="option in group.options" :key="option">
          <input type="checkbox" disabled aria-disabled="true" />
          <span>{{ option }}</span>
        </label>
      </div>
    </fieldset>
  </div>
</template>

<style scoped>
.filter-panel {
  padding: var(--space-3) var(--space-4);
}

.filter-panel__heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}

.filter-panel__heading h2 {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin: 0;
  color: var(--color-ink-900);
  font-size: var(--text-md);
}

.filter-panel__reset {
  color: var(--color-link);
}

.filter-group {
  display: grid;
  gap: var(--space-2);
  min-inline-size: 0;
  margin: 0;
  padding: var(--space-2) 0 var(--space-4);
  border: 0;
}

.filter-group legend {
  width: 100%;
  padding: var(--space-3) 0 0;
  border-top: 1px solid var(--color-border-subtle);
  color: var(--color-ink-900);
  font-weight: var(--weight-semibold);
}

.filter-field {
  display: grid;
  gap: var(--space-1);
  color: var(--color-ink-700);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.filter-field select,
.filter-field input {
  width: 100%;
  min-width: 0;
}

.date-presets {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-2);
  margin-bottom: var(--space-1);
}

.date-presets .btn {
  padding-inline: var(--space-1);
  border-radius: var(--radius-pill);
  white-space: nowrap;
}

.date-presets .btn[aria-pressed="true"] {
  border-color: var(--color-brand-text);
  background: var(--color-brand-subtle);
  color: var(--color-brand-text);
}

.filter-group--unavailable legend .badge {
  margin-inline-start: var(--space-1);
}

.unavailable-options {
  display: flex;
  flex-wrap: wrap;
  gap: 0 var(--space-3);
}

.unavailable-options label {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
  min-height: var(--touch-target-min);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
  cursor: not-allowed;
}

.unavailable-options label span {
  opacity: var(--opacity-disabled);
}
</style>
