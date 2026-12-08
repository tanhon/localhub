<script setup lang="ts">
import { computed } from 'vue'
import { RouterLink } from 'vue-router'
import { datePresetRange } from '../utils/format'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{ selectedCity: string; cities?: string[] }>()
const emit = defineEmits<{ selectCity: [city: string] }>()

const timeOptions = computed(() => {
  const city = props.selectedCity || undefined
  return [
    {
      id: 'today',
      title: '今天',
      desc: '看看今天还能参加哪些活动',
      query: { city, ...datePresetRange('today') },
    },
    {
      id: 'tomorrow',
      title: '明天',
      desc: '提前看好明天的场次安排',
      query: { city, ...datePresetRange('tomorrow') },
    },
    {
      id: 'weekend',
      title: '本周末',
      desc: '逛逛周六周日的热门本地活动',
      query: { city, ...datePresetRange('weekend') },
    },
    {
      id: 'all',
      title: '全部活动',
      desc: '按分类、城区和日期慢慢挑',
      query: { city },
    },
  ]
})

const prompts = [
  '帮我看看本周末上海还能报名的羽毛球或徒步活动',
  '如果这一场报满了，候补排队后怎么知道有没有补上？',
  '我想报名周六下午那场手冲咖啡课，先帮我核对一下场次信息',
]
</script>

<template>
  <section class="container time-band" aria-labelledby="time-options-heading">
    <div class="section-head">
      <h2 id="time-options-heading">按时间浏览活动</h2>
      <RouterLink class="section-more" :to="{ path: '/events', query: selectedCity ? { city: selectedCity } : {} }">
        <span>查看全部筛选</span>
        <IconGlyph name="chevron" :size="16" />
      </RouterLink>
    </div>

    <div class="time-grid">
      <RouterLink
        v-for="item in timeOptions"
        :key="item.id"
        class="time-card"
        :to="{ path: '/events', query: item.query }"
      >
        <span class="time-card__icon"><IconGlyph name="calendar" :size="20" /></span>
        <span class="time-card__title">{{ item.title }}</span>
        <span class="time-card__desc">{{ item.desc }}</span>
      </RouterLink>
    </div>
  </section>

  <section v-if="cities?.length" class="container cities-band" aria-labelledby="popular-cities-heading">
    <div class="section-head">
      <h2 id="popular-cities-heading">热门城市</h2>
    </div>
    <div class="city-pills">
      <button
        v-for="city in cities"
        :key="city"
        type="button"
        class="city-pill"
        :class="{ 'is-active': selectedCity === city }"
        @click="emit('selectCity', city)"
      >
        <span>{{ city }}活动</span>
        <IconGlyph name="arrowUpRight" :size="15" />
      </button>
    </div>
  </section>

  <section class="ai-promo-band" aria-labelledby="ai-promo-heading">
    <div class="container ai-promo">
      <div class="ai-promo__copy">
        <span class="badge badge--peach"><IconGlyph name="sparkles" :size="13" /> LocalHub AI 活动助手</span>
        <h2 id="ai-promo-heading">不想一页页翻？直接和 AI 助手聊聊</h2>
        <p>
          告诉它你的时间、城市或兴趣，就能帮你挑选出合适的场次、解答报名和候补等相关问题，也能在你确认后帮你约好。
        </p>
        <div class="ai-promo__actions">
          <RouterLink class="btn btn--primary" to="/assistant-entry">
            打开 AI 活动助手
            <IconGlyph name="arrowRight" :size="16" />
          </RouterLink>
          <RouterLink class="btn btn--secondary" to="/events">浏览全部活动</RouterLink>
        </div>
      </div>

      <div class="ai-promo__preview" aria-label="AI 助手示例提问">
        <p class="ai-promo__preview-label">你可以这样问</p>
        <ul>
          <li v-for="text in prompts" :key="text">
            <IconGlyph name="sparkles" :size="15" />
            <span>{{ text }}</span>
          </li>
        </ul>
      </div>
    </div>
  </section>
</template>

<style scoped>
.section-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-4);
  margin-bottom: var(--space-5);
}
.section-head h2 {
  font-family: var(--font-display);
  font-size: clamp(1.35rem, 2.2vw, 1.65rem);
  font-weight: var(--weight-bold);
  color: var(--color-ink-900);
  letter-spacing: var(--tracking-display);
}
.section-more {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-decoration: none;
  white-space: nowrap;
}
.section-more:hover { color: var(--color-link); text-decoration: underline; }

.time-band {
  margin-top: var(--space-12);
}
.time-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-5);
}
.time-card {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: var(--space-5);
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-subtle);
  color: var(--color-ink-800);
  text-decoration: none;
  transition: background-color var(--duration-fast), border-color var(--duration-fast), box-shadow var(--duration-fast);
}
.time-card:hover {
  background: var(--color-surface-page);
  border-color: var(--color-border-default);
  box-shadow: var(--shadow-md);
  color: var(--color-ink-900);
}
.time-card__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  border-radius: 12px;
  background: var(--color-surface-page);
  color: var(--color-brand-text);
  border: 1px solid var(--color-border-subtle);
}
.time-card__title {
  font-size: var(--text-md);
  font-weight: var(--weight-bold);
  color: var(--color-ink-900);
}
.time-card__desc {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
  line-height: var(--leading-normal);
}

.cities-band {
  margin-top: var(--space-12);
}
.city-pills {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-3);
}
.city-pill {
  display: inline-flex;
  align-items: center;
  gap: 0.4rem;
  min-height: 44px;
  padding: 0 1.15rem;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-pill);
  background: var(--color-surface-page);
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  transition: border-color var(--duration-fast), background-color var(--duration-fast), color var(--duration-fast);
}
.city-pill:hover {
  border-color: var(--color-ink-900);
  background: var(--color-surface-subtle);
  color: var(--color-ink-900);
}
.city-pill.is-active {
  border-color: var(--color-accent-blue);
  background: var(--color-accent-blue);
  color: var(--color-ink-inverse);
}

.ai-promo-band {
  margin-top: var(--space-16);
  background: var(--color-surface-warm);
  border-top: 1px solid var(--color-border-subtle);
}
.ai-promo {
  display: grid;
  grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr);
  align-items: center;
  gap: var(--space-8);
  padding-block: var(--space-12);
}
.ai-promo__copy {
  display: grid;
  gap: var(--space-4);
}
.ai-promo__copy h2 {
  font-family: var(--font-display);
  font-size: clamp(1.5rem, 2.5vw, var(--text-2xl));
  font-weight: var(--weight-bold);
  line-height: 1.25;
  letter-spacing: var(--tracking-display);
}
.ai-promo__copy p {
  color: var(--color-ink-500);
  font-size: var(--text-base);
  line-height: var(--leading-relaxed);
}
.ai-promo__actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-3);
  margin-top: var(--space-1);
}
.ai-promo__preview {
  padding: var(--space-6);
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-page);
  box-shadow: var(--shadow-sm);
}
.ai-promo__preview-label {
  margin-bottom: var(--space-3);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
}
.ai-promo__preview ul {
  display: grid;
  gap: var(--space-3);
  margin: 0;
  padding: 0;
  list-style: none;
}
.ai-promo__preview li {
  display: flex;
  align-items: flex-start;
  gap: var(--space-2);
  padding: var(--space-3);
  border-radius: 10px;
  background: var(--color-brand-subtle);
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.ai-promo__preview li svg {
  flex: none;
  margin-top: 2px;
  color: var(--color-brand-mark);
}

@media (max-width: 960px) {
  .time-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .ai-promo { grid-template-columns: minmax(0, 1fr); }
}
@media (max-width: 520px) {
  .time-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
