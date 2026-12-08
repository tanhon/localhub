<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  getAdminOutboxEventDetail,
  listAdminOutboxEvents,
  listAdminOutboxPublications,
  listAdminWaitlistFailures,
  recoverAdminWaitlistFailure,
  retryAdminOutboxEvent,
  retryAdminOutboxPublication,
  type AdminOutboxEventDetailResponse,
  type AdminOutboxEventResponse,
  type AdminOutboxPublicationResponse,
  type AdminWaitlistFailureResponse,
  type OutboxEventStatus,
  type OutboxPublishStatus,
} from '../api/adminOps'
import { errorMessage } from '../api/client'
import AdminLayout from '../components/AdminLayout.vue'
import IconGlyph from '../components/IconGlyph.vue'
import PaginationBar from '../components/PaginationBar.vue'
import RetryAuditModal, { type RetryAuditTarget } from '../components/RetryAuditModal.vue'
import { useAuth } from '../stores/auth'
import type { PageResponse } from '../types/api'
import { formatDateTime } from '../utils/format'

type TabId = 'outbox' | 'publications' | 'waitlist'

const auth = useAuth()
const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')

const activeTab = ref<TabId>('outbox')
const outboxStatus = ref<OutboxEventStatus>('DEAD')
const pubStatus = ref<OutboxPublishStatus>('DEAD')
const waitlistEventIdInput = ref('')
const waitlistEventId = ref('')
const pageNum = ref(1)
const reload = ref(0)

const outboxPage = ref<PageResponse<AdminOutboxEventResponse> | null>(null)
const pubPage = ref<PageResponse<AdminOutboxPublicationResponse> | null>(null)
const waitlistPage = ref<PageResponse<AdminWaitlistFailureResponse> | null>(null)
const loading = ref(false)
const loadError = ref('')
const feedback = ref<{ tone: 'success' | 'danger'; text: string } | null>(null)

const detailOpen = ref(false)
const detailLoading = ref(false)
const detailError = ref('')
const detailData = ref<AdminOutboxEventDetailResponse | null>(null)
const eventStatusCache = ref<
  Record<string, { status: OutboxEventStatus; publishStatus: OutboxPublishStatus | null }>
>({})

const retryTarget = ref<RetryAuditTarget | null>(null)
const retryBusy = ref(false)
const retryError = ref('')

const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

watch(
  [isAdmin, activeTab, outboxStatus, pubStatus, waitlistEventId, pageNum, reload],
  async ([admin, tab, oStatus, pStatus, wlEventId, page], _prev, onCleanup) => {
    if (!admin) return
    const controller = new AbortController()
    onCleanup(() => controller.abort())
    loading.value = true
    loadError.value = ''
    try {
      if (tab === 'outbox') {
        outboxPage.value = await listAdminOutboxEvents(
          { status: oStatus, pageNum: page, pageSize: 15 },
          controller.signal,
        )
      } else if (tab === 'publications') {
        pubPage.value = await listAdminOutboxPublications(
          { publishStatus: pStatus, pageNum: page, pageSize: 15 },
          controller.signal,
        )
      } else {
        waitlistPage.value = await listAdminWaitlistFailures(
          { eventId: wlEventId || undefined, pageNum: page, pageSize: 15 },
          controller.signal,
        )
      }
    } catch (err) {
      if (!controller.signal.aborted) {
        loadError.value = errorMessage(err, '暂时无法加载可靠性事件列表，请重试。')
      }
    } finally {
      if (!controller.signal.aborted) loading.value = false
    }
  },
  { immediate: true },
)

function switchTab(tab: TabId) {
  activeTab.value = tab
  pageNum.value = 1
  loadError.value = ''
}

function searchWaitlistByEventId() {
  const trimmed = waitlistEventIdInput.value.trim()
  if (trimmed && !uuidPattern.test(trimmed)) {
    feedback.value = { tone: 'danger', text: '筛选事件 ID 必须为合法 UUID 格式。' }
    return
  }
  feedback.value = null
  waitlistEventId.value = trimmed
  pageNum.value = 1
}

async function openDetail(eventId: string) {
  detailOpen.value = true
  detailLoading.value = true
  detailError.value = ''
  detailData.value = null
  try {
    const detail = await getAdminOutboxEventDetail(eventId)
    detailData.value = detail
    eventStatusCache.value = {
      ...eventStatusCache.value,
      [eventId]: { status: detail.status, publishStatus: detail.publishStatus },
    }
  } catch (err) {
    detailError.value = errorMessage(err, '暂时无法获取事件详情。')
  } finally {
    detailLoading.value = false
  }
}

function openRetry(kind: RetryAuditTarget['kind'], eventId: string) {
  retryError.value = ''
  if (kind === 'outbox') {
    retryTarget.value = {
      kind,
      eventId,
      title: '人工重试 Outbox 事件',
      hint: '登记重试后事件将回到待处理队列，由后台任务异步执行，同 requestId 重复提交幂等安全。',
    }
  } else if (kind === 'publication') {
    retryTarget.value = {
      kind,
      eventId,
      title: '人工重发 MQ 发布任务',
      hint: '登记重发后将由 Outbox 发布器重新投递至 RabbitMQ，不在 HTTP 请求中阻塞。',
    }
  } else {
    retryTarget.value = {
      kind,
      eventId,
      title: '复核并恢复候补死信',
      hint: '将核验原事件与候补记录并执行幂等恢复，完成后请刷新列表与事件详情确认。',
    }
  }
}

async function submitRetry(payload: { requestId: string; reason: string }) {
  const target = retryTarget.value
  if (!target || retryBusy.value) return
  retryBusy.value = true
  retryError.value = ''
  feedback.value = null
  try {
    if (target.kind === 'outbox') {
      await retryAdminOutboxEvent(target.eventId, payload)
      feedback.value = { tone: 'success', text: `已登记事件 ${target.eventId} 的人工重试（requestId: ${payload.requestId}）。` }
    } else if (target.kind === 'publication') {
      await retryAdminOutboxPublication(target.eventId, payload)
      feedback.value = { tone: 'success', text: `已登记事件 ${target.eventId} 的 MQ 人工重发（requestId: ${payload.requestId}）。` }
    } else {
      await recoverAdminWaitlistFailure(target.eventId, payload)
      feedback.value = { tone: 'success', text: `已完成候补死信 ${target.eventId} 的复核恢复。` }
    }
    retryTarget.value = null
    reload.value += 1
  } catch (err) {
    retryError.value = errorMessage(err, '提交人工操作失败，可保持相同 requestId 重试。')
  } finally {
    retryBusy.value = false
  }
}

function statusBadge(val: string | null) {
  if (val === 'DONE' || val === 'CONFIRMED') return 'badge--success'
  if (val === 'DEAD') return 'badge--hot'
  if (val === 'PENDING' || val === 'READY' || val === 'PUBLISHING') return 'badge--info'
  return 'badge--neutral'
}

function resolveWaitlistEventStatus(row: AdminWaitlistFailureResponse): OutboxEventStatus | null {
  if (row.eventStatus) return row.eventStatus
  if (row.eventId && eventStatusCache.value[row.eventId]) {
    return eventStatusCache.value[row.eventId].status
  }
  return null
}

function resolveWaitlistPublishStatus(row: AdminWaitlistFailureResponse): OutboxPublishStatus | null {
  if (row.publishStatus !== undefined && row.publishStatus !== null) return row.publishStatus
  if (row.eventId && eventStatusCache.value[row.eventId]) {
    return eventStatusCache.value[row.eventId].publishStatus
  }
  return null
}

function waitlistRecoveryState(row: AdminWaitlistFailureResponse): {
  allowed: boolean
  label: string
  reason: string
} {
  if (!row.eventId) {
    return {
      allowed: false,
      label: '无法关联事件',
      reason: '原消息未解析出有效 Outbox 事件 ID，无法关联事件',
    }
  }
  const evStatus = resolveWaitlistEventStatus(row)
  const pubStatus = resolveWaitlistPublishStatus(row)
  if (evStatus === 'DONE') {
    return {
      allowed: false,
      label: '无需恢复',
      reason: '该事件已完成业务处理，无需恢复',
    }
  }
  if (evStatus !== null && (evStatus !== 'PENDING' || pubStatus !== 'CONFIRMED')) {
    return {
      allowed: false,
      label: '暂不可恢复',
      reason: `当前事件状态为 ${evStatus}${pubStatus ? ` / 发布 ${pubStatus}` : ''}，仅待处理且发布已确认的事件允许恢复`,
    }
  }
  const recoverableCode =
    !row.failureCode ||
    row.failureCode === 'UNKNOWN' ||
    row.failureCode === 'DATABASE_LOCK' ||
    row.failureCode === 'PROCESSING_ERROR'
  if (!recoverableCode) {
    return {
      allowed: false,
      label: '不可恢复',
      reason: `失败类型 ${row.failureCode} 不属于可自动恢复的消费异常`,
    }
  }
  return {
    allowed: true,
    label: '复核恢复',
    reason: '核验事件与候补记录并执行幂等恢复',
  }
}

const detailRecoveryNotice = computed<{ tone: 'success' | 'info' | 'danger'; text: string } | null>(() => {
  const d = detailData.value
  if (!d) return null
  if (d.status === 'DONE') {
    return {
      tone: 'success',
      text: '该事件已完成业务处理，无需再次重试或执行消费死信恢复。',
    }
  }
  if (d.status === 'PENDING' && d.publishStatus === 'CONFIRMED') {
    return {
      tone: 'info',
      text: '该事件发布已确认但尚未完成业务处理；若已进入可恢复的候补消费死信，可在列表中执行「复核恢复」。',
    }
  }
  if (d.status === 'DEAD' || d.publishStatus === 'DEAD') {
    return {
      tone: 'danger',
      text: '该事件已停止自动重试，请结合错误摘要排查原因后决定是否发起人工重试。',
    }
  }
  return {
    tone: 'info',
    text: '该事件仍在处理或 MQ 发布流程中，暂无需执行消费死信恢复。',
  }
})
</script>

<template>
  <AdminLayout>
    <div class="admin-page">
      <header class="admin-head">
        <div>
          <h1>消息可靠性与死信排查</h1>
          <p class="admin-head__sub">
            按默认异常视角检查 Outbox 处理、MQ 发布与候补死信归档（时间字段按 UTC 展示，不暴露敏感正文）。
          </p>
        </div>
        <div class="admin-head__actions">
          <button type="button" class="btn btn--secondary btn--pill" :disabled="loading" @click="reload += 1">
            <IconGlyph name="refresh" :size="15" />
            <span>刷新</span>
          </button>
        </div>
      </header>

      <div v-if="feedback" class="admin-alert" :class="`admin-alert--${feedback.tone}`" role="status">
        <span>{{ feedback.text }}</span>
        <button type="button" class="btn btn--ghost btn--sm" @click="feedback = null">关闭</button>
      </div>

      <section class="admin-panel">
        <div class="rel-tabs" role="tablist" aria-label="可靠性队列分类">
          <button type="button" role="tab" class="rel-tab" :aria-selected="activeTab === 'outbox'" @click="switchTab('outbox')">
            Outbox 事件处理
          </button>
          <button type="button" role="tab" class="rel-tab" :aria-selected="activeTab === 'publications'" @click="switchTab('publications')">
            MQ 发布进度
          </button>
          <button type="button" role="tab" class="rel-tab" :aria-selected="activeTab === 'waitlist'" @click="switchTab('waitlist')">
            候补消费死信
          </button>
        </div>

        <div v-if="activeTab === 'outbox'" class="admin-toolbar">
          <select v-model="outboxStatus" class="admin-select" aria-label="筛选 Outbox 状态" @change="pageNum = 1">
            <option value="DEAD">DEAD（已停止自动重试）</option>
            <option value="PENDING">PENDING（待处理）</option>
            <option value="DONE">DONE（已完成）</option>
          </select>
        </div>

        <div v-else-if="activeTab === 'publications'" class="admin-toolbar">
          <select v-model="pubStatus" class="admin-select" aria-label="筛选 MQ 发布状态" @change="pageNum = 1">
            <option value="DEAD">DEAD（发布失败已停止）</option>
            <option value="READY">READY（待发布）</option>
            <option value="PUBLISHING">PUBLISHING（发布中）</option>
            <option value="CONFIRMED">CONFIRMED（Broker 已确认）</option>
          </select>
        </div>

        <form v-else class="admin-toolbar" @submit.prevent="searchWaitlistByEventId">
          <div class="admin-search" style="max-width: 24rem">
            <IconGlyph name="search" :size="15" />
            <input
              v-model="waitlistEventIdInput"
              type="search"
              class="admin-mono"
              placeholder="按事件 UUID 筛选"
              aria-label="按事件ID筛选候补死信"
            />
          </div>
          <button type="submit" class="btn btn--secondary btn--sm">筛选</button>
        </form>

        <div v-if="loadError" class="admin-alert admin-alert--danger" role="alert">
          <span>{{ loadError }}</span>
          <button type="button" class="btn btn--secondary btn--sm" @click="reload += 1">重试</button>
        </div>

        <div v-else-if="loading" class="admin-empty">正在加载事件列表…</div>

        <template v-else-if="activeTab === 'outbox'">
          <div v-if="!outboxPage?.records.length" class="admin-empty">当前状态下暂无 Outbox 事件。</div>
          <template v-else>
            <div class="admin-table-wrap">
              <table class="admin-table">
                <thead>
                  <tr>
                    <th>事件 ID</th>
                    <th>类型</th>
                    <th>状态</th>
                    <th>重试次数</th>
                    <th>最后错误</th>
                    <th>更新时间</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in outboxPage.records" :key="row.id">
                    <td>
                      <button type="button" class="id-link admin-mono" @click="openDetail(row.id)">
                        {{ row.id.slice(0, 8) }}…
                      </button>
                    </td>
                    <td class="admin-mono">{{ row.eventType }}</td>
                    <td><span class="badge" :class="statusBadge(row.status)">{{ row.status }}</span></td>
                    <td class="admin-num">{{ row.retryCount }}</td>
                    <td class="err-cell">{{ row.lastError || '—' }}</td>
                    <td class="admin-num">{{ formatDateTime(row.updatedAt) }}</td>
                    <td>
                      <div class="admin-actions">
                        <button type="button" class="btn btn--secondary btn--sm" @click="openDetail(row.id)">详情</button>
                        <button
                          v-if="row.status === 'DEAD'"
                          type="button"
                          class="btn btn--primary btn--sm"
                          @click="openRetry('outbox', row.id)"
                        >
                          人工重试
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <PaginationBar
              v-if="outboxPage.totalPages > 1"
              :page="outboxPage.pageNum"
              :total-pages="outboxPage.totalPages"
              @change="pageNum = $event"
            />
          </template>
        </template>

        <template v-else-if="activeTab === 'publications'">
          <div v-if="!pubPage?.records.length" class="admin-empty">当前状态下暂无 MQ 发布记录。</div>
          <template v-else>
            <div class="admin-table-wrap">
              <table class="admin-table">
                <thead>
                  <tr>
                    <th>事件 ID</th>
                    <th>类型</th>
                    <th>发布状态</th>
                    <th>尝试次数</th>
                    <th>发布错误</th>
                    <th>更新时间</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in pubPage.records" :key="row.id">
                    <td>
                      <button type="button" class="id-link admin-mono" @click="openDetail(row.id)">
                        {{ row.id.slice(0, 8) }}…
                      </button>
                    </td>
                    <td class="admin-mono">{{ row.eventType }}</td>
                    <td><span class="badge" :class="statusBadge(row.publishStatus)">{{ row.publishStatus }}</span></td>
                    <td class="admin-num">{{ row.publishAttemptCount }}</td>
                    <td class="err-cell">{{ row.publishLastError || '—' }}</td>
                    <td class="admin-num">{{ formatDateTime(row.updatedAt) }}</td>
                    <td>
                      <div class="admin-actions">
                        <button type="button" class="btn btn--secondary btn--sm" @click="openDetail(row.id)">详情</button>
                        <button
                          v-if="row.publishStatus === 'DEAD'"
                          type="button"
                          class="btn btn--primary btn--sm"
                          @click="openRetry('publication', row.id)"
                        >
                          人工重发
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <PaginationBar
              v-if="pubPage.totalPages > 1"
              :page="pubPage.pageNum"
              :total-pages="pubPage.totalPages"
              @change="pageNum = $event"
            />
          </template>
        </template>

        <template v-else>
          <div v-if="!waitlistPage?.records.length" class="admin-empty">当前暂无归档的候补死信记录。</div>
          <template v-else>
            <div class="admin-table-wrap">
              <table class="admin-table">
                <thead>
                  <tr>
                    <th>关联事件 ID</th>
                    <th>来源队列</th>
                    <th>失败码 / 异常类型</th>
                    <th>Broker 原因</th>
                    <th>入死信时间</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in waitlistPage.records" :key="row.id">
                    <td>
                      <template v-if="row.eventId">
                        <button
                          type="button"
                          class="id-link admin-mono"
                          :title="row.eventId"
                          @click="openDetail(row.eventId)"
                        >
                          {{ row.eventId.slice(0, 8) }}…
                        </button>
                        <div v-if="resolveWaitlistEventStatus(row)" class="admin-cell-sub">
                          <span class="badge" :class="statusBadge(resolveWaitlistEventStatus(row))">
                            {{ resolveWaitlistEventStatus(row) === 'DONE' ? '已处理' : resolveWaitlistEventStatus(row) }}
                          </span>
                        </div>
                      </template>
                      <span v-else class="admin-muted" title="原消息未解析出有效 Outbox 事件 ID">未识别</span>
                    </td>
                    <td class="admin-mono">{{ row.sourceQueue || '—' }}</td>
                    <td>
                      <strong>{{ row.failureCode }}</strong>
                      <div v-if="row.exceptionType" class="admin-mono admin-cell-sub">{{ row.exceptionType }}</div>
                    </td>
                    <td class="err-cell">{{ row.brokerReason || '—' }}</td>
                    <td class="admin-num">{{ formatDateTime(row.deadLetteredAt) }}</td>
                    <td>
                      <div v-if="row.eventId" class="admin-actions">
                        <button type="button" class="btn btn--secondary btn--sm" @click="openDetail(row.eventId)">详情</button>
                        <button
                          type="button"
                          class="btn btn--sm"
                          :class="waitlistRecoveryState(row).allowed ? 'btn--primary' : 'btn--secondary'"
                          :disabled="!waitlistRecoveryState(row).allowed"
                          :title="waitlistRecoveryState(row).reason"
                          @click="waitlistRecoveryState(row).allowed && openRetry('waitlist', row.eventId)"
                        >
                          {{ waitlistRecoveryState(row).label }}
                        </button>
                      </div>
                      <span v-else class="admin-muted">无法关联事件</span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <PaginationBar
              v-if="waitlistPage.totalPages > 1"
              :page="waitlistPage.pageNum"
              :total-pages="waitlistPage.totalPages"
              @change="pageNum = $event"
            />
          </template>
        </template>
      </section>
    </div>

    <div v-if="detailOpen" class="admin-modal-backdrop" role="dialog" aria-modal="true" aria-label="Outbox 事件详情">
      <div class="admin-modal detail-modal">
        <div class="admin-modal__head">
          <h2>事件完整状态（UTC）</h2>
          <button type="button" class="btn btn--ghost btn--sm" @click="detailOpen = false">
            <IconGlyph name="close" :size="16" />
          </button>
        </div>
        <div v-if="detailLoading" class="admin-empty">正在读取事件详情…</div>
        <div v-else-if="detailError" class="admin-alert admin-alert--danger" role="alert">{{ detailError }}</div>
        <template v-else-if="detailData">
          <div
            v-if="detailRecoveryNotice"
            class="admin-alert"
            :class="`admin-alert--${detailRecoveryNotice.tone}`"
            role="status"
          >
            <span>{{ detailRecoveryNotice.text }}</span>
          </div>
          <dl class="detail-dl">
            <div><dt>事件 ID</dt><dd class="admin-mono">{{ detailData.id }}</dd></div>
            <div><dt>事件类型</dt><dd class="admin-mono">{{ detailData.eventType }}</dd></div>
            <div><dt>去重键 (dedupKey)</dt><dd class="admin-mono">{{ detailData.dedupKey }}</dd></div>
            <div><dt>关联场次 ID</dt><dd class="admin-mono">{{ detailData.sessionId ?? '—' }}</dd></div>
            <div><dt>处理状态 / 重试</dt><dd>{{ detailData.status }}（{{ detailData.retryCount }} 次）</dd></div>
            <div><dt>发布状态 / 尝试</dt><dd>{{ detailData.publishStatus ?? '—' }}（{{ detailData.publishAttemptCount ?? 0 }} 次）</dd></div>
            <div><dt>处理错误</dt><dd>{{ detailData.lastError || '—' }}</dd></div>
            <div><dt>发布错误</dt><dd>{{ detailData.publishLastError || '—' }}</dd></div>
            <div><dt>创建时间</dt><dd class="admin-num">{{ formatDateTime(detailData.createdAt) }}</dd></div>
            <div><dt>处理完成时间</dt><dd class="admin-num">{{ detailData.processedAt ? formatDateTime(detailData.processedAt) : '—' }}</dd></div>
          </dl>
        </template>
      </div>
    </div>

    <RetryAuditModal
      :target="retryTarget"
      :busy="retryBusy"
      :error-text="retryError"
      @close="retryTarget = null"
      @submit="submitRetry"
    />
  </AdminLayout>
</template>

<style scoped>
.rel-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 0.4rem;
  border-bottom: 1px solid var(--color-border-subtle);
  margin-bottom: var(--space-4);
}
.rel-tab {
  border: 0;
  background: transparent;
  padding: 0.55rem 0.9rem;
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  color: var(--color-ink-500);
  border-bottom: 2px solid transparent;
  cursor: pointer;
}
.rel-tab[aria-selected='true'] {
  color: var(--color-link);
  border-bottom-color: var(--color-link);
}
.id-link {
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--color-link);
  cursor: pointer;
  text-decoration: underline;
}
.err-cell {
  max-width: 18rem;
  font-size: 0.78rem;
  color: var(--color-ink-500);
  word-break: break-word;
}
.detail-modal {
  width: min(44rem, 100%);
}
.detail-dl {
  margin: 0;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0.75rem 1rem;
}
.detail-dl dt {
  font-size: 0.74rem;
  color: var(--color-ink-500);
}
.detail-dl dd {
  margin: 0.15rem 0 0;
  font-size: 0.8rem;
  color: var(--color-ink-900);
  word-break: break-all;
}
@media (max-width: 640px) {
  .detail-dl {
    grid-template-columns: 1fr;
  }
}
</style>
