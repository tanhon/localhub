<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter, type LocationQueryValue } from 'vue-router'
import { listActivities, listCategories, listVenues } from '../api/activities'
import { errorMessage } from '../api/client'
import ActivityCard from '../components/ActivityCard.vue'
import CategoryBar from '../components/CategoryBar.vue'
import FilterSidebar from '../components/FilterSidebar.vue'
import IconGlyph from '../components/IconGlyph.vue'
import MapPlaceholderPanel from '../components/MapPlaceholderPanel.vue'
import PaginationBar from '../components/PaginationBar.vue'
import type {
  ActivityCategoryResponse,
  ActivityQuery,
  PageResponse,
  PublicActivityListItemResponse,
  VenueResponse,
} from '../types/api'

const route = useRoute()
const router = useRouter()
const categories = ref<ActivityCategoryResponse[]>([])
const venues = ref<VenueResponse[]>([])
const page = ref<PageResponse<PublicActivityListItemResponse>>()
const loading = ref(true)
const error = ref('')
const retryCount = ref(0)
const referenceError = ref(false)
const referencesLoading = ref(false)
const drawerOpen = ref(false)
const drawer = ref<HTMLDialogElement>()

function asText(value: LocationQueryValue | LocationQueryValue[] | undefined) {
  return typeof value === 'string' ? value.trim() || undefined : undefined
}

function asPositiveInt(value: LocationQueryValue | LocationQueryValue[] | undefined, max = Number.MAX_SAFE_INTEGER) {
  const digits = asText(value)
  if (!digits || !/^\d+$/.test(digits)) return undefined
  const number = Number(digits)
  return number > 0 && number <= max ? number : undefined
}

const filters = computed<ActivityQuery>(() => ({
  keyword: asText(route.query.keyword),
  categoryId: asPositiveInt(route.query.categoryId),
  city: asText(route.query.city),
  district: asText(route.query.district),
  beginDate: asText(route.query.beginDate),
  endDate: asText(route.query.endDate),
  pageNum: asPositiveInt(route.query.pageNum, 2_147_483_647) ?? 1,
}))
const activities = computed(() => page.value?.records ?? [])
const categoryName = computed(() =>
  categories.value.find(({ id }) => id === filters.value.categoryId)?.name,
)
const heading = computed(() => {
  const scope = [filters.value.city, categoryName.value].filter(Boolean).join(' · ')
  return scope ? scope + '活动' : '全部活动'
})

const activeFilters = computed(() => {
  const { keyword, categoryId, city, district, beginDate, endDate } = filters.value
  const chips: { key: string; label: string; clear: Partial<ActivityQuery> }[] = []
  if (keyword) chips.push({ key: 'keyword', label: '关键词 · ' + keyword, clear: { keyword: undefined } })
  if (categoryId) chips.push({
    key: 'categoryId',
    label: categoryName.value ?? '分类 #' + categoryId,
    clear: { categoryId: undefined },
  })
  if (city) chips.push({ key: 'city', label: city, clear: { city: undefined, district: undefined } })
  if (district) chips.push({ key: 'district', label: district, clear: { district: undefined } })
  if (beginDate || endDate) {
    const label = beginDate && endDate
      ? (beginDate === endDate ? beginDate : beginDate + ' 至 ' + endDate)
      : (beginDate ? beginDate + ' 起' : '截至 ' + endDate)
    chips.push({ key: 'date', label, clear: { beginDate: undefined, endDate: undefined } })
  }
  return chips
})

function changeFilters(change: Partial<ActivityQuery>) {
  const next = { ...filters.value, pageNum: 1, ...change }
  return router.push({
    path: '/',
    query: {
      keyword: next.keyword,
      categoryId: next.categoryId,
      city: next.city,
      district: next.district,
      beginDate: next.beginDate,
      endDate: next.endDate,
      pageNum: next.pageNum && next.pageNum > 1 ? next.pageNum : undefined,
    },
  })
}

function clearFilters() {
  return router.push({ path: '/', query: {} })
}

async function loadReferenceData() {
  referencesLoading.value = true
  const [categoryResult, venueResult] = await Promise.allSettled([listCategories(), listVenues()])
  if (categoryResult.status === 'fulfilled') categories.value = categoryResult.value
  if (venueResult.status === 'fulfilled') venues.value = venueResult.value
  referenceError.value = categoryResult.status === 'rejected' || venueResult.status === 'rejected'
  referencesLoading.value = false
}

watch([filters, retryCount], async ([query], _previous, onCleanup) => {
  const request = new AbortController()
  onCleanup(() => request.abort())
  loading.value = true
  error.value = ''
  page.value = undefined
  try {
    const loadedPage = await listActivities({ ...query, pageSize: 12 }, request.signal)
    if (!request.signal.aborted) page.value = loadedPage
  } catch (cause) {
    if (!request.signal.aborted) {
      error.value = errorMessage(cause, '暂时无法加载活动，请重试。')
    }
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}, { immediate: true })

onMounted(loadReferenceData)

async function openDrawer() {
  drawerOpen.value = true
  await nextTick()
  drawer.value?.showModal()
}
</script>

<template>
  <div class="discover">
    <CategoryBar :categories="categories" :selected="filters.categoryId" @select="changeFilters({ categoryId: $event })" />

    <div class="discover__container">
      <div v-if="referenceError" class="notice notice--warning discover__reference-error" role="status">
        <span>部分筛选项加载失败，请重试。</span>
        <button class="btn btn--secondary" type="button" :disabled="referencesLoading" @click="loadReferenceData">
          {{ referencesLoading ? '正在加载' : '重新加载筛选项' }}
        </button>
      </div>

      <div class="discover__layout">
        <aside class="discover__filters" aria-label="筛选活动">
          <FilterSidebar
            :filters="filters"
            :categories="categories"
            :venues="venues"
            @change="changeFilters"
            @clear="clearFilters"
          />
        </aside>

        <aside class="discover__map">
          <MapPlaceholderPanel :activities="activities" />
        </aside>

        <section class="discover__results" aria-labelledby="discover-title">
          <nav class="discover__breadcrumbs" aria-label="当前位置">
            <RouterLink to="/">发现活动</RouterLink>
            <IconGlyph name="chevron" />
            <span aria-current="page">{{ heading }}</span>
          </nav>
          <h1 id="discover-title">{{ heading }}</h1>

          <ul v-if="activeFilters.length" class="active-filters" aria-label="已选筛选条件">
            <li v-for="chip in activeFilters" :key="chip.key">
              <button type="button" :aria-label="'移除筛选 · ' + chip.label" @click="changeFilters(chip.clear)">
                <span>{{ chip.label }}</span>
                <IconGlyph name="close" />
              </button>
            </li>
          </ul>

          <div class="discover__toolbar">
            <button class="btn btn--secondary discover__drawer-trigger" type="button" aria-haspopup="dialog" @click="openDrawer">
              <IconGlyph name="filter" /> 筛选
              <span v-if="activeFilters.length" class="badge badge--neutral">{{ activeFilters.length }}</span>
            </button>
            <p class="discover__count" aria-live="polite">
              {{ loading ? '活动加载中' : page ? '共 ' + page.total + ' 个活动' : '活动列表' }}
            </p>
            <label class="discover__sort">
              <span>排序</span>
              <select name="sort" value="next-session">
                <option value="next-session">按最近场次</option>
                <option value="popular" disabled aria-disabled="true">按热门（暂未开放）</option>
                <option value="price" disabled aria-disabled="true">按价格（暂未开放）</option>
              </select>
            </label>
          </div>

          <div :aria-busy="loading">
            <div v-if="loading" class="activity-grid" aria-hidden="true">
              <div v-for="index in 4" :key="index" class="activity-skeleton">
                <div class="skeleton activity-skeleton__media"></div>
                <div class="activity-skeleton__body">
                  <div class="skeleton activity-skeleton__badge"></div>
                  <div class="skeleton activity-skeleton__title"></div>
                  <div class="skeleton activity-skeleton__line"></div>
                  <div class="skeleton activity-skeleton__line"></div>
                  <div class="skeleton activity-skeleton__footer"></div>
                </div>
              </div>
            </div>
            <div v-else-if="error" class="notice notice--danger discover__feedback" role="alert">
              <p>活动列表加载失败。{{ error }}</p>
              <button class="btn btn--secondary" type="button" @click="retryCount++">重试</button>
            </div>
            <div v-else-if="!activities.length" class="discover__feedback discover__empty">
              <IconGlyph name="search" />
              <h2>没有找到活动</h2>
              <p>可以清空筛选条件，再看看其他活动。</p>
              <button class="btn btn--secondary" type="button" @click="clearFilters">清除全部筛选条件</button>
            </div>
            <template v-else>
              <div class="activity-grid">
                <ActivityCard v-for="activity in activities" :key="activity.id" :activity="activity" />
              </div>
              <div v-if="page && page.totalPages > 1" class="discover__pagination">
                <PaginationBar
                  :page="page.pageNum"
                  :total-pages="page.totalPages"
                  @change="changeFilters({ pageNum: $event })"
                />
              </div>
            </template>
          </div>
        </section>

      </div>
    </div>

    <dialog
      v-if="drawerOpen"
      ref="drawer"
      class="filter-drawer"
      aria-labelledby="filter-drawer-title"
      @close="drawerOpen = false"
    >
      <div class="filter-drawer__heading">
        <h2 id="filter-drawer-title">筛选活动</h2>
        <div class="filter-drawer__actions">
          <button class="btn btn--ghost" type="button" @click="clearFilters">清空</button>
          <button class="btn btn--ghost btn--icon" type="button" aria-label="关闭筛选" autofocus @click="drawer?.close()">
            <IconGlyph name="close" />
          </button>
        </div>
      </div>
      <FilterSidebar
        :filters="filters"
        :categories="categories"
        :venues="venues"
        hide-heading
        @change="changeFilters"
      />
      <div class="filter-drawer__footer">
        <button class="btn btn--primary" type="button" @click="drawer?.close()">查看结果</button>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.discover__container {
  max-width: var(--container-max-width);
  margin-inline: auto;
  padding: var(--space-5) clamp(var(--space-4), 3vw, var(--space-8)) var(--space-12);
}

.discover__layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  grid-template-areas: "map" "results";
  align-items: start;
  gap: var(--space-5);
}

.discover__filters {
  display: none;
  grid-area: filters;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-card);
}

.discover__results {
  grid-area: results;
  min-width: 0;
}

.discover__map {
  grid-area: map;
  min-width: 0;
}

.discover__breadcrumbs {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.discover__breadcrumbs a {
  display: inline-flex;
  flex: none;
  align-items: center;
  min-height: var(--touch-target-min);
}

.discover__breadcrumbs svg {
  flex: none;
  width: 0.9rem;
  height: 0.9rem;
}

.discover__results h1 {
  margin: 0 0 var(--space-4);
  color: var(--color-ink-900);
  font-size: clamp(2rem, 3.5vw, var(--text-3xl));
  line-height: var(--leading-tight);
  overflow-wrap: anywhere;
}

.active-filters {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  margin: 0 0 var(--space-4);
  padding: 0;
  list-style: none;
}

.active-filters li {
  min-width: 0;
}

.active-filters button {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  min-height: var(--touch-target-min);
  max-width: 100%;
  padding: var(--space-1) var(--space-3);
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-pill);
  background: var(--color-surface-subtle);
  color: var(--color-ink-700);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-align: left;
}

.active-filters button:hover {
  background: var(--color-surface-muted);
}

.active-filters button:active {
  transform: translateY(0.5px);
}

.active-filters button span {
  overflow-wrap: anywhere;
}

.active-filters button svg {
  flex: none;
  width: 1rem;
  height: 1rem;
}

.discover__toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2) var(--space-3);
  margin-bottom: var(--space-4);
}

.discover__count {
  margin: 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.discover__sort {
  display: flex;
  flex: none;
  align-items: center;
  gap: var(--space-2);
  margin-inline-start: auto;
  color: var(--color-ink-700);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.discover__sort select {
  width: auto;
  max-width: 11.5rem;
}

.discover__feedback {
  display: grid;
  justify-items: start;
  gap: var(--space-3);
  padding: var(--space-6);
  border-radius: var(--radius-card);
}

.discover__feedback p,
.discover__feedback h2 {
  margin: 0;
}

.discover__empty {
  justify-items: center;
  padding-block: var(--space-10);
  background: var(--color-surface-subtle);
  text-align: center;
}

.discover__empty > svg {
  color: var(--color-brand-text);
}

.discover__empty h2 {
  color: var(--color-ink-900);
  font-size: var(--text-lg);
}

.discover__empty p {
  color: var(--color-ink-500);
  font-weight: var(--weight-medium);
}

.discover__reference-error {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  margin-bottom: var(--space-4);
}

.activity-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-4);
}

.activity-skeleton {
  overflow: hidden;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
}

.activity-skeleton__media {
  aspect-ratio: 16 / 9;
}

.activity-skeleton__body {
  display: grid;
  gap: var(--space-2);
  padding: var(--space-4);
}

.activity-skeleton__badge {
  width: 32%;
  height: 1.5rem;
}

.activity-skeleton__title {
  width: 85%;
  height: calc(1.35 * 2 * var(--text-md));
}

.activity-skeleton__line {
  width: 58%;
  height: calc(var(--leading-normal) * var(--text-sm));
}

.activity-skeleton__footer {
  width: 100%;
  height: var(--touch-target-min);
}

.discover__pagination {
  margin-top: var(--space-6);
}

.filter-drawer {
  position: fixed;
  inset: 0 0 0 auto;
  width: min(25rem, 100%);
  max-width: 100%;
  max-height: 100%;
  height: 100%;
  margin: 0;
  padding: 0;
  border: 0;
  border-radius: var(--radius-modal) 0 0 var(--radius-modal);
  background: var(--color-surface-page);
}

.filter-drawer::backdrop {
  background: var(--color-surface-scrim);
}

.filter-drawer__heading,
.filter-drawer__footer {
  position: sticky;
  z-index: var(--z-base);
  padding: var(--space-2) var(--space-4);
  background: var(--color-surface-page);
}

.filter-drawer__heading {
  top: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  border-bottom: 1px solid var(--color-border-subtle);
}

.filter-drawer__heading h2 {
  margin: 0;
  color: var(--color-ink-900);
  font-size: var(--text-lg);
}

.filter-drawer__actions {
  display: flex;
  align-items: center;
  gap: var(--space-1);
}

.filter-drawer__footer {
  bottom: 0;
  border-top: 1px solid var(--color-border-subtle);
}

.filter-drawer__footer .btn {
  width: 100%;
}

@media (min-width: 620px) {
  .activity-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 619px) {
  .discover__toolbar {
    display: grid;
    grid-template-columns: auto minmax(0, 1fr);
  }

  .discover__count {
    grid-row: 2;
    grid-column: 1 / -1;
  }

  .discover__sort {
    min-width: 0;
  }

  .discover__sort select {
    max-width: min(11.5rem, calc(100vw - 12rem));
  }
}

@media (min-width: 960px) {
  .discover__layout {
    grid-template-columns: 232px minmax(0, 1fr);
    grid-template-areas: "filters map" "filters results";
  }

  .discover__filters {
    position: sticky;
    top: calc(var(--shell-header-height) + var(--space-4));
    display: block;
    max-height: calc(100vh - var(--shell-header-height) - var(--space-8));
    overflow: auto;
  }

  .discover__drawer-trigger {
    display: none;
  }
}

@media (min-width: 1160px) and (max-width: 1279px) {
  .activity-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (min-width: 1280px) {
  .discover__layout {
    grid-template-columns: var(--sidebar-filter-width) minmax(0, 1fr) var(--map-panel-width);
    grid-template-areas: "filters results map";
    gap: var(--space-6);
  }

  .discover__map {
    position: sticky;
    top: calc(var(--shell-header-height) + var(--space-3));
  }
}
</style>
