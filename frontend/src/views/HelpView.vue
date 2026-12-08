<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { RouterLink } from 'vue-router'
import IconGlyph from '../components/IconGlyph.vue'
import { FAQ_ITEMS, FAQ_TOPICS, type FaqItem, type FaqTopicId } from '../data/faq'

const query = ref('')
const activeTopic = ref<'all' | FaqTopicId>('all')

const defaultOpenIds = new Set(
  FAQ_TOPICS.map((t) => FAQ_ITEMS.find((item) => item.topic === t.id)?.id).filter(Boolean) as string[],
)
const expanded = reactive<Record<string, boolean>>(
  Object.fromEntries(FAQ_ITEMS.map((item) => [item.id, defaultOpenIds.has(item.id)])),
)

const normalizedQuery = computed(() => query.value.trim().toLowerCase())

const filteredItems = computed(() => {
  const kw = normalizedQuery.value
  return FAQ_ITEMS.filter((item) => {
    if (activeTopic.value !== 'all' && item.topic !== activeTopic.value) return false
    if (!kw) return true
    return (
      item.question.toLowerCase().includes(kw) ||
      item.answer.toLowerCase().includes(kw) ||
      item.keywords.some((tag) => tag.toLowerCase().includes(kw))
    )
  })
})

const groupedSections = computed(() => {
  const groups: { id: FaqTopicId; label: string; summary: string; items: FaqItem[] }[] = []
  for (const topic of FAQ_TOPICS) {
    const items = filteredItems.value.filter((item) => item.topic === topic.id)
    if (items.length) groups.push({ ...topic, items })
  }
  return groups
})

const allExpanded = computed(
  () => filteredItems.value.length > 0 && filteredItems.value.every((item) => isOpen(item.id)),
)

function isOpen(id: string) {
  if (normalizedQuery.value) return true
  return Boolean(expanded[id])
}

function toggleItem(id: string) {
  expanded[id] = !expanded[id]
}

function toggleAll() {
  const next = !allExpanded.value
  for (const item of filteredItems.value) {
    expanded[item.id] = next
  }
}

function resetSearch() {
  query.value = ''
  activeTopic.value = 'all'
}

const topicCounts = computed<Record<'all' | FaqTopicId, number>>(() => ({
  all: FAQ_ITEMS.length,
  booking: FAQ_ITEMS.filter((i) => i.topic === 'booking').length,
  waitlist: FAQ_ITEMS.filter((i) => i.topic === 'waitlist').length,
  cancel: FAQ_ITEMS.filter((i) => i.topic === 'cancel').length,
  account: FAQ_ITEMS.filter((i) => i.topic === 'account').length,
}))
</script>

<template>
  <div class="help-page">
    <header class="help-hero">
      <div class="container help-hero__inner">
        <nav class="help-crumbs" aria-label="当前位置">
          <RouterLink to="/">首页</RouterLink>
          <span aria-hidden="true">/</span>
          <span aria-current="page">报名与候补常见问题</span>
        </nav>

        <h1>报名与候补常见问题</h1>
        <p class="help-hero__sub">
          集中查看 LocalHub 活动预约、满额候补排队、取消名额与变更通知规则。
        </p>

        <div class="help-search">
          <IconGlyph name="search" :size="18" class="help-search__icon" />
          <label class="sr-only" for="help-search-input">搜索常见问题</label>
          <input
            id="help-search-input"
            v-model="query"
            type="search"
            placeholder="搜索问题，例如：候补转正、取消截止、改期通知…"
          />
          <button
            v-if="query"
            type="button"
            class="help-search__clear"
            aria-label="清空搜索词"
            @click="query = ''"
          >
            <IconGlyph name="close" :size="16" />
          </button>
        </div>
      </div>
    </header>

    <div class="container help-body">
      <div class="help-bar">
        <div class="help-topics" role="tablist" aria-label="按主题筛选问题">
          <button
            type="button"
            role="tab"
            class="help-topic"
            :aria-selected="activeTopic === 'all'"
            @click="activeTopic = 'all'"
          >
            全部问题 ({{ topicCounts.all }})
          </button>
          <button
            v-for="topic in FAQ_TOPICS"
            :key="topic.id"
            type="button"
            role="tab"
            class="help-topic"
            :aria-selected="activeTopic === topic.id"
            @click="activeTopic = topic.id"
          >
            {{ topic.label }} ({{ topicCounts[topic.id] }})
          </button>
        </div>

        <button
          v-if="!normalizedQuery && filteredItems.length"
          type="button"
          class="help-toggle-all"
          @click="toggleAll"
        >
          {{ allExpanded ? '全部收起' : '全部展开' }}
        </button>
      </div>

      <section
        v-if="activeTopic === 'all' && !normalizedQuery"
        class="help-overview"
        aria-label="核心规则速览"
      >
        <div class="overview-card">
          <span class="overview-card__icon"><IconGlyph name="calendar" :size="20" /></span>
          <h2>在线预约</h2>
          <p>开放窗口内有余位即可预约，同一场次每人限持一笔有效预约。</p>
        </div>
        <div class="overview-card">
          <span class="overview-card__icon"><IconGlyph name="clock" :size="20" /></span>
          <h2>满额候补</h2>
          <p>名额已满或已有队列时按序排队，有人取消即按队首自动转正。</p>
        </div>
        <div class="overview-card">
          <span class="overview-card__icon"><IconGlyph name="bell" :size="20" /></span>
          <h2>取消与通知</h2>
          <p>预约截止前可随时取消；活动改期、换馆或转正都会收到站内提醒。</p>
        </div>
      </section>

      <div class="help-layout">
        <div class="help-main">
          <div v-if="!groupedSections.length" class="help-empty">
            <IconGlyph name="search" :size="26" />
            <h2>没有找到相关问题</h2>
            <p>试试换一个关键词，或者切回「全部问题」浏览完整说明。</p>
            <button type="button" class="btn btn--secondary btn--pill" @click="resetSearch">
              查看全部常见问题
            </button>
          </div>

          <section
            v-for="group in groupedSections"
            :key="group.id"
            :id="`faq-${group.id}`"
            class="faq-group"
            :aria-labelledby="`faq-heading-${group.id}`"
          >
            <div class="faq-group__head">
              <h2 :id="`faq-heading-${group.id}`">{{ group.label }}</h2>
              <p>{{ group.summary }}</p>
            </div>

            <div class="faq-card">
              <article v-for="item in group.items" :key="item.id" class="faq-item">
                <h3>
                  <button
                    type="button"
                    class="faq-item__trigger"
                    :aria-expanded="isOpen(item.id)"
                    :aria-controls="`faq-panel-${item.id}`"
                    @click="toggleItem(item.id)"
                  >
                    <span>{{ item.question }}</span>
                    <IconGlyph
                      name="chevronDown"
                      :size="18"
                      class="faq-item__chevron"
                      :class="{ 'is-open': isOpen(item.id) }"
                    />
                  </button>
                </h3>
                <div v-show="isOpen(item.id)" :id="`faq-panel-${item.id}`" class="faq-item__body">
                  <p>{{ item.answer }}</p>
                </div>
              </article>
            </div>
          </section>
        </div>

        <aside class="help-aside" aria-label="快捷入口与进一步帮助">
          <div class="aside-card">
            <h2>常用入口</h2>
            <ul class="aside-links">
              <li>
                <RouterLink to="/events">
                  <IconGlyph name="compass" :size="16" />
                  <span>浏览全部可预约活动</span>
                </RouterLink>
              </li>
              <li>
                <RouterLink to="/me">
                  <IconGlyph name="ticket" :size="16" />
                  <span>查看或取消我的预约</span>
                </RouterLink>
              </li>
              <li>
                <RouterLink :to="{ path: '/me', query: { tab: 'waitlists' } }">
                  <IconGlyph name="clock" :size="16" />
                  <span>查看我的候补排队进度</span>
                </RouterLink>
              </li>
              <li>
                <RouterLink :to="{ path: '/me', query: { tab: 'notifications' } }">
                  <IconGlyph name="bell" :size="16" />
                  <span>查看站内变更与转正通知</span>
                </RouterLink>
              </li>
            </ul>
          </div>

          <div class="aside-card aside-card--accent">
            <span class="aside-card__icon"><IconGlyph name="sparkles" :size="20" /></span>
            <h2>规则没看懂，或想挑活动？</h2>
            <p>
              对报名、候补或取消规则有不理解的地方，可以让 AI 活动助手为你进一步解释；也能直接帮你按时间和城区筛选余位。
            </p>
            <RouterLink class="btn btn--secondary btn--pill" to="/assistant-entry">打开 AI 活动助手</RouterLink>
          </div>
        </aside>
      </div>
    </div>
  </div>
</template>


<style scoped>
.help-page {
  padding-bottom: var(--space-16);
}

.help-hero {
  background: linear-gradient(180deg, #f4f2f9 0%, #fbfafd 100%);
  border-bottom: 1px solid var(--color-border-subtle);
  padding: var(--space-4) 0 clamp(2rem, 4vw, 3rem);
}

.help-hero__inner {
  max-width: var(--container-max-width);
}

.help-crumbs {
  display: flex;
  align-items: center;
  gap: 0.45rem;
  min-height: 40px;
  margin-bottom: var(--space-3);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.help-crumbs a {
  color: var(--color-link);
  text-decoration: none;
}

.help-crumbs a:hover {
  text-decoration: underline;
}

.help-hero h1 {
  margin: 0 0 var(--space-3);
  color: var(--color-ink-900);
  font-family: var(--font-display);
  font-size: clamp(1.85rem, 3.4vw, var(--text-3xl));
  font-weight: var(--weight-bold);
  letter-spacing: var(--tracking-display);
}

.help-hero__sub {
  max-width: 40rem;
  margin: 0 0 var(--space-6);
  color: var(--color-ink-500);
  font-size: var(--text-base);
  line-height: var(--leading-relaxed);
}

.help-search {
  position: relative;
  display: flex;
  align-items: center;
  max-width: 38rem;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-pill);
  background: var(--color-surface-page);
  box-shadow: var(--shadow-sm);
  transition: border-color var(--duration-fast), box-shadow var(--duration-fast);
}

.help-search:focus-within {
  border-color: var(--color-link);
  box-shadow: 0 0 0 3px rgba(54, 89, 227, 0.14);
}

.help-search__icon {
  position: absolute;
  left: 1rem;
  color: var(--color-ink-500);
  pointer-events: none;
}

.help-search input {
  width: 100%;
  min-height: 48px;
  padding: 0.65rem 2.75rem 0.65rem 2.85rem;
  border: 0;
  border-radius: var(--radius-pill);
  background: transparent;
  color: var(--color-ink-900);
  font-size: var(--text-sm);
  outline: none;
}

.help-search input::-webkit-search-cancel-button {
  -webkit-appearance: none;
  appearance: none;
}

.help-search__clear {
  position: absolute;
  right: 0.65rem;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border: 0;
  border-radius: 50%;
  background: var(--color-surface-muted);
  color: var(--color-ink-700);
}

.help-body {
  padding-top: var(--space-8);
}

.help-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  margin-bottom: var(--space-6);
}

.help-topics {
  display: flex;
  flex-wrap: wrap;
  gap: 0.5rem;
}

.help-topic {
  min-height: 38px;
  padding: 0.4rem 0.95rem;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-pill);
  background: var(--color-surface-page);
  color: var(--color-ink-700);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  font-variant-numeric: tabular-nums;
  transition: background-color var(--duration-fast), border-color var(--duration-fast), color var(--duration-fast);
}

.help-topic:hover {
  background: var(--color-surface-subtle);
  color: var(--color-ink-900);
}

.help-topic[aria-selected='true'] {
  border-color: var(--color-ink-900);
  background: var(--color-ink-900);
  color: var(--color-ink-inverse);
}

.help-toggle-all {
  padding: 0.35rem 0.5rem;
  border: 0;
  background: transparent;
  color: var(--color-link);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
}

.help-toggle-all:hover {
  text-decoration: underline;
}

.help-overview {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-4);
  margin-bottom: var(--space-8);
}

.overview-card {
  padding: var(--space-5);
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-subtle);
}

.overview-card__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  margin-bottom: var(--space-3);
  border-radius: 12px;
  background: var(--color-surface-page);
  border: 1px solid var(--color-border-subtle);
  color: var(--color-brand-text);
}

.overview-card h2 {
  margin: 0 0 0.35rem;
  font-size: var(--text-md);
  font-weight: var(--weight-bold);
}

.overview-card p {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  line-height: var(--leading-normal);
}

.help-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 19rem;
  align-items: start;
  gap: var(--space-8);
}

.help-main {
  display: grid;
  gap: var(--space-8);
  min-width: 0;
}

.faq-group__head {
  margin-bottom: var(--space-3);
}

.faq-group__head h2 {
  margin: 0;
  font-family: var(--font-display);
  font-size: var(--text-xl);
  font-weight: var(--weight-bold);
  letter-spacing: var(--tracking-display);
}

.faq-group__head p {
  margin-top: 0.25rem;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

.faq-card {
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-card);
  overflow: hidden;
  box-shadow: var(--shadow-xs);
}

.faq-item + .faq-item {
  border-top: 1px solid var(--color-border-subtle);
}

.faq-item h3 {
  margin: 0;
  font-size: var(--text-base);
}

.faq-item__trigger {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  width: 100%;
  padding: 1.15rem 1.35rem;
  border: 0;
  background: transparent;
  color: var(--color-ink-900);
  font-family: var(--font-sans);
  font-size: var(--text-base);
  font-weight: var(--weight-semibold);
  text-align: left;
  transition: background-color var(--duration-fast);
}

.faq-item__trigger:hover {
  background: var(--color-surface-subtle);
}

.faq-item__chevron {
  flex: none;
  color: var(--color-ink-500);
  transition: transform var(--duration-fast) var(--ease-standard);
}

.faq-item__chevron.is-open {
  transform: rotate(180deg);
  color: var(--color-ink-900);
}

.faq-item__body {
  padding: 0 1.35rem 1.25rem;
}

.faq-item__body p {
  margin: 0;
  color: var(--color-ink-700);
  font-size: 0.9375rem;
  line-height: 1.75;
}

.help-empty {
  display: grid;
  justify-items: center;
  gap: var(--space-3);
  padding: var(--space-12) var(--space-6);
  border: 1px dashed var(--color-border-strong);
  border-radius: var(--radius-card);
  background: var(--color-surface-subtle);
  text-align: center;
  color: var(--color-ink-500);
}

.help-empty h2 {
  font-size: var(--text-lg);
}

.help-aside {
  position: sticky;
  top: calc(var(--shell-header-height) + var(--space-5));
  display: grid;
  gap: var(--space-5);
}

.aside-card {
  padding: var(--space-5);
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-card);
  box-shadow: var(--shadow-xs);
}

.aside-card h2 {
  margin: 0 0 var(--space-3);
  font-size: var(--text-md);
  font-weight: var(--weight-bold);
  line-height: 1.35;
  text-wrap: balance;
}

.aside-links {
  display: grid;
  gap: 0.35rem;
  margin: 0;
  padding: 0;
  list-style: none;
}

.aside-links a {
  display: flex;
  align-items: center;
  gap: 0.55rem;
  padding: 0.55rem 0.65rem;
  border-radius: 10px;
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-decoration: none;
  transition: background-color var(--duration-fast), color var(--duration-fast);
}

.aside-links a:hover {
  background: var(--color-surface-subtle);
  color: var(--color-link);
}

.aside-card--accent {
  background: var(--color-brand-subtle);
  border-color: var(--color-brand-border);
}

.aside-card__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 38px;
  height: 38px;
  margin-bottom: var(--space-3);
  border-radius: 10px;
  background: var(--color-surface-page);
  color: var(--color-brand-mark);
}

.aside-card--accent p {
  margin: 0 0 var(--space-4);
  color: var(--color-ink-700);
  font-size: var(--text-sm);
  line-height: var(--leading-normal);
}

.aside-card--accent .btn {
  width: 100%;
  background: var(--color-surface-page);
}

@media (max-width: 960px) {
  .help-overview {
    grid-template-columns: 1fr;
  }

  .help-layout {
    grid-template-columns: 1fr;
  }

  .help-aside {
    position: static;
  }
}
</style>
