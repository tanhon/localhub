<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getActivity, listActivities } from '../api/activities'
import { errorMessage } from '../api/client'
import { createReservation, createWaitlist } from '../api/member'
import ActivityCard from '../components/ActivityCard.vue'
import ActivityCover from '../components/ActivityCover.vue'
import IconGlyph from '../components/IconGlyph.vue'
import { useAuth } from '../stores/auth'
import type {
  HotCommandKind,
  PublicActivityDetailResponse,
  PublicActivityListItemResponse,
  PublicActivitySessionResponse,
} from '../types/api'
import { formatDateTime } from '../utils/format'
import {
  executeHotCommand,
  isHotSessionConflictError,
  isSoldOutFailureReason,
  listPendingHotCommands,
  recheckHotCommand,
  type HotCommandOutcome,
  type PendingHotCommand,
} from '../utils/hotCommands'

type BookingFeedback = {
  tone: 'success' | 'danger' | 'info'
  message: string
  waitlistSessionId?: number
}

const route = useRoute()
const router = useRouter()
const auth = useAuth()
const activityId = computed(() => Number(route.params.id))
const detail = ref<PublicActivityDetailResponse | null>(null)
const related = ref<PublicActivityListItemResponse[]>([])
const relatedHeading = ref('更多同类活动')
const loadError = ref('')
const loading = ref(false)
const clock = ref(Date.now())
const pendingSession = ref<number | null>(null)
const pendingLabel = ref('提交中…')
const recheckingSession = ref<number | null>(null)
const pendingConfirmBySession = ref<Record<number, PendingHotCommand>>({})
const feedback = ref<BookingFeedback | null>(null)

let activeRequest: AbortController | undefined
let hotRequest: AbortController | undefined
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
    if (!request.signal.aborted) {
      detail.value = result
      syncPendingConfirmations(result)
      if (!keepCurrent) void loadRelated(result, request.signal)
    }
  } catch (error) {
    if (!request.signal.aborted) {
      loadError.value = errorMessage(error, '暂时无法加载活动详情，请重试。')
    }
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}

async function loadRelated(activity: PublicActivityDetailResponse, signal: AbortSignal) {
  try {
    const sameCatCity = await listActivities(
      { categoryId: activity.categoryId, city: activity.city || undefined, pageNum: 1, pageSize: 5 },
      signal,
    )
    if (signal.aborted) return
    let items = (sameCatCity?.records ?? []).filter((item) => item.id !== activity.id)
    if (items.length > 0) {
      relatedHeading.value = `更多${activity.categoryName}活动`
      related.value = items.slice(0, 4)
      return
    }
    if (activity.city) {
      const sameCity = await listActivities({ city: activity.city, pageNum: 1, pageSize: 5 }, signal)
      if (signal.aborted) return
      items = (sameCity?.records ?? []).filter((item) => item.id !== activity.id)
      if (items.length > 0) {
        relatedHeading.value = `更多${activity.city}活动`
        related.value = items.slice(0, 4)
        return
      }
    }
    const sameCat = await listActivities({ categoryId: activity.categoryId, pageNum: 1, pageSize: 5 }, signal)
    if (signal.aborted) return
    relatedHeading.value = `更多${activity.categoryName}活动`
    related.value = (sameCat?.records ?? []).filter((item) => item.id !== activity.id).slice(0, 4)
  } catch {
    if (!signal.aborted) related.value = []
  }
}

const nextSessionText = computed(() => {
  const first = detail.value?.sessions[0]
  return first ? formatDateTime(first.startTime) : '场次排期更新中'
})

const venueInitial = computed(() => {
  const name = detail.value?.venueName?.trim()
  return name ? name.slice(0, 1).toUpperCase() : '场'
})

watch(activityId, () => {
  hotRequest?.abort()
  feedback.value = null
  related.value = []
  pendingConfirmBySession.value = {}
  void loadDetail()
}, { immediate: true })

watch(() => auth.user?.id, () => {
  if (detail.value) syncPendingConfirmations(detail.value)
})

onMounted(() => {
  timer = setInterval(() => { clock.value = Date.now() }, 1000)
})

onUnmounted(() => {
  activeRequest?.abort()
  hotRequest?.abort()
  clearInterval(timer)
})

function syncPendingConfirmations(activity: PublicActivityDetailResponse) {
  const userId = auth.user?.id
  if (!userId) {
    pendingConfirmBySession.value = {}
    return
  }
  const sessionIds = new Set(activity.sessions.map((s) => s.id))
  const next: Record<number, PendingHotCommand> = {}
  const autoResume: PendingHotCommand[] = []
  for (const record of listPendingHotCommands(userId)) {
    if (!sessionIds.has(record.sessionId)) continue
    if (record.type !== 'RESERVE' && record.type !== 'JOIN_WAITLIST') continue
    next[record.sessionId] = record
    if (record.status === 'ACCEPTED') autoResume.push(record)
  }
  pendingConfirmBySession.value = next
  const firstAccepted = autoResume[0]
  if (firstAccepted && pendingSession.value === null && recheckingSession.value === null) {
    void recheckSession(firstAccepted)
  }
}

function bookingRestriction(session: PublicActivitySessionResponse, now: number) {
  if (now >= new Date(session.startTime).getTime()) return '场次已开始'
  if (now >= new Date(session.bookingEndTime).getTime()) return '预约已截止'
  if (now < new Date(session.bookingStartTime).getTime()) return '预约尚未开始'
  if (session.hotMode && session.hotPaused) return '场次信息调整中，暂不可预约'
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

function formatHotOutcome(
  sessionId: number,
  kind: HotCommandKind,
  outcome: HotCommandOutcome,
): BookingFeedback {
  const reserve = kind === 'RESERVE'
  const action = reserve ? '预约' : '加入候补'
  if (outcome.outcome === 'SUCCEEDED') {
    const next = { ...pendingConfirmBySession.value }
    delete next[sessionId]
    pendingConfirmBySession.value = next
    return {
      tone: 'success',
      message: reserve ? '预约成功，可在我的活动查看预约记录。' : '已加入候补，可在我的活动查看进度。',
    }
  }
  if (outcome.outcome === 'FAILED') {
    const next = { ...pendingConfirmBySession.value }
    delete next[sessionId]
    pendingConfirmBySession.value = next
    const rawReason = (outcome.response.reason || '请查看更新后的场次再重试').replace(/[。！？.!?]+$/, '')
    const soldOut = reserve && isSoldOutFailureReason(rawReason)
    return {
      tone: 'danger',
      message: soldOut
        ? `当前场次名额刚刚约满（${rawReason}），可直接加入候补排队。`
        : `${action}未成功。${rawReason}。请查看更新后的场次再重试。`,
      waitlistSessionId: soldOut ? sessionId : undefined,
    }
  }
  if (auth.user) {
    const existing = listPendingHotCommands(auth.user.id).find((item) => item.requestId === outcome.requestId)
    if (existing) {
      pendingConfirmBySession.value = { ...pendingConfirmBySession.value, [sessionId]: existing }
    }
  }
  return {
    tone: 'info',
    message: `${action}结果仍在确认中，已为你保留本次申请，点击下方「重新查询结果」可继续核实。`,
  }
}

async function recheckSession(record: PendingHotCommand) {
  const id = activityId.value
  if (recheckingSession.value !== null || pendingSession.value !== null) return
  recheckingSession.value = record.sessionId
  hotRequest?.abort()
  const controller = new AbortController()
  hotRequest = controller
  try {
    const outcome = await recheckHotCommand(record, { signal: controller.signal })
    if (controller.signal.aborted || activityId.value !== id) return
    feedback.value = formatHotOutcome(record.sessionId, record.type, outcome)
    if (outcome.outcome !== 'PENDING_CONFIRM') {
      await Promise.allSettled([loadDetail(true), auth.refreshUnreadCount()])
    }
  } catch (error) {
    if (!controller.signal.aborted && activityId.value === id) {
      feedback.value = { tone: 'danger', message: errorMessage(error, '查询申请结果失败，请稍后重试。') }
    }
  } finally {
    if (!controller.signal.aborted) recheckingSession.value = null
  }
}

async function quickJoinWaitlist(sessionId: number) {
  const target = detail.value?.sessions.find((s) => s.id === sessionId)
  if (target) await book(target, true)
}

async function book(session: PublicActivitySessionResponse, forceWaitlist = false) {
  const id = activityId.value
  clock.value = Date.now()
  if (
    pendingSession.value !== null ||
    recheckingSession.value !== null ||
    loading.value ||
    loadError.value ||
    bookingRestriction(session, clock.value)
  ) {
    return
  }
  pendingSession.value = session.id
  pendingLabel.value = session.hotMode ? '正在确认名额…' : '提交中…'
  feedback.value = null
  const reserve = !forceWaitlist && session.remainingCapacity > 0
  const action = reserve ? '预约' : '加入候补'
  const hotKind: HotCommandKind = reserve ? 'RESERVE' : 'JOIN_WAITLIST'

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
    const runHot = async () => {
      pendingLabel.value = '正在确认名额…'
      hotRequest?.abort()
      const controller = new AbortController()
      hotRequest = controller
      const outcome = await executeHotCommand(
        { userId: auth.user!.id, sessionId: session.id, type: hotKind },
        { signal: controller.signal },
      )
      return formatHotOutcome(session.id, hotKind, outcome)
    }

    try {
      if (session.hotMode) {
        result = await runHot()
      } else {
        try {
          if (reserve) await createReservation(session.id)
          else await createWaitlist(session.id)
          result = {
            tone: 'success',
            message: reserve ? '预约成功，可在我的活动查看预约记录。' : '已加入候补，可在我的活动查看进度。',
          }
        } catch (syncError) {
          if (isHotSessionConflictError(syncError)) {
            result = await runHot()
          } else {
            throw syncError
          }
        }
      }
    } catch (error) {
      if (hotRequest?.signal.aborted) return
      const reason = errorMessage(error, '请检查网络连接。').replace(/[。！？.!?]+$/, '')
      const soldOut = reserve && isSoldOutFailureReason(reason)
      result = {
        tone: 'danger',
        message: soldOut
          ? `当前场次名额刚刚约满（${reason}），可直接加入候补排队。`
          : action + '未成功。' + reason + '。请查看更新后的场次再重试。',
        waitlistSessionId: soldOut ? session.id : undefined,
      }
    }

    const sameActivity = activityId.value === id && !activeRequest?.signal.aborted
    if (sameActivity) feedback.value = result
    await Promise.allSettled([
      sameActivity && result.tone !== 'info' ? loadDetail(true) : undefined,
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
      <RouterLink to="/">首页</RouterLink>
      <span aria-hidden="true">/</span>
      <RouterLink to="/events">全部活动</RouterLink>
      <span aria-hidden="true">/</span>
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

    <div v-if="detail" class="detail-hero-stage" :class="{ 'detail-hero-stage--photo': Boolean(detail.coverUrl) }">
      <img
        v-if="detail.coverUrl"
        class="detail-hero-stage__bg"
        :src="detail.coverUrl"
        alt=""
        aria-hidden="true"
      />
      <div class="detail-hero-stage__scrim" aria-hidden="true" />
      <ActivityCover
        class="detail-hero-stage__poster"
        :cover-url="detail.coverUrl"
        :category-name="detail.categoryName"
        :title="detail.title"
        priority
      />
    </div>

    <div v-if="detail" class="detail-layout">
      <article class="detail-main">
        <div class="detail-heading">
          <div class="detail-heading__top">
            <span class="badge badge--neutral">{{ detail.categoryName }}</span>
            <div class="detail-quick-actions">
              <button
                class="icon-circle-btn"
                type="button"
                disabled
                aria-disabled="true"
                aria-label="收藏活动（暂未开放）"
                title="暂未开放"
              >
                <IconGlyph name="heart" :size="18" />
              </button>
              <button
                class="icon-circle-btn"
                type="button"
                disabled
                aria-disabled="true"
                aria-label="分享活动（暂未开放）"
                title="暂未开放"
              >
                <IconGlyph name="share" :size="18" />
              </button>
            </div>
          </div>
          <h1>{{ detail.title }}</h1>
          <p v-if="detail.summary" class="summary">{{ detail.summary }}</p>
        </div>

        <div class="organizer-card">
          <span class="organizer-card__avatar" aria-hidden="true">{{ venueInitial }}</span>
          <div class="organizer-card__body">
            <p class="organizer-card__label">活动场馆</p>
            <p class="organizer-card__name">{{ detail.venueName }}</p>
            <p class="organizer-card__meta">{{ [detail.city, detail.district].filter(Boolean).join(' · ') }}</p>
          </div>
          <button class="btn btn--secondary btn--pill" type="button" disabled aria-disabled="true" title="暂未开放">
            关注主办方
          </button>
        </div>

        <section class="detail-highlights" aria-label="活动时间与地点概览">
          <div class="highlight-item">
            <span class="highlight-item__icon" aria-hidden="true"><IconGlyph name="calendar" :size="18" /></span>
            <div>
              <h2>活动时间</h2>
              <p>{{ nextSessionText }}</p>
            </div>
          </div>
          <div class="highlight-item">
            <span class="highlight-item__icon" aria-hidden="true"><IconGlyph name="pin" :size="18" /></span>
            <div>
              <h2>活动地点</h2>
              <p>{{ detail.venueName }} · {{ [detail.city, detail.district, detail.address].filter(Boolean).join(' ') }}</p>
            </div>
          </div>
        </section>

        <section class="detail-section" aria-labelledby="description-title">
          <h2 id="description-title">活动介绍</h2>
          <p class="preserve-lines">{{ detail.description || '活动介绍待公布。' }}</p>
        </section>

        <section class="venue" aria-labelledby="venue-title">
          <h2 id="venue-title"><IconGlyph name="pin" /> 场馆与交通信息</h2>
          <h3>{{ detail.venueName }}</h3>
          <p>{{ [detail.city, detail.district, detail.address].filter(Boolean).join(' ') }}</p>
          <p v-if="detail.venueDescription" class="preserve-lines">{{ detail.venueDescription }}</p>
          <p v-if="detail.contactPhone">场馆电话：{{ detail.contactPhone }}</p>
        </section>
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
          <button
            v-else-if="feedback.waitlistSessionId"
            type="button"
            class="btn btn--secondary btn--sm session-notice__cta"
            :disabled="pendingSession !== null || recheckingSession !== null"
            @click="quickJoinWaitlist(feedback.waitlistSessionId)"
          >
            一键加入候补
          </button>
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
            <div
              v-if="pendingConfirmBySession[session.id]"
              class="session-pending"
              role="status"
            >
              <p>上次申请仍在确认中，已为你保留记录。</p>
              <button
                type="button"
                class="btn btn--secondary"
                :disabled="recheckingSession !== null || pendingSession !== null"
                :aria-busy="recheckingSession === session.id"
                @click="recheckSession(pendingConfirmBySession[session.id]!)"
              >
                {{ recheckingSession === session.id ? '正在查询结果…' : '重新查询结果' }}
              </button>
            </div>
            <button
              v-else
              :class="['btn', session.remainingCapacity > 0 ? 'btn--primary' : 'btn--secondary']"
              type="button"
              :disabled="Boolean(bookingRestriction(session, clock) || pendingSession !== null || recheckingSession !== null || loading || loadError)"
              :aria-busy="pendingSession === session.id"
              @click="book(session)"
            >
              {{
                pendingSession === session.id ? pendingLabel :
                  bookingRestriction(session, clock) ||
                  (session.remainingCapacity > 0 ? '立即预约' : '加入候补')
              }}
            </button>
          </li>
        </ol>
        <p class="session-help">
          <RouterLink to="/help">查看报名与候补常见问题 →</RouterLink>
        </p>
      </section>
    </div>

    <section v-if="detail && related.length" class="related-section" aria-labelledby="related-title">
      <div class="related-head">
        <h2 id="related-title">{{ relatedHeading }}</h2>
        <RouterLink
          class="related-more"
          :to="{ path: '/events', query: { categoryId: detail.categoryId, city: detail.city || undefined } }"
        >
          <span>查看全部</span>
          <IconGlyph name="chevron" :size="16" />
        </RouterLink>
      </div>
      <div class="related-grid">
        <ActivityCard v-for="item in related" :key="item.id" :activity="item" />
      </div>
    </section>
  </div>
</template>

<style scoped>
.detail {
  max-width: var(--container-max-width);
  margin-inline: auto;
  padding: var(--space-4) clamp(1rem, 2.5vw, 1.5rem) var(--space-12);
}

.detail-crumbs,
.session-heading,
.unsupported,
.detail-notice {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2);
}

.detail-crumbs {
  margin-bottom: var(--space-5);
  min-height: 44px;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
  overflow-wrap: anywhere;
}

.detail-crumbs a {
  display: inline-flex;
  align-items: center;
  color: var(--color-link);
  text-decoration: none;
}

.detail-crumbs a:hover {
  text-decoration: underline;
}

.detail-notice {
  justify-content: space-between;
  margin-bottom: var(--space-6);
}

.detail-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(20rem, 24rem);
  gap: var(--space-10);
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
  aspect-ratio: 2 / 1;
}

.session-skeleton {
  height: 21rem;
  border-radius: var(--radius-card);
}

.detail-hero-stage {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: var(--space-8);
  padding: clamp(0.9rem, 2vw, 1.5rem);
  border-radius: var(--radius-card);
  background: linear-gradient(135deg, #251346 0%, #3d1d66 55%, #1e0a3c 100%);
  overflow: hidden;
}

.detail-hero-stage__bg {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: cover;
  filter: blur(28px) saturate(1.18);
  transform: scale(1.14);
  opacity: 0.6;
}

.detail-hero-stage__scrim {
  position: absolute;
  inset: 0;
  background: radial-gradient(circle at center, rgba(30, 10, 60, 0.14) 0%, rgba(30, 10, 60, 0.62) 100%);
}

.detail-hero-stage__poster {
  position: relative;
  z-index: 1;
  width: 100%;
  max-width: 820px;
  border-radius: var(--radius-card);
  box-shadow: 0 18px 44px rgba(14, 7, 30, 0.42);
}

.detail-heading {
  margin-top: 0;
}

.detail-heading__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
}

.detail-quick-actions {
  display: inline-flex;
  align-items: center;
  gap: 0.5rem;
}

.icon-circle-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 38px;
  height: 38px;
  border: 1px solid var(--color-border-subtle);
  border-radius: 50%;
  background: var(--color-surface-card);
  color: var(--color-ink-500);
  cursor: not-allowed;
  opacity: 0.62;
}

.organizer-card {
  display: flex;
  align-items: center;
  gap: 0.9rem;
  margin-top: var(--space-6);
  padding: 1rem 1.2rem;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-subtle);
}

.organizer-card__avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 44px;
  height: 44px;
  border-radius: 50%;
  background: var(--color-ink-900);
  color: #ffffff;
  font-size: 1rem;
  font-weight: var(--weight-bold);
  flex-shrink: 0;
}

.organizer-card__body {
  min-width: 0;
  flex: 1;
}

.organizer-card__label {
  margin: 0;
  color: var(--color-ink-500);
  font-size: 0.75rem;
  font-weight: var(--weight-semibold);
}

.organizer-card__name {
  margin: 0.1rem 0 0;
  color: var(--color-ink-900);
  font-size: var(--text-base);
  font-weight: var(--weight-bold);
}

.organizer-card__meta {
  margin: 0.1rem 0 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

.detail-highlights {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-4);
  margin-top: var(--space-6);
  padding-block: var(--space-5);
  border-top: 1px solid var(--color-border-subtle);
  border-bottom: 1px solid var(--color-border-subtle);
}

.highlight-item {
  display: flex;
  align-items: flex-start;
  gap: 0.75rem;
}

.highlight-item__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: var(--color-surface-muted);
  color: var(--color-ink-800);
  flex-shrink: 0;
}

.highlight-item h2 {
  margin: 0;
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
  color: var(--color-ink-900);
}

.highlight-item p {
  margin: 0.2rem 0 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  line-height: 1.45;
}

.related-section {
  margin-top: var(--space-12);
  padding-top: var(--space-8);
  border-top: 1px solid var(--color-border-subtle);
}

.related-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  margin-bottom: var(--space-5);
}

.related-head h2 {
  margin: 0;
  font-size: clamp(1.25rem, 2vw, var(--text-xl));
}

.related-more {
  display: inline-flex;
  align-items: center;
  gap: 0.2rem;
  color: var(--color-link);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-decoration: none;
}

.related-more:hover {
  text-decoration: underline;
}

.related-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 1.5rem;
}

h1 {
  margin-block: var(--space-3) var(--space-3);
  color: var(--color-ink-900);
  font-family: var(--font-display);
  font-size: clamp(1.85rem, 3.6vw, var(--text-3xl));
  font-weight: var(--weight-bold);
  line-height: var(--leading-tight);
  letter-spacing: var(--tracking-display);
}

h2 {
  color: var(--color-ink-900);
  font-family: var(--font-display);
  font-size: 1.35rem;
  font-weight: var(--weight-bold);
  letter-spacing: var(--tracking-display);
}

h3 {
  color: var(--color-ink-800);
  font-family: var(--font-sans);
  font-size: var(--text-base);
  font-weight: var(--weight-semibold);
}

.summary {
  color: var(--color-ink-700);
  font-size: var(--text-md);
  line-height: var(--leading-normal);
}

.detail-section,
.venue,
.unsupported {
  margin-top: var(--space-8);
}

.detail-section p {
  margin-top: var(--space-3);
  color: var(--color-ink-700);
  line-height: 1.75;
}

.venue {
  padding: var(--space-6);
  border: 1px solid var(--color-border-subtle);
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
  background: var(--color-surface-card);
  box-shadow: var(--shadow-sm);
  padding: var(--space-6);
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
  font-variant-numeric: tabular-nums;
}

.end-time,
.empty-date,
dt {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
  font-variant-numeric: tabular-nums;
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

.session-notice__cta {
  margin-top: var(--space-3);
}

.session-pending {
  display: grid;
  gap: var(--space-2);
  padding: var(--space-3);
  border: 1px solid var(--color-info-border);
  border-radius: var(--radius-well);
  background: var(--color-info-bg);
  color: var(--color-info-text);
  font-size: var(--text-sm);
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
  font-variant-numeric: tabular-nums;
}

.session .btn {
  width: 100%;
}

.session-help {
  margin-top: var(--space-5);
  padding-top: var(--space-4);
  border-top: 1px solid var(--color-border-subtle);
  text-align: center;
  font-size: var(--text-sm);
}

.session-help a {
  color: var(--color-link);
  font-weight: var(--weight-semibold);
  text-decoration: none;
}

.session-help a:hover {
  text-decoration: underline;
}

@media (max-width: 959px) {
  .detail-layout {
    grid-template-columns: minmax(0, 1fr);
    gap: var(--space-6);
  }

  .sessions {
    position: static;
  }

  .related-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 640px) {
  .detail-highlights {
    grid-template-columns: 1fr;
  }

  .organizer-card {
    flex-wrap: wrap;
  }
}

@media (max-width: 520px) {
  .detail {
    padding-inline: var(--space-4);
  }

  .related-grid {
    grid-template-columns: 1fr;
  }
}
</style>
