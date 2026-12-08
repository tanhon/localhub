<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { listActivities, listCategories, listVenues } from '../api/activities'
import { errorMessage } from '../api/client'
import ActivityCard from '../components/ActivityCard.vue'
import HeroCityBanner from '../components/HeroCityBanner.vue'
import HomePromoSection from '../components/HomePromoSection.vue'
import IconGlyph, { type IconName } from '../components/IconGlyph.vue'
import { useAuth } from '../stores/auth'
import type {
  ActivityCategoryResponse,
  ActivityQuery,
  PublicActivityListItemResponse,
  VenueResponse,
} from '../types/api'
import { datePresetRange } from '../utils/format'

const route = useRoute()
const router = useRouter()
const auth = useAuth()

const categories = ref<ActivityCategoryResponse[]>([])
const venues = ref<VenueResponse[]>([])
const feed = ref<PublicActivityListItemResponse[]>([])
const weekend = ref<PublicActivityListItemResponse[]>([])
const totalCount = ref(0)
const loading = ref(true)
const error = ref('')
const retryCount = ref(0)

const feedTabs = [
  { id: 'all', label: '全部' },
  { id: 'today', label: '今天' },
  { id: 'tomorrow', label: '明天' },
  { id: 'weekend', label: '本周末' },
] as const
type FeedTab = (typeof feedTabs)[number]['id']
const activeTab = ref<FeedTab>('all')

const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')
const canManageStudio = computed(() =>
  auth.user?.systemRole === 'ADMIN' || auth.user?.systemRole === 'ORGANIZER',
)

const selectedCity = computed(() =>
  typeof route.query.city === 'string' ? route.query.city.trim() : '',
)

const cities = computed(() => {
  const names = new Set(venues.value.map((v) => v.city).filter(Boolean))
  if (selectedCity.value) names.add(selectedCity.value)
  return [...names].sort((a, b) => a.localeCompare(b, 'zh-CN'))
})

const sortedCategories = computed(() =>
  [...categories.value].sort((a, b) => a.sortOrder - b.sortOrder),
)

const weekendRange = computed(() => datePresetRange('weekend'))
const activeDateRange = computed(() =>
  activeTab.value === 'all' ? {} : datePresetRange(activeTab.value),
)
const primaryShelf = computed(() => feed.value.slice(0, 4))
const secondaryShelf = computed(() => feed.value.slice(4, 8))

function categoryIcon(name: string): IconName {
  if (/球|运动|羽|跑|健身|瑜伽/.test(name)) return 'sport'
  if (/手工|手作|陶|艺|画|工坊|设计/.test(name)) return 'palette'
  if (/咖啡|美|食|茶|烘焙|酒/.test(name)) return 'coffee'
  if (/户外|徒步|露营|骑行|登山/.test(name)) return 'mountain'
  if (/音乐|演出|民谣|演唱|Live/i.test(name)) return 'music'
  if (/读|书|分享|沙龙|讲座|影/.test(name)) return 'book'
  return 'compass'
}

const ticketTints = ['tint-plum', 'tint-peach', 'tint-blue', 'tint-mint', 'tint-amber', 'tint-rose']
function ticketTint(index: number) {
  return ticketTints[index % ticketTints.length]
}

function goToCityEvents(city: string) {
  void router.push({ path: '/events', query: city ? { city } : {} })
}

function selectCity(city: string) {
  void router.push({ path: '/', query: city ? { city } : {} })
}

async function loadMeta() {
  const [catRes, venueRes] = await Promise.allSettled([listCategories(), listVenues()])
  if (catRes.status === 'fulfilled') categories.value = catRes.value
  if (venueRes.status === 'fulfilled') venues.value = venueRes.value
}

watch([selectedCity, activeTab, retryCount], async ([city, tab], _prev, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true
  error.value = ''
  try {
    const cityParam = city || undefined
    const feedQuery: ActivityQuery = {
      city: cityParam,
      ...(tab === 'all' ? {} : datePresetRange(tab)),
      pageNum: 1,
      pageSize: 8,
    }
    const [feedPage, weekendPage] = await Promise.all([
      listActivities(feedQuery, controller.signal),
      tab === 'weekend'
        ? Promise.resolve(null)
        : listActivities({ city: cityParam, ...weekendRange.value, pageNum: 1, pageSize: 4 }, controller.signal),
    ])
    if (controller.signal.aborted) return
    feed.value = feedPage.records
    totalCount.value = feedPage.total
    weekend.value = weekendPage ? weekendPage.records : []
  } catch (cause) {
    if (!controller.signal.aborted) {
      error.value = errorMessage(cause, '暂时无法加载活动，请重试。')
    }
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })

onMounted(loadMeta)
</script>

<template>
  <div class="home">
    <div v-if="canManageStudio" class="creator-strip">
      <div class="container creator-strip__inner">
        <div>
          <p class="creator-strip__title">有好点子？马上组织一场本地活动</p>
          <p class="creator-strip__desc">从活动页面、场次排期到正式上线，三步完成发布。</p>
        </div>
        <div class="creator-strip__actions">
          <RouterLink class="creator-strip__cta" to="/studio/new">
            <span>创建活动</span>
            <IconGlyph name="arrowRight" :size="16" />
          </RouterLink>
          <RouterLink class="btn btn--secondary btn--pill" to="/studio">管理活动</RouterLink>
          <RouterLink v-if="isAdmin" class="btn btn--secondary btn--pill" to="/admin">平台管理</RouterLink>
        </div>
      </div>
    </div>

    <HeroCityBanner :selected-city="selectedCity" :cities="cities" @select-city="selectCity" />

    <section class="container home-section" aria-labelledby="upcoming-heading">
      <div class="section-head section-head--tabs">
        <div class="section-head__left">
          <h2 id="upcoming-heading">{{ selectedCity ? `${selectedCity}热门活动` : '近期热门活动' }}</h2>
          <div class="feed-tabs" role="tablist" aria-label="按时间切换活动">
            <button
              v-for="tab in feedTabs"
              :key="tab.id"
              type="button"
              role="tab"
              class="feed-tab"
              :aria-selected="activeTab === tab.id"
              @click="activeTab = tab.id"
            >
              {{ tab.label }}
            </button>
          </div>
        </div>
        <RouterLink
          class="section-more"
          :to="{ path: '/events', query: { city: selectedCity || undefined, ...activeDateRange } }"
        >
          <span>探索更多活动</span>
          <IconGlyph name="chevron" :size="16" />
        </RouterLink>
      </div>

      <div v-if="loading" class="eb-grid" aria-busy="true" aria-label="活动加载中">
        <div v-for="n in 4" :key="n" class="card-skeleton" aria-hidden="true">
          <div class="skeleton card-skeleton__img" />
          <div class="skeleton card-skeleton__title" />
          <div class="skeleton card-skeleton__line" />
          <div class="skeleton card-skeleton__short" />
        </div>
      </div>

      <div v-else-if="error" class="notice notice--danger home-feedback" role="alert">
        <p>{{ error }}</p>
        <button class="btn btn--secondary" type="button" @click="retryCount++">重新加载</button>
      </div>

      <div v-else-if="!primaryShelf.length" class="home-empty">
        <IconGlyph name="search" :size="28" />
        <h3>{{ selectedCity ? `${selectedCity}在当前时间段暂无活动` : '当前时间段暂无活动' }}</h3>
        <p>可以切回「全部」时间或换一个城市看看。</p>
        <div class="home-empty__actions">
          <button v-if="activeTab !== 'all'" class="btn btn--primary" type="button" @click="activeTab = 'all'">查看全部时间</button>
          <button v-if="selectedCity" class="btn btn--secondary" type="button" @click="selectCity('')">查看全部城市</button>
          <RouterLink class="btn btn--secondary" to="/events">浏览全部活动</RouterLink>
        </div>
      </div>

      <template v-else>
        <div class="eb-grid">
          <ActivityCard v-for="item in primaryShelf" :key="item.id" :activity="item" />
        </div>
        <RouterLink
          class="btn btn--secondary home-mobile-more"
          :to="{ path: '/events', query: { city: selectedCity || undefined, ...activeDateRange } }"
        >
          探索更多活动（共 {{ totalCount }} 个）
        </RouterLink>
      </template>
    </section>

    <section v-if="sortedCategories.length" class="container home-section" aria-labelledby="categories-heading">
      <div class="section-head">
        <h2 id="categories-heading">探索热门分类</h2>
      </div>
      <div class="ticket-grid" aria-label="活动分类导航">
        <RouterLink
          v-for="(cat, idx) in sortedCategories"
          :key="cat.id"
          class="category-tile ticket-card"
          :class="ticketTint(idx)"
          :to="{ path: '/events', query: { categoryId: cat.id, city: selectedCity || undefined } }"
        >
          <span class="ticket-card__icon"><IconGlyph :name="categoryIcon(cat.name)" :size="22" /></span>
          <span class="ticket-card__name">{{ cat.name }}</span>
          <span class="ticket-card__hint">查看活动 →</span>
        </RouterLink>
      </div>
    </section>

    <section v-if="!loading && !error && activeTab !== 'weekend' && weekend.length" class="container home-section" aria-labelledby="weekend-heading">
      <div class="section-head">
        <h2 id="weekend-heading">{{ selectedCity ? `${selectedCity}本周末精选` : '本周末精选' }}</h2>
        <RouterLink
          class="section-more"
          :to="{ path: '/events', query: { city: selectedCity || undefined, ...weekendRange } }"
        >
          <span>探索更多活动</span>
          <IconGlyph name="chevron" :size="16" />
        </RouterLink>
      </div>
      <div class="eb-grid">
        <ActivityCard v-for="item in weekend" :key="item.id" :activity="item" />
      </div>
    </section>

    <section v-if="!loading && !error && secondaryShelf.length" class="container home-section" aria-labelledby="more-heading">
      <div class="section-head">
        <h2 id="more-heading">更多本地推荐</h2>
        <RouterLink
          class="section-more"
          :to="{ path: '/events', query: { city: selectedCity || undefined, ...activeDateRange } }"
        >
          <span>查看全部 {{ totalCount }} 个活动</span>
          <IconGlyph name="chevron" :size="16" />
        </RouterLink>
      </div>
      <div class="eb-grid">
        <ActivityCard v-for="item in secondaryShelf" :key="item.id" :activity="item" />
      </div>
    </section>

    <HomePromoSection :selected-city="selectedCity" :cities="cities" @select-city="goToCityEvents" />
  </div>
</template>


<style scoped>
.home {
  padding-bottom: var(--space-10);
}

.creator-strip {
  background: linear-gradient(90deg, #fff5f0 0%, #fef9f6 100%);
  border-bottom: 1px solid #f4ddd2;
}

.creator-strip__inner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  padding-block: 0.85rem;
}

.creator-strip__title {
  margin: 0;
  color: var(--color-ink-900);
  font-size: var(--text-base);
  font-weight: var(--weight-bold);
}

.creator-strip__desc {
  margin: 0.15rem 0 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

.creator-strip__actions {
  display: flex;
  align-items: center;
  gap: 0.65rem;
  flex-shrink: 0;
}

.creator-strip__cta {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  min-height: 38px;
  padding: 0 1.05rem;
  border-radius: var(--radius-pill);
  background: var(--color-cta-bg);
  color: var(--color-cta-text);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-decoration: none;
  transition: background-color 150ms ease;
}

.creator-strip__cta:hover {
  background: var(--color-cta-hover);
}

.home-section {
  margin-top: clamp(2rem, 4vw, 3rem);
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  margin-bottom: var(--space-5);
}

.section-head--tabs {
  align-items: flex-end;
  border-bottom: 1px solid var(--color-border-subtle);
  padding-bottom: 0;
  margin-bottom: var(--space-6);
}

.section-head__left {
  display: flex;
  flex-direction: column;
  gap: 0.75rem;
  min-width: 0;
}

.section-head h2 {
  margin: 0;
  color: var(--color-ink-900);
  font-family: var(--font-display);
  font-size: clamp(1.35rem, 2.2vw, 1.65rem);
  font-weight: var(--weight-bold);
  letter-spacing: var(--tracking-display);
}

.feed-tabs {
  display: flex;
  align-items: center;
  gap: 1.5rem;
  overflow-x: auto;
  scrollbar-width: none;
}

.feed-tabs::-webkit-scrollbar {
  display: none;
}

.feed-tab {
  position: relative;
  padding: 0.45rem 0.1rem 0.7rem;
  border: 0;
  background: transparent;
  color: var(--color-ink-500);
  font: inherit;
  font-size: 0.9375rem;
  font-weight: var(--weight-semibold);
  white-space: nowrap;
  cursor: pointer;
  transition: color 140ms ease;
}

.feed-tab:hover {
  color: var(--color-ink-900);
}

.feed-tab[aria-selected='true'] {
  color: var(--color-brand-text);
}

.feed-tab[aria-selected='true']::after {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  height: 2.5px;
  border-radius: 2px 2px 0 0;
  background: var(--color-cta-bg);
}

.section-more {
  display: inline-flex;
  align-items: center;
  gap: 0.2rem;
  margin-bottom: 0.5rem;
  color: var(--color-link);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-decoration: none;
  white-space: nowrap;
  flex-shrink: 0;
}

.section-more:hover {
  text-decoration: underline;
}

.eb-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 1.5rem;
}

.ticket-grid {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 0.9rem;
}

.ticket-card {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 0.55rem;
  padding: 1.15rem 1rem 1.05rem;
  border-radius: 14px;
  border: 1px solid rgba(30, 10, 60, 0.08);
  text-decoration: none;
  color: var(--color-ink-900);
  overflow: hidden;
  transition: transform 160ms ease, box-shadow 160ms ease, border-color 160ms ease;
}

.ticket-card::before,
.ticket-card::after {
  content: '';
  position: absolute;
  top: 52%;
  width: 12px;
  height: 12px;
  border-radius: 50%;
  background: var(--color-surface-page);
  transform: translateY(-50%);
}

.ticket-card::before {
  left: -7px;
  box-shadow: inset -1px 0 0 rgba(30, 10, 60, 0.09);
}

.ticket-card::after {
  right: -7px;
  box-shadow: inset 1px 0 0 rgba(30, 10, 60, 0.09);
}

.ticket-card:hover {
  transform: translateY(-2px);
  box-shadow: var(--shadow-md);
  border-color: rgba(30, 10, 60, 0.16);
}

.ticket-card__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  border-radius: 12px;
  background: rgba(255, 255, 255, 0.84);
  color: var(--color-ink-900);
}

.ticket-card__name {
  font-family: var(--font-display);
  font-size: 1.05rem;
  font-weight: var(--weight-bold);
  line-height: 1.28;
  letter-spacing: -0.01em;
}

.ticket-card__hint {
  margin-top: auto;
  color: var(--color-ink-500);
  font-size: 0.78rem;
  font-weight: var(--weight-medium);
}

.tint-plum { background: #f3effa; }
.tint-peach { background: #fff1eb; }
.tint-blue { background: #eef3fe; }
.tint-mint { background: #ecfaf4; }
.tint-amber { background: #fef7e7; }
.tint-rose { background: #fdf0f4; }

.card-skeleton {
  display: flex;
  flex-direction: column;
  gap: 0.65rem;
}

.card-skeleton__img {
  aspect-ratio: 2 / 1;
  border-radius: var(--radius-card);
}

.card-skeleton__title {
  height: 1.2rem;
  width: 85%;
  border-radius: 6px;
}

.card-skeleton__line {
  height: 0.9rem;
  width: 68%;
  border-radius: 6px;
}

.card-skeleton__short {
  height: 0.85rem;
  width: 48%;
  border-radius: 6px;
}

.home-feedback {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
}

.home-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: 0.65rem;
  padding: 2.75rem 1.5rem;
  border-radius: var(--radius-card);
  border: 1px dashed var(--color-border-strong);
  background: var(--color-surface-muted);
  color: var(--color-ink-500);
}

.home-empty h3 {
  margin: 0;
  color: var(--color-ink-900);
  font-size: var(--text-lg);
}

.home-empty p {
  margin: 0;
  font-size: var(--text-sm);
}

.home-empty__actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 0.65rem;
  margin-top: 0.4rem;
}

.home-mobile-more {
  display: none;
  margin-top: var(--space-5);
  width: 100%;
  justify-content: center;
}

@media (max-width: 1120px) {
  .eb-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }

  .ticket-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 780px) {
  .creator-strip__inner {
    flex-direction: column;
    align-items: flex-start;
  }

  .eb-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 1rem;
  }

  .ticket-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .section-more {
    display: none;
  }

  .home-mobile-more {
    display: inline-flex;
  }
}

@media (max-width: 520px) {
  .eb-grid {
    grid-template-columns: 1fr;
  }
}
</style>
