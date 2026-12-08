<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter, type LocationQueryValue } from 'vue-router'
import { listActivities, listCategories, listVenues } from '../api/activities'
import { errorMessage } from '../api/client'
import ActivityRowCard from '../components/ActivityRowCard.vue'
import FilterSidebar from '../components/FilterSidebar.vue'
import IconGlyph from '../components/IconGlyph.vue'
import MapPlaceholderPanel from '../components/MapPlaceholderPanel.vue'
import type {
  ActivityCategoryResponse,
  ActivityQuery,
  PublicActivityListItemResponse,
  VenueResponse,
} from '../types/api'

const route = useRoute()
const router = useRouter()

const categories = ref<ActivityCategoryResponse[]>([])
const venues = ref<VenueResponse[]>([])
const items = ref<PublicActivityListItemResponse[]>([])
const total = ref(0)
const currentPage = ref(1)
const totalPages = ref(1)
const hasLoaded = ref(false)
const loading = ref(true)
const loadingMore = ref(false)
const error = ref('')
const loadMoreError = ref('')
const retryCount = ref(0)
const referenceError = ref(false)
const referencesLoading = ref(false)
const drawerOpen = ref(false)
const drawer = ref<HTMLDialogElement>()
const sentinel = ref<HTMLElement>()
let loadMoreController: AbortController | undefined

function asText(value: LocationQueryValue | LocationQueryValue[] | undefined) {
  return typeof value === 'string' ? value.trim() || undefined : undefined
}

function asPositiveInt(value: LocationQueryValue | LocationQueryValue[] | undefined, max = Number.MAX_SAFE_INTEGER) {
  const digits = asText(value)
  if (!digits || !/^\d+$/.test(digits)) return undefined
  const num = Number(digits)
  return num > 0 && num <= max ? num : undefined
}

const filters = computed<ActivityQuery>(() => ({
  keyword: asText(route.query.keyword),
  categoryId: asPositiveInt(route.query.categoryId),
  city: asText(route.query.city),
  district: asText(route.query.district),
  beginDate: asText(route.query.beginDate),
  endDate: asText(route.query.endDate),
  hotOnly: asText(route.query.hotOnly) === 'true' ? true : undefined,
  sort: asText(route.query.sort) === 'TIME' ? 'TIME' : undefined,
  pageNum: asPositiveInt(route.query.pageNum, 2_147_483_647) ?? 1,
}))

const activities = computed(() => items.value)
const hasMore = computed(() => hasLoaded.value && currentPage.value < totalPages.value)
const categoryName = computed(() =>
  categories.value.find(({ id }) => id === filters.value.categoryId)?.name,
)

const heading = computed(() => {
  const parts = [filters.value.city, categoryName.value].filter(Boolean)
  return parts.length ? `${parts.join(' · ')}活动` : '全部本地活动'
})

const activeFilters = computed(() => {
  const { keyword, categoryId, city, district, beginDate, endDate, hotOnly } = filters.value
  const chips: { key: string; label: string; clear: Partial<ActivityQuery> }[] = []
  if (hotOnly) chips.push({ key: 'hotOnly', label: '仅看热门活动', clear: { hotOnly: undefined } })
  if (keyword) chips.push({ key: 'keyword', label: `关键词 · ${keyword}`, clear: { keyword: undefined } })
  if (categoryId) chips.push({
    key: 'categoryId',
    label: categoryName.value ?? `分类 #${categoryId}`,
    clear: { categoryId: undefined },
  })
  if (city) chips.push({ key: 'city', label: city, clear: { city: undefined, district: undefined } })
  if (district) chips.push({ key: 'district', label: district, clear: { district: undefined } })
  if (beginDate || endDate) {
    const label = beginDate && endDate
      ? (beginDate === endDate ? beginDate : `${beginDate} 至 ${endDate}`)
      : (beginDate ? `${beginDate} 起` : `截至 ${endDate}`)
    chips.push({ key: 'date', label, clear: { beginDate: undefined, endDate: undefined } })
  }
  return chips
})

function changeFilters(change: Partial<ActivityQuery>) {
  const next = { ...filters.value, pageNum: 1, ...change }
  if (typeof window !== 'undefined' && typeof window.scrollTo === 'function') {
    window.scrollTo({ top: 0 })
  }
  return router.push({
    path: '/events',
    query: {
      keyword: next.keyword,
      categoryId: next.categoryId,
      city: next.city,
      district: next.district,
      beginDate: next.beginDate,
      endDate: next.endDate,
      hotOnly: next.hotOnly ? 'true' : undefined,
      sort: next.sort === 'TIME' ? 'TIME' : undefined,
      pageNum: next.pageNum && next.pageNum > 1 ? next.pageNum : undefined,
    },
  })
}

function changeSort(event: Event) {
  const value = (event.target as HTMLSelectElement).value
  void changeFilters({ sort: value === 'TIME' ? 'TIME' : undefined })
}

function clearFilters() {
  if (typeof window !== 'undefined' && typeof window.scrollTo === 'function') {
    window.scrollTo({ top: 0 })
  }
  return router.push({ path: '/events', query: {} })
}

async function loadReferenceData() {
  referencesLoading.value = true
  const [catRes, venueRes] = await Promise.allSettled([listCategories(), listVenues()])
  if (catRes.status === 'fulfilled') categories.value = catRes.value
  if (venueRes.status === 'fulfilled') venues.value = venueRes.value
  referenceError.value = catRes.status === 'rejected' || venueRes.status === 'rejected'
  referencesLoading.value = false
}

watch([filters, retryCount], async ([query], _prev, onCleanup) => {
  loadMoreController?.abort()
  loadMoreController = undefined
  const request = new AbortController()
  onCleanup(() => request.abort())
  loading.value = true
  loadingMore.value = false
  error.value = ''
  loadMoreError.value = ''
  items.value = []
  hasLoaded.value = false
  try {
    const loadedPage = await listActivities({ ...query, pageSize: 12 }, request.signal)
    if (!request.signal.aborted) {
      items.value = loadedPage.records
      total.value = loadedPage.total
      currentPage.value = loadedPage.pageNum
      totalPages.value = loadedPage.totalPages
      hasLoaded.value = true
    }
  } catch (cause) {
    if (!request.signal.aborted) {
      error.value = errorMessage(cause, '暂时无法加载活动，请重试。')
    }
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}, { immediate: true })

async function loadNextPage() {
  if (loading.value || loadingMore.value || error.value || !hasMore.value) return
  loadMoreController?.abort()
  const controller = new AbortController()
  loadMoreController = controller
  loadingMore.value = true
  loadMoreError.value = ''
  try {
    const nextPage = await listActivities(
      { ...filters.value, pageNum: currentPage.value + 1, pageSize: 12 },
      controller.signal,
    )
    if (controller.signal.aborted) return
    const seen = new Set(items.value.map((item) => item.id))
    const appended = nextPage.records.filter((item) => !seen.has(item.id))
    if (appended.length) items.value = [...items.value, ...appended]
    total.value = nextPage.total
    totalPages.value = nextPage.totalPages
    currentPage.value = nextPage.records.length ? nextPage.pageNum : nextPage.totalPages
  } catch (cause) {
    if (!controller.signal.aborted) {
      loadMoreError.value = errorMessage(cause, '加载更多活动失败，请重试。')
    }
  } finally {
    if (!controller.signal.aborted) {
      loadingMore.value = false
      await nextTick()
      const el = sentinel.value
      if (el && hasMore.value && !loadMoreError.value) {
        const rect = el.getBoundingClientRect()
        if (rect.height > 0 && rect.top <= window.innerHeight + 360) {
          void loadNextPage()
        }
      }
    }
  }
}

watch(sentinel, (el, _prev, onCleanup) => {
  if (!el || typeof IntersectionObserver === 'undefined') return
  const observer = new IntersectionObserver(
    (entries) => {
      if (entries.some((entry) => entry.isIntersecting) && !loadMoreError.value) {
        void loadNextPage()
      }
    },
    { rootMargin: '0px 0px 360px 0px' },
  )
  observer.observe(el)
  onCleanup(() => observer.disconnect())
})

onMounted(loadReferenceData)
onBeforeUnmount(() => {
  loadMoreController?.abort()
})

async function openDrawer() {
  drawerOpen.value = true
  await nextTick()
  drawer.value?.showModal()
}
</script>

<template>
  <div class="events-page">
    <div class="container--wide">
      <nav class="eb-crumbs" aria-label="当前位置">
        <RouterLink to="/">首页</RouterLink>
        <span aria-hidden="true">/</span>
        <RouterLink v-if="filters.city" :to="{ path: '/', query: { city: filters.city } }">{{ filters.city }}</RouterLink>
        <span v-if="filters.city" aria-hidden="true">/</span>
        <span aria-current="page">全部活动</span>
      </nav>

      <header class="events-header">
        <h1 id="events-title">{{ heading }}</h1>
        <p class="events-header__sub">挑一场喜欢的本地活动，按分类、时间和城区快速找到合适场次。</p>
      </header>

      <div v-if="referenceError" class="notice notice--warning events-ref-error" role="status">
        <span>部分筛选项加载失败，请重试。</span>
        <button class="btn btn--secondary" type="button" :disabled="referencesLoading" @click="loadReferenceData">
          {{ referencesLoading ? '正在加载' : '重新加载筛选项' }}
        </button>
      </div>

      <div class="events-grid">
        <aside class="events-sidebar" aria-label="筛选活动">
          <FilterSidebar
            :filters="filters"
            :categories="categories"
            :venues="venues"
            @change="changeFilters"
            @clear="clearFilters"
          />
        </aside>

        <section class="events-results" aria-labelledby="events-title">
          <RouterLink class="ask-ai-banner" to="/assistant-entry">
            <span class="ask-ai-banner__icon"><IconGlyph name="sparkles" :size="20" /></span>
            <span class="ask-ai-banner__copy">
              <strong>AI 活动助手</strong>
              <span>还没找到合适的？直接告诉 AI 助手你的想法，帮你挑一场</span>
            </span>
            <IconGlyph name="chevron" :size="18" class="ask-ai-banner__arrow" />
          </RouterLink>

          <div class="events-toolbar">
            <button class="btn btn--secondary btn--pill events-drawer-btn" type="button" aria-haspopup="dialog" @click="openDrawer">
              <IconGlyph name="filter" :size="16" />
              <span>筛选</span>
              <span v-if="activeFilters.length" class="badge badge--peach">{{ activeFilters.length }}</span>
            </button>
            <p class="events-count" aria-live="polite">
              {{ loading ? '活动加载中…' : hasLoaded ? `共 ${total} 个活动` : '活动列表' }}
            </p>
            <label class="events-sort">
              <span>排序</span>
              <select name="sort" :value="filters.sort ?? 'HOT_FIRST'" @change="changeSort">
                <option value="HOT_FIRST">热门优先</option>
                <option value="TIME">按最近场次</option>
                <option value="price" disabled aria-disabled="true">按价格（暂未开放）</option>
              </select>
            </label>
          </div>

          <ul v-if="activeFilters.length" class="active-chips" aria-label="已选筛选条件">
            <li v-for="chip in activeFilters" :key="chip.key">
              <button type="button" :aria-label="'移除筛选 · ' + chip.label" @click="changeFilters(chip.clear)">
                <span>{{ chip.label }}</span>
                <IconGlyph name="close" :size="14" />
              </button>
            </li>
            <li>
              <button type="button" class="active-chips__clear" @click="clearFilters">清空全部</button>
            </li>
          </ul>

          <div :aria-busy="loading">
            <div v-if="loading" class="row-skeleton-list" aria-hidden="true">
              <div v-for="n in 4" :key="n" class="row-skeleton">
                <div class="skeleton row-skeleton__img" />
                <div class="row-skeleton__body">
                  <div class="skeleton row-skeleton__badge" />
                  <div class="skeleton row-skeleton__title" />
                  <div class="skeleton row-skeleton__line" />
                  <div class="skeleton row-skeleton__short" />
                </div>
              </div>
            </div>

            <div v-else-if="error" class="notice notice--danger events-feedback" role="alert">
              <p>活动列表加载失败。{{ error }}</p>
              <button class="btn btn--secondary" type="button" @click="retryCount++">重试</button>
            </div>

            <div v-else-if="!activities.length" class="events-empty">
              <IconGlyph name="search" :size="28" />
              <h2>没有找到符合条件的活动</h2>
              <p>可以清空筛选条件，或让 AI 活动助手帮你推荐相近场次。</p>
              <div class="events-empty__actions">
                <button class="btn btn--primary" type="button" @click="clearFilters">清除全部筛选条件</button>
                <RouterLink class="btn btn--secondary" to="/assistant-entry">问问 AI 助手</RouterLink>
              </div>
            </div>

            <template v-else>
              <div class="events-list">
                <ActivityRowCard v-for="activity in activities" :key="activity.id" :activity="activity" />
              </div>

              <div v-if="loadingMore" class="events-load-more" role="status" aria-live="polite">
                <div class="row-skeleton" aria-hidden="true">
                  <div class="skeleton row-skeleton__img" />
                  <div class="row-skeleton__body">
                    <div class="skeleton row-skeleton__badge" />
                    <div class="skeleton row-skeleton__title" />
                    <div class="skeleton row-skeleton__line" />
                  </div>
                </div>
                <p class="events-load-more__text">正在加载更多活动…</p>
              </div>

              <div v-else-if="loadMoreError" class="notice notice--danger events-feedback events-load-more-err" role="alert">
                <p>{{ loadMoreError }}</p>
                <button class="btn btn--secondary" type="button" @click="loadNextPage">重试加载</button>
              </div>

              <div v-else-if="hasMore" ref="sentinel" class="events-sentinel">
                <button class="events-sentinel__btn" type="button" @click="loadNextPage">
                  继续加载更多活动
                </button>
              </div>

              <p v-else class="events-end" aria-live="polite">
                已展示全部 {{ total }} 个活动
              </p>
            </template>
          </div>
        </section>

        <aside class="events-map">
          <MapPlaceholderPanel :activities="activities" />
        </aside>
      </div>
    </div>

    <dialog
      v-if="drawerOpen"
      ref="drawer"
      class="filter-drawer"
      aria-labelledby="filter-drawer-title"
      @close="drawerOpen = false"
    >
      <div class="filter-drawer__head">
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
        @clear="clearFilters"
      />
      <div class="filter-drawer__foot">
        <button class="btn btn--primary" type="button" @click="drawer?.close()">查看结果</button>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.events-page {
  padding-bottom: var(--space-12);
}
.eb-crumbs {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.45rem;
  min-height: 52px;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.eb-crumbs a { color: var(--color-link); text-decoration: none; }
.eb-crumbs a:hover { text-decoration: underline; }

.events-header {
  margin-bottom: var(--space-6);
}
.events-header h1 {
  margin: 0 0 var(--space-2);
  color: var(--color-ink-900);
  font-family: var(--font-display);
  font-size: clamp(1.75rem, 3vw, var(--text-3xl));
  font-weight: var(--weight-bold);
  line-height: var(--leading-tight);
  letter-spacing: var(--tracking-display);
}
.events-header__sub {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.events-ref-error {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  margin-bottom: var(--space-5);
}

.events-grid {
  display: grid;
  grid-template-columns: var(--sidebar-filter-width) minmax(0, 1fr) var(--map-panel-width);
  align-items: start;
  gap: var(--space-6);
}
.events-sidebar {
  position: sticky;
  top: calc(var(--shell-header-height) + var(--space-4));
  align-self: start;
  min-width: 0;
  max-height: calc(100vh - var(--shell-header-height) - var(--space-8));
  overflow-y: auto;
  overscroll-behavior: contain;
  padding-inline: 2px 8px;
  scrollbar-width: thin;
}
.events-results { min-width: 0; }
.events-map {
  position: sticky;
  top: calc(var(--shell-header-height) + var(--space-4));
  align-self: start;
  min-width: 0;
}

.ask-ai-banner {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  margin-bottom: var(--space-5);
  padding: 0.9rem 1.1rem;
  border: 1px solid var(--color-brand-border);
  border-radius: 12px;
  background: var(--color-brand-subtle);
  color: var(--color-ink-900);
  text-decoration: none;
  transition: border-color var(--duration-fast), box-shadow var(--duration-fast);
}
.ask-ai-banner:hover {
  border-color: var(--color-brand-mark);
  box-shadow: var(--shadow-xs);
  color: var(--color-ink-900);
}
.ask-ai-banner__icon {
  display: inline-flex;
  flex: none;
  color: var(--color-ink-900);
}
.ask-ai-banner__copy {
  display: grid;
  gap: 2px;
  min-width: 0;
  flex: 1;
}
.ask-ai-banner__copy strong {
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
}
.ask-ai-banner__copy span {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.ask-ai-banner__arrow { flex: none; color: var(--color-ink-800); }

.events-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-3);
  margin-bottom: var(--space-4);
}
.events-drawer-btn { display: none; }
.events-count {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  font-variant-numeric: tabular-nums;
}
.events-sort {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  margin-left: auto;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.events-sort select {
  min-height: 38px;
  border-color: var(--color-border-default);
  font-size: var(--text-sm);
}

.active-chips {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  margin: 0 0 var(--space-4);
  padding: 0;
  list-style: none;
}
.active-chips button {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  min-height: 34px;
  padding: 0 0.75rem;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-pill);
  background: var(--color-surface-subtle);
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.active-chips button:hover { background: var(--color-surface-muted); }
.active-chips .active-chips__clear {
  border-color: transparent;
  background: transparent;
  color: var(--color-link);
  font-weight: var(--weight-semibold);
}

.events-list {
  display: grid;
  gap: var(--space-2);
}
.events-load-more {
  margin-top: var(--space-4);
}
.events-load-more__text {
  margin-top: var(--space-2);
  text-align: center;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.events-load-more-err {
  margin-top: var(--space-5);
}
.events-sentinel {
  display: flex;
  justify-content: center;
  padding: var(--space-6) 0 var(--space-2);
}
.events-sentinel__btn {
  padding: 0.45rem 1.15rem;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-pill);
  background: var(--color-surface-subtle);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  transition: background-color var(--duration-fast), color var(--duration-fast), border-color var(--duration-fast);
}
.events-sentinel__btn:hover {
  border-color: var(--color-border-default);
  background: var(--color-surface-muted);
  color: var(--color-ink-900);
}
.events-end {
  margin-top: var(--space-6);
  padding-top: var(--space-5);
  border-top: 1px solid var(--color-border-subtle);
  text-align: center;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.row-skeleton-list { display: grid; gap: var(--space-4); }
.row-skeleton {
  display: flex;
  gap: 20px;
  padding: 16px;
}
.row-skeleton__img { width: 220px; height: 110px; flex: none; border-radius: var(--radius-media); }
.row-skeleton__body { display: grid; gap: 0.5rem; flex: 1; align-content: start; }
.row-skeleton__badge { width: 4.5rem; height: 1.1rem; }
.row-skeleton__title { width: 78%; height: 1.25rem; }
.row-skeleton__line { width: 52%; height: 0.9rem; }
.row-skeleton__short { width: 32%; height: 0.9rem; }

.events-feedback {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
}
.events-empty {
  display: grid;
  justify-items: center;
  gap: var(--space-3);
  padding: var(--space-12) var(--space-6);
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-subtle);
  text-align: center;
  color: var(--color-ink-500);
}
.events-empty__actions { display: flex; flex-wrap: wrap; gap: var(--space-3); margin-top: var(--space-2); }

.filter-drawer {
  width: min(100%, 24rem);
  height: 100%;
  max-height: 100%;
  margin: 0 auto 0 0;
  padding: var(--space-5);
  border: 0;
  background: var(--color-surface-page);
  overflow: auto;
}
.filter-drawer::backdrop { background: var(--color-surface-scrim); }
.filter-drawer__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  margin-bottom: var(--space-5);
  padding-bottom: var(--space-3);
  border-bottom: 1px solid var(--color-border-subtle);
}
.filter-drawer__actions { display: flex; align-items: center; gap: var(--space-1); }
.filter-drawer__foot {
  position: sticky;
  bottom: 0;
  margin-top: var(--space-6);
  padding-top: var(--space-3);
  background: var(--color-surface-page);
  border-top: 1px solid var(--color-border-subtle);
}
.filter-drawer__foot .btn { width: 100%; }

@media (max-width: 1200px) {
  .events-grid {
    grid-template-columns: 232px minmax(0, 1fr);
  }
  .events-map { display: none; }
}
@media (max-width: 900px) {
  .events-grid { grid-template-columns: minmax(0, 1fr); }
  .events-sidebar { display: none; }
  .events-drawer-btn { display: inline-flex; }
}
@media (max-width: 640px) {
  .row-skeleton { flex-direction: column; }
  .row-skeleton__img { width: 100%; height: 180px; }
}
</style>
