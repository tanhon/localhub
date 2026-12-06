<script setup lang="ts">
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { errorMessage } from '../api/client'
import {
  cancelReservation,
  cancelWaitlist,
  listNotifications,
  listReservations,
  listWaitlists,
  markNotificationRead,
} from '../api/member'
import ConfirmDialog from '../components/ConfirmDialog.vue'
import IconGlyph from '../components/IconGlyph.vue'
import PaginationBar from '../components/PaginationBar.vue'
import { useAuth } from '../stores/auth'
import type {
  NotificationListItemResponse,
  PageResponse,
  ReservationListItemResponse,
  ReservationStatus,
  WaitlistListItemResponse,
  WaitlistStatus,
} from '../types/api'
import { formatDateTime, formatSessionTime, statusLabel, statusTone } from '../utils/format'

const tabs = [
  { id: 'reservations', label: '我的预约', empty: '暂无预约' },
  { id: 'waitlists', label: '我的候补', empty: '暂无候补' },
  { id: 'notifications', label: '站内通知', empty: '暂无通知' },
] as const

type Tab = (typeof tabs)[number]['id']
type MemberPage =
  | { tab: 'reservations'; data: PageResponse<ReservationListItemResponse> }
  | { tab: 'waitlists'; data: PageResponse<WaitlistListItemResponse> }
  | { tab: 'notifications'; data: PageResponse<NotificationListItemResponse> }

const reservationStatuses: ReservationStatus[] = ['CONFIRMED', 'COMPLETED', 'CANCELLED']
const waitlistStatuses: WaitlistStatus[] = ['WAITING', 'SUCCESS', 'FAILED', 'CANCELLED', 'EXPIRED']
const route = useRoute()
const router = useRouter()
const auth = useAuth()
const selected = computed(() => tabs.find((tab) => tab.id === route.query.tab) ?? tabs[0])
const activeTab = computed(() => selected.value.id)
const tablist = ref<HTMLElement>()
const filters = reactive({
  reservations: '' as '' | ReservationStatus,
  waitlists: '' as '' | WaitlistStatus,
  notifications: '' as '' | '0' | '1',
})
const pages = reactive({ reservations: 1, waitlists: 1, notifications: 1 })
const activeFilter = computed(() => filters[activeTab.value])
const activePage = computed(() => pages[activeTab.value])
const result = ref<MemberPage>()
const reload = ref(0)
const loading = ref(false)
const listError = ref('')
const feedback = ref<{ tone: 'success' | 'danger'; text: string }>()
const confirmation = ref<{ tab: 'reservations' | 'waitlists'; id: number; title: string; trigger: HTMLElement }>()
const cancelling = ref(false)
const markingId = ref<number>()

watch([activeTab, activeFilter, activePage, reload], async ([tab, , pageNum], _previous, onCleanup) => {
  const controller = new AbortController()
  const { signal } = controller
  onCleanup(() => controller.abort())
  loading.value = true
  listError.value = ''

  try {
    const paging = { pageNum, pageSize: 10 }
    let response: MemberPage
    if (tab === 'reservations') {
      const data = await listReservations({ ...paging, status: filters.reservations || undefined }, signal)
      response = { tab, data }
    } else if (tab === 'waitlists') {
      const data = await listWaitlists({ ...paging, status: filters.waitlists || undefined }, signal)
      response = { tab, data }
    } else {
      const isRead = filters.notifications === '' ? undefined : filters.notifications === '0' ? 0 : 1
      const data = await listNotifications({ ...paging, isRead }, signal)
      response = { tab, data }
    }
    if (signal.aborted) return
    const lastPage = Math.max(1, response.data.totalPages)
    if (pageNum > lastPage) {
      pages[tab] = lastPage
      return
    }
    result.value = response
  } catch (error) {
    if (!signal.aborted) listError.value = errorMessage(error, '加载记录失败，请重试。')
  } finally {
    if (!signal.aborted) loading.value = false
  }
}, { immediate: true })

function changeTab(tab: Tab) {
  if (tab === activeTab.value) return
  feedback.value = undefined
  void router.replace({ query: { ...route.query, tab: tab === 'reservations' ? undefined : tab } })
}

function moveTab(event: KeyboardEvent, index: number) {
  let nextIndex: number
  switch (event.key) {
    case 'ArrowLeft': nextIndex = (index + tabs.length - 1) % tabs.length; break
    case 'ArrowRight': nextIndex = (index + 1) % tabs.length; break
    case 'Home': nextIndex = 0; break
    case 'End': nextIndex = tabs.length - 1; break
    default: return
  }
  const next = tabs[nextIndex]
  if (!next) return
  event.preventDefault()
  tablist.value?.querySelector<HTMLElement>(`#member-tab-${next.id}`)?.focus()
  changeTab(next.id)
}

function setFilter(event: Event) {
  const { value } = event.target as HTMLSelectElement
  const tab = activeTab.value
  if (tab === 'reservations') filters.reservations = value as typeof filters.reservations
  else if (tab === 'waitlists') filters.waitlists = value as typeof filters.waitlists
  else filters.notifications = value as typeof filters.notifications
  pages[tab] = 1
}

function askCancellation(tab: 'reservations' | 'waitlists', id: number, title: string, event: MouseEvent) {
  const trigger = event.currentTarget as HTMLElement
  trigger.focus()
  confirmation.value = { tab, id, title, trigger }
}

async function refreshAfterAction(trigger: HTMLElement) {
  reload.value += 1
  await nextTick()
  if (!trigger.isConnected && document.activeElement === document.body) {
    document.getElementById(`member-panel-${activeTab.value}`)?.focus()
  }
}

async function confirmCancellation() {
  const item = confirmation.value
  if (!item || cancelling.value) return
  const kind = item.tab === 'reservations' ? '预约' : '候补'
  cancelling.value = true
  feedback.value = undefined
  try {
    if (item.tab === 'reservations') await cancelReservation(item.id)
    else await cancelWaitlist(item.id)
    feedback.value = { tone: 'success', text: `已取消${kind}。` }
  } catch (error) {
    feedback.value = { tone: 'danger', text: errorMessage(error, `取消${kind}失败，请刷新列表后重试。`) }
  } finally {
    cancelling.value = false
    confirmation.value = undefined
  }
  await nextTick()
  if (feedback.value?.tone === 'success' && activeTab.value === item.tab) await refreshAfterAction(item.trigger)
}

async function markRead(id: number, event: MouseEvent) {
  if (markingId.value !== undefined) return
  const trigger = event.currentTarget as HTMLElement
  markingId.value = id
  feedback.value = undefined
  try {
    await markNotificationRead(id)
  } catch (error) {
    feedback.value = { tone: 'danger', text: errorMessage(error, '标记已读失败，请重试。') }
    return
  } finally {
    markingId.value = undefined
  }
  await Promise.allSettled([
    auth.refreshUnreadCount(),
    activeTab.value === 'notifications' ? refreshAfterAction(trigger) : undefined,
  ])
}
</script>

<template>
  <div class="member-center">
    <h1>我的活动</h1>
    <div ref="tablist" class="member-tabs" role="tablist" aria-label="我的活动">
      <button
        v-for="(tab, index) in tabs"
        :id="`member-tab-${tab.id}`"
        :key="tab.id"
        class="member-tab btn btn--ghost"
        type="button"
        role="tab"
        :aria-selected="activeTab === tab.id"
        :aria-controls="`member-panel-${tab.id}`"
        :tabindex="activeTab === tab.id ? 0 : -1"
        @click="changeTab(tab.id)"
        @keydown="moveTab($event, index)"
      >
        {{ tab.label }}
      </button>
    </div>

    <p v-if="feedback" class="notice" :class="`notice--${feedback.tone}`" :role="feedback.tone === 'danger' ? 'alert' : 'status'">
      {{ feedback.text }}
    </p>

    <section
      v-for="tab in tabs"
      v-show="activeTab === tab.id"
      :id="`member-panel-${tab.id}`"
      :key="tab.id"
      :aria-labelledby="`member-tab-${tab.id}`"
      role="tabpanel"
      tabindex="0"
    >
      <template v-if="activeTab === tab.id">
        <div class="member-toolbar">
          <label :for="`member-filter-${tab.id}`">{{ activeTab === 'notifications' ? '阅读状态' : '状态' }}</label>
          <select :id="`member-filter-${tab.id}`" :value="activeFilter" @change="setFilter">
            <option value="">全部</option>
            <template v-if="activeTab === 'notifications'">
              <option value="0">未读</option>
              <option value="1">已读</option>
            </template>
            <option v-for="status in (activeTab === 'reservations' ? reservationStatuses : activeTab === 'waitlists' ? waitlistStatuses : [])" :key="status" :value="status">
              {{ statusLabel(status) }}
            </option>
          </select>
        </div>

        <div v-if="loading" role="status" class="member-list">
          <span class="sr-only">正在加载记录…</span>
          <div v-for="slot in 2" :key="slot" class="skeleton member-skeleton" aria-hidden="true"></div>
        </div>
        <div v-else-if="listError" role="alert" class="notice notice--danger member-error">
          <p>{{ listError }}</p>
          <button type="button" class="btn btn--secondary" @click="reload += 1">重试</button>
        </div>
        <template v-else-if="result?.tab === activeTab">
          <div v-if="!result.data.records.length" class="member-empty">
            <p>{{ activeFilter ? '没有符合当前筛选条件的记录' : selected.empty }}</p>
            <RouterLink v-if="!activeFilter && activeTab !== 'notifications'" class="btn btn--secondary" to="/">发现活动</RouterLink>
          </div>
          <ul v-else-if="result.tab === 'notifications'" class="member-list">
            <li v-for="item in result.data.records" :key="item.id" class="member-row">
              <div class="member-row-main">
                <div class="member-row-title">
                  <h2>{{ item.title }}</h2>
                  <span class="badge" :class="item.isRead === 0 ? 'badge--info' : 'badge--terminal'">
                    {{ item.isRead === 0 ? '未读' : '已读' }}
                  </span>
                </div>
                <p class="notification-content">{{ item.content }}</p>
                <p class="member-meta">
                  <time :datetime="item.occurredAt || item.createdAt">{{ formatDateTime(item.occurredAt || item.createdAt) }}</time>
                </p>
              </div>
              <button
                v-if="item.isRead === 0"
                type="button"
                class="btn btn--secondary member-action"
                :disabled="markingId !== undefined"
                :aria-busy="markingId === item.id || undefined"
                @click="markRead(item.id, $event)"
              >
                {{ markingId === item.id ? '正在标记…' : '标为已读' }}
              </button>
            </li>
          </ul>
          <ul v-else class="member-list">
            <li v-for="item in result.data.records" :key="item.id" class="member-row">
              <div class="member-row-main">
                <div class="member-row-title">
                  <h2><RouterLink :to="`/activities/${item.activityId}`">{{ item.activityTitle }}</RouterLink></h2>
                  <span class="badge" :class="`badge--${statusTone(item.status)}`">{{ statusLabel(item.status) }}</span>
                </div>
                <p class="member-meta">
                  <span><IconGlyph name="calendar" /> {{ formatSessionTime(item.startTime, item.endTime) }}</span>
                  <span v-if="item.venueName"><IconGlyph name="pin" /> {{ item.venueName }}</span>
                </p>
                <template v-if="'joinedAt' in item">
                  <p class="member-meta">加入候补于 {{ formatDateTime(item.joinedAt) }}</p>
                  <p v-if="item.reservationOrderId" class="member-meta">
                    预约订单号 <span class="order-id">{{ item.reservationOrderId }}</span>
                  </p>
                  <p v-if="item.failureReason" class="member-detail">{{ item.failureReason }}</p>
                  <p v-if="item.statusHint && item.statusHint !== item.failureReason" class="member-detail">{{ item.statusHint }}</p>
                </template>
                <p v-else class="member-meta">
                  {{ item.cancelledAt ? '取消于' : '预约于' }} {{ formatDateTime(item.cancelledAt || item.reservedAt) }}
                </p>
              </div>
              <button
                v-if="item.status === 'CONFIRMED' || item.status === 'WAITING'"
                type="button"
                class="btn btn--secondary member-action"
                @click="askCancellation(result.tab, item.id, item.activityTitle, $event)"
              >
                {{ result.tab === 'reservations' ? '取消预约' : '取消候补' }}
              </button>
            </li>
          </ul>
          <PaginationBar :page="result.data.pageNum" :total-pages="result.data.totalPages" @change="pages[activeTab] = $event" />
        </template>
      </template>
    </section>

    <ConfirmDialog
      v-if="confirmation"
      :title="confirmation.tab === 'reservations' ? '取消预约？' : '取消候补？'"
      :message="confirmation.tab === 'reservations'
        ? `取消后将释放「${confirmation.title}」的预约名额。若还想参加，需要重新预约。`
        : `退出「${confirmation.title}」的候补队列后会失去当前顺位，重新加入时需要重新排队。`"
      :confirm-label="confirmation.tab === 'reservations' ? '确认取消预约' : '确认取消候补'"
      :busy="cancelling"
      @dismiss="confirmation = undefined"
      @confirm="confirmCancellation"
    />
  </div>
</template>

<style scoped>
.member-center {
  max-width: 60rem;
  margin-inline: auto;
  padding: clamp(var(--space-6), 5vw, var(--space-12)) var(--space-4);
}

.member-center h1 {
  margin: 0 0 var(--space-6);
  font-size: var(--text-3xl);
}

.member-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  border-bottom: 1px solid var(--color-border-subtle);
  padding-bottom: var(--space-2);
  margin-bottom: var(--space-5);
}

.member-tab[aria-selected='true'] {
  color: var(--color-brand-text);
  background-color: var(--color-brand-subtle);
}

.member-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-3);
  margin-bottom: var(--space-4);
  color: var(--color-ink-700);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
}

.member-toolbar select { width: auto; min-width: 8rem; }
.member-list { margin: 0; padding: 0; list-style: none; display: grid; gap: var(--space-3); }
.member-skeleton { min-height: 7.5rem; border-radius: var(--radius-card); }

.member-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-4);
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  padding: var(--space-4) var(--space-5);
}

.member-row-main { min-width: 0; overflow-wrap: anywhere; }
.member-row-title { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2) var(--space-3); }
.member-row-title h2 { margin: 0; font-size: var(--text-md); }
.member-row-title a { color: inherit; }
.member-row-title a:hover { color: var(--color-link-hover); }
.member-action { flex: none; }

.member-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-1) var(--space-4);
  margin: var(--space-2) 0 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}

.member-meta svg { width: 1rem; height: 1rem; vertical-align: -0.17em; }
.member-detail, .notification-content { margin: var(--space-2) 0 0; white-space: pre-wrap; }
.order-id { font-family: var(--font-mono); }
.member-empty { padding: var(--space-8) var(--space-4); border-radius: var(--radius-card); background: var(--color-surface-subtle); text-align: center; }
.member-empty p { margin: 0 0 var(--space-3); color: var(--color-ink-700); font-weight: var(--weight-semibold); }
.member-empty p:last-child { margin-bottom: 0; }
.member-error { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: var(--space-3); }
.member-error p { margin: 0; }
.member-center > .notice { margin-bottom: var(--space-4); }

@media (max-width: 40rem) {
  .member-row { flex-direction: column; }
}
</style>
