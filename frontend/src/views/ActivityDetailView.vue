<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getActivity } from '../api/activities'
import { errorMessage } from '../api/client'
import { createReservation, createWaitlist } from '../api/member'
import ActivityCover from '../components/ActivityCover.vue'
import IconGlyph from '../components/IconGlyph.vue'
import { useAuth } from '../stores/auth'
import type { PublicActivityDetailResponse, PublicActivitySessionResponse } from '../types/api'
import { formatDateTime } from '../utils/format'

type BookingFeedback = { tone: 'success' | 'danger'; message: string }

const route = useRoute()
const router = useRouter()
const auth = useAuth()
const activityId = computed(() => Number(route.params.id))
const detail = ref<PublicActivityDetailResponse | null>(null)
const loadError = ref('')
const loading = ref(false)
const clock = ref(Date.now())
const pendingSession = ref<number | null>(null)
const feedback = ref<BookingFeedback | null>(null)

let activeRequest: AbortController | undefined
let timer: ReturnType<typeof setInterval> | undefined

async function loadDetail(keepCurrent = false) {
  activeRequest?.abort()
  const request = new AbortController()
  activeRequest = request
  const id = activityId.value
  if (!keepCurrent) detail.value = null
  loadError.value = ''
  loading.value = true

  try {
    if (!Number.isSafeInteger(id) || id <= 0) {
      loadError.value = '活动编号无效，请从活动列表重新选择。'
      return
    }
    const result = await getActivity(id, request.signal)
    if (!request.signal.aborted) detail.value = result
  } catch (error) {
    if (!request.signal.aborted) {
      loadError.value = errorMessage(error, '暂时无法加载活动详情，请重试。')
    }
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}

watch(activityId, () => {
  feedback.value = null
  void loadDetail()
}, { immediate: true })

onMounted(() => {
  timer = setInterval(() => { clock.value = Date.now() }, 1000)
})

onUnmounted(() => {
  activeRequest?.abort()
  clearInterval(timer)
})

function bookingRestriction(session: PublicActivitySessionResponse, now: number) {
  if (now >= new Date(session.startTime).getTime()) return '场次已开始'
  if (now >= new Date(session.bookingEndTime).getTime()) return '预约已截止'
  if (now < new Date(session.bookingStartTime).getTime()) return '预约尚未开始'
  return ''
}

function capacityTone(session: PublicActivitySessionResponse) {
  if (session.remainingCapacity === 0) return 'danger'
  return session.remainingCapacity <= 5 ? 'warning' : 'success'
}

function capacityLabel(session: PublicActivitySessionResponse) {
  if (session.remainingCapacity === 0) return '名额已满'
  return session.remainingCapacity <= 5 ? '名额紧张' : '名额充足'
}

async function book(session: PublicActivitySessionResponse) {
  const id = activityId.value
  clock.value = Date.now()
  if (pendingSession.value !== null || loading.value || loadError.value || bookingRestriction(session, clock.value)) {
    return
  }
  pendingSession.value = session.id
  feedback.value = null
  const reserve = session.remainingCapacity > 0
  const action = reserve ? '预约' : '加入候补'

  try {
    if (!auth.initialized) await auth.bootstrap()
    if (activityId.value !== id) return
    if (!auth.user) {
      await router.push({ path: '/login', query: { redirect: route.path } })
      return
    }
    clock.value = Date.now()
    if (bookingRestriction(session, clock.value)) return

    let result: BookingFeedback
    try {
      if (reserve) await createReservation(session.id)
      else await createWaitlist(session.id)
      result = {
        tone: 'success',
        message: reserve ? '预约成功，可在我的活动查看预约记录。' : '已加入候补，可在我的活动查看进度。',
      }
    } catch (error) {
      const reason = errorMessage(error, '请检查网络连接。').replace(/[。！？.!?]+$/, '')
      result = { tone: 'danger', message: action + '未成功。' + reason + '。请查看更新后的场次再重试。' }
    }

    const sameActivity = activityId.value === id && !activeRequest?.signal.aborted
    if (sameActivity) feedback.value = result
    await Promise.allSettled([
      sameActivity ? loadDetail(true) : undefined,
      auth.refreshUnreadCount(),
    ])
  } finally {
    pendingSession.value = null
  }
}
</script>

<template>
  <div class="detail">
    <nav class="detail-crumbs" aria-label="面包屑">
      <RouterLink to="/">发现活动</RouterLink>
      <IconGlyph name="chevron" />
      <span aria-current="page">{{ detail?.title ?? '活动详情' }}</span>
    </nav>

    <h1 v-if="loadError && !detail">无法打开活动</h1>
    <div v-if="loadError" class="notice notice--danger detail-notice" role="alert">
      <p>{{ loadError }}</p>
      <button class="btn btn--secondary" type="button" @click="loadDetail(detail !== null)">重试</button>
    </div>

    <div v-if="loading && !detail" class="detail-layout" aria-busy="true" role="status">
      <span class="sr-only">正在加载活动详情</span>
      <div class="skeleton cover-skeleton" aria-hidden="true"></div>
      <div class="skeleton session-skeleton" aria-hidden="true"></div>
    </div>

    <div v-if="detail" class="detail-layout">
      <article class="detail-main">
        <ActivityCover
          class="detail-cover"
          :cover-url="detail.coverUrl"
          :category-name="detail.categoryName"
          :title="detail.title"
          priority
        />
        <div class="detail-heading">
          <span class="badge badge--neutral">{{ detail.categoryName }}</span>
          <h1>{{ detail.title }}</h1>
          <p v-if="detail.summary" class="summary">{{ detail.summary }}</p>
        </div>

        <section class="detail-section" aria-labelledby="description-title">
          <h2 id="description-title">活动介绍</h2>
          <p class="preserve-lines">{{ detail.description || '活动介绍待公布。' }}</p>
        </section>

        <section class="venue" aria-labelledby="venue-title">
          <h2 id="venue-title"><IconGlyph name="pin" /> 活动地点</h2>
          <h3>{{ detail.venueName }}</h3>
          <p>{{ [detail.city, detail.district, detail.address].filter(Boolean).join(' ') }}</p>
          <p v-if="detail.venueDescription" class="preserve-lines">{{ detail.venueDescription }}</p>
          <p v-if="detail.contactPhone">场馆电话 {{ detail.contactPhone }}</p>
        </section>

        <div class="unsupported">
          <button class="btn btn--secondary" type="button" disabled aria-disabled="true" title="暂未开放">
            关注主办方
          </button>
          <button class="btn btn--secondary" type="button" disabled aria-disabled="true" title="暂未开放">
            <IconGlyph name="heart" /> 收藏活动
          </button>
          <span class="badge badge--neutral">暂未开放</span>
        </div>
      </article>

      <section class="sessions" aria-labelledby="session-title">
        <div class="session-heading">
          <IconGlyph name="calendar" />
          <h2 id="session-title">选择场次</h2>
        </div>
        <div
          v-if="feedback"
          :class="['notice', 'notice--' + feedback.tone, 'session-notice']"
          :role="feedback.tone === 'danger' ? 'alert' : 'status'"
        >
          <p>{{ feedback.message }}</p>
          <RouterLink v-if="feedback.tone === 'success'" to="/me">查看我的活动 →</RouterLink>
        </div>
        <p v-if="detail.sessions.length === 0" class="empty-date">暂无可预约场次，请稍后查看。</p>
        <ol v-else class="session-list">
          <li v-for="session in detail.sessions" :key="session.id" class="session">
            <h3>{{ formatDateTime(session.startTime) }}</h3>
            <p class="end-time">至 {{ formatDateTime(session.endTime) }}</p>
            <span :class="['badge', 'badge--' + capacityTone(session)]">
              {{ capacityLabel(session) }} · 剩余 {{ session.remainingCapacity }} / {{ session.capacity }}
            </span>
            <dl>
              <div>
                <dt>预约开放</dt>
                <dd>{{ formatDateTime(session.bookingStartTime) }}</dd>
              </div>
              <div>
                <dt>预约截止</dt>
                <dd>{{ formatDateTime(session.bookingEndTime) }}</dd>
              </div>
              <div v-if="session.locationDetail">
                <dt>集合地点</dt>
                <dd>{{ session.locationDetail }}</dd>
              </div>
            </dl>
            <button
              :class="['btn', session.remainingCapacity > 0 ? 'btn--primary' : 'btn--secondary']"
              type="button"
              :disabled="Boolean(bookingRestriction(session, clock) || pendingSession !== null || loading || loadError)"
              :aria-busy="pendingSession === session.id"
              @click="book(session)"
            >
              {{
                pendingSession === session.id ? '提交中…' :
                  bookingRestriction(session, clock) ||
                  (session.remainingCapacity > 0 ? '立即预约' : '加入候补')
              }}
            </button>
          </li>
        </ol>
      </section>
    </div>
  </div>
</template>

<style scoped>
.detail {
  max-width: 73rem;
  margin-inline: auto;
  padding: var(--space-6) var(--space-6) var(--space-12);
}

.detail-crumbs,
.session-heading,
.unsupported,
.detail-notice {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-3);
}

.detail-crumbs {
  margin-bottom: var(--space-6);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
  overflow-wrap: anywhere;
}

.detail-crumbs a {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-target-min);
}

.detail-notice {
  justify-content: space-between;
  margin-bottom: var(--space-6);
}

.detail-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(19rem, 23rem);
  gap: var(--space-8);
  align-items: start;
}

.detail-main,
.sessions {
  min-width: 0;
  overflow-wrap: anywhere;
}

.detail-cover,
.cover-skeleton {
  overflow: hidden;
  border-radius: var(--radius-card);
}

.cover-skeleton {
  aspect-ratio: 16 / 9;
}

.session-skeleton {
  height: 21rem;
  border-radius: var(--radius-card);
}

.detail-heading {
  margin-top: var(--space-6);
}

h1 {
  margin-block: var(--space-2) var(--space-3);
  font-size: clamp(2rem, 4vw, var(--text-3xl));
  line-height: var(--leading-tight);
}

h2 {
  font-size: var(--text-lg);
}

h3 {
  font-size: var(--text-base);
}

.summary {
  color: var(--color-ink-700);
  font-size: var(--text-md);
}

.detail-section,
.venue,
.unsupported {
  margin-top: var(--space-6);
}

.detail-section p {
  margin-top: var(--space-2);
}

.venue {
  padding: var(--space-5);
  border-radius: var(--radius-card);
  background: var(--color-surface-subtle);
}

.venue h2 {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}

.venue p {
  margin-top: var(--space-2);
}

.preserve-lines {
  white-space: pre-wrap;
}

.sessions {
  position: sticky;
  top: calc(var(--shell-header-height) + var(--space-6));
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  padding: var(--space-5);
}

.session-heading {
  gap: var(--space-2);
}

.session-heading svg {
  color: var(--color-brand-text);
}

.session-list {
  list-style: none;
  margin: var(--space-4) 0 0;
  padding: 0;
}

.session {
  padding-block: var(--space-4);
  border-top: 1px solid var(--color-border-subtle);
}

.session:last-child {
  padding-bottom: 0;
}

.session h3 {
  font-size: var(--text-md);
}

.end-time,
.empty-date,
dt {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.empty-date,
.session-notice,
.session .badge {
  margin-top: var(--space-3);
}

.session-notice a {
  display: inline-flex;
  align-items: center;
  min-height: var(--touch-target-min);
}

dl {
  display: grid;
  gap: var(--space-2);
  margin-block: var(--space-3) var(--space-4);
  font-size: var(--text-sm);
}

dl > div {
  display: grid;
  grid-template-columns: 4.25rem minmax(0, 1fr);
  gap: var(--space-2);
}

dd {
  margin: 0;
}

.session .btn {
  width: 100%;
}

@media (max-width: 959px) {
  .detail-layout {
    grid-template-columns: minmax(0, 1fr);
    gap: var(--space-6);
  }

  .sessions {
    position: static;
  }
}

@media (max-width: 520px) {
  .detail {
    padding-inline: var(--space-4);
  }
}
</style>
