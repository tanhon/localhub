<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import {
  getHotSessionState,
  listActivityDetailHotspots,
  listHotSessionIds,
  listHotSessionSummaries,
  pauseHotSession,
  removeHotSession,
  replaceActivityDetailHotspots,
  resumeHotSession,
  type AdminHotSessionSummary,
  type HotSessionPhase,
} from '../api/adminOps'
import { errorMessage } from '../api/client'
import AdminLayout from '../components/AdminLayout.vue'
import ConfirmDialog from '../components/ConfirmDialog.vue'
import HotBacklogDrawer from '../components/HotBacklogDrawer.vue'
import HotSessionAddModal from '../components/HotSessionAddModal.vue'
import IconGlyph from '../components/IconGlyph.vue'
import { useAuth } from '../stores/auth'
import { formatSessionTime } from '../utils/format'

const auth = useAuth()
const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')

const summaries = ref<AdminHotSessionSummary[]>([])
const detailIds = ref<number[]>([])
const detailInput = ref('')
const loading = ref(false)
const loadError = ref('')
const feedback = ref<{ tone: 'success' | 'danger'; text: string } | null>(null)
const reload = ref(0)

const addModalOpen = ref(false)
const diagSessionId = ref<number | null>(null)
const confirmAction = ref<{ kind: 'pause' | 'remove'; item: AdminHotSessionSummary } | null>(null)
const busy = ref(false)

async function loadHotSummaries(signal: AbortSignal): Promise<AdminHotSessionSummary[]> {
  try {
    return await listHotSessionSummaries(signal)
  } catch {
    if (signal.aborted) throw new DOMException('Aborted', 'AbortError')
    const ids = await listHotSessionIds(signal)
    const results = await Promise.allSettled(ids.map((id) => getHotSessionState(id, signal)))
    return results.flatMap((res) =>
      res.status === 'fulfilled'
        ? [
            {
              activityId: null,
              activityTitle: null,
              startTime: null,
              endTime: null,
              capacity: null,
              remainingCapacity: null,
              sessionStatus: null,
              ...res.value,
            },
          ]
        : [],
    )
  }
}

watch([isAdmin, reload], async ([admin], _prev, onCleanup) => {
  if (!admin) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true
  loadError.value = ''
  try {
    const [hotList, detailList] = await Promise.all([
      loadHotSummaries(controller.signal),
      listActivityDetailHotspots(controller.signal),
    ])
    if (controller.signal.aborted) return
    summaries.value = hotList
    detailIds.value = detailList
  } catch (err) {
    if (!controller.signal.aborted) {
      loadError.value = errorMessage(err, '暂时无法加载热点配置，请重试。')
    }
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })

function phaseLabel(phase: HotSessionPhase) {
  const map: Record<HotSessionPhase, string> = {
    PENDING: '待预热',
    INITIALIZING: '初始化中',
    READY: '运行中',
    DRAINING: '暂停排空中',
    PAUSED: '已暂停',
    RECOVERY_DRAINING: '恢复排空中',
    RECOVERED: '待恢复',
    REMOVAL_DRAINING: '移除排空中',
    DISABLING: '关闭中',
    DISABLED: '已停用',
    RETIRING: '清理中',
    RETIRED: '已退役',
  }
  return map[phase] ?? phase
}

function phaseTone(phase: HotSessionPhase) {
  if (phase === 'READY') return 'badge--success'
  if (phase === 'PAUSED' || phase === 'RECOVERED') return 'badge--peach'
  if (phase === 'DRAINING' || phase === 'INITIALIZING' || phase === 'RECOVERY_DRAINING' || phase === 'REMOVAL_DRAINING') {
    return 'badge--info'
  }
  return 'badge--neutral'
}

async function handleResume(item: AdminHotSessionSummary) {
  if (busy.value) return
  busy.value = true
  feedback.value = null
  try {
    const state = await resumeHotSession(item.sessionId)
    feedback.value = { tone: 'success', text: `场次 #${item.sessionId} 已发起恢复（当前阶段：${phaseLabel(state.phase)}）。` }
    reload.value += 1
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '恢复热点场次失败，请确认已排空完成。') }
  } finally {
    busy.value = false
  }
}

async function executeConfirm() {
  const target = confirmAction.value
  if (!target || busy.value) return
  busy.value = true
  feedback.value = null
  try {
    if (target.kind === 'pause') {
      const state = await pauseHotSession(target.item.sessionId)
      feedback.value = {
        tone: 'success',
        text: `场次 #${target.item.sessionId} 已发起暂停（当前阶段：${phaseLabel(state.phase)}），排空完成后即可在创作台修改场次。`,
      }
    } else {
      const state = await removeHotSession(target.item.sessionId)
      feedback.value = {
        tone: 'success',
        text: `场次 #${target.item.sessionId} 已发起移除（当前阶段：${phaseLabel(state.phase)}）。`,
      }
    }
    confirmAction.value = null
    reload.value += 1
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '执行热点操作失败，请稍后重试。') }
    confirmAction.value = null
  } finally {
    busy.value = false
  }
}

async function addDetailHotspot() {
  const id = Number(detailInput.value.trim())
  if (!Number.isSafeInteger(id) || id <= 0) {
    feedback.value = { tone: 'danger', text: '请输入有效的正整数活动 ID。' }
    return
  }
  if (detailIds.value.includes(id)) {
    feedback.value = { tone: 'danger', text: `活动 #${id} 已在详情缓存预热名单中。` }
    return
  }
  busy.value = true
  try {
    detailIds.value = await replaceActivityDetailHotspots([...detailIds.value, id])
    detailInput.value = ''
    feedback.value = { tone: 'success', text: `已将活动 #${id} 加入详情缓存热点名单。` }
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '更新详情热点名单失败。') }
  } finally {
    busy.value = false
  }
}

async function removeDetailHotspot(id: number) {
  if (busy.value) return
  busy.value = true
  try {
    detailIds.value = await replaceActivityDetailHotspots(detailIds.value.filter((x) => x !== id))
    feedback.value = { tone: 'success', text: `已将活动 #${id} 移出详情缓存热点名单。` }
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '移除详情热点失败。') }
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <AdminLayout>
    <div class="admin-page">
      <header class="admin-head">
        <div>
          <h1>热点运维</h1>
          <p class="admin-head__sub">
            管理高并发热点抢约场次（Stream + Redis 准入）与公开活动详情缓存预热名单。修改热点场次排期前需先暂停并等待排空完成。
          </p>
        </div>
        <div class="admin-head__actions">
          <button type="button" class="btn btn--secondary btn--pill" :disabled="loading" @click="reload += 1">
            <IconGlyph name="refresh" :size="15" />
            <span>刷新状态</span>
          </button>
          <button type="button" class="btn btn--primary btn--pill" @click="addModalOpen = true">
            <IconGlyph name="plus" :size="16" />
            <span>添加热点场次</span>
          </button>
        </div>
      </header>

      <div v-if="feedback" class="admin-alert" :class="`admin-alert--${feedback.tone}`" role="status">
        <span>{{ feedback.text }}</span>
        <button type="button" class="btn btn--ghost btn--sm" @click="feedback = null">关闭</button>
      </div>

      <section class="admin-panel">
        <div class="admin-panel__head">
          <h2 class="admin-panel__title">热点抢约场次（{{ summaries.length }}）</h2>
        </div>

        <div v-if="loadError" class="admin-alert admin-alert--danger" role="alert">
          <span>{{ loadError }}</span>
          <button type="button" class="btn btn--secondary btn--sm" @click="reload += 1">重试</button>
        </div>

        <div v-else-if="loading && !summaries.length" class="admin-empty">正在读取热点场次状态…</div>
        <div v-else-if="!summaries.length" class="admin-empty">当前没有已登记的热点抢约场次，可点击右上角按活动添加。</div>

        <div v-else class="admin-table-wrap">
          <table class="admin-table">
            <thead>
              <tr>
                <th>场次 ID</th>
                <th>所属活动与场次时间</th>
                <th>余量 / 名额</th>
                <th>运行阶段</th>
                <th>代次 / 已处理偏移</th>
                <th>运维操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="item in summaries" :key="item.sessionId">
                <td><span class="admin-id-pill">#{{ item.sessionId }}</span></td>
                <td>
                  <RouterLink
                    v-if="item.activityId"
                    :to="`/studio/events/${item.activityId}`"
                    class="hot-act-link"
                  >
                    {{ item.activityTitle || `活动 #${item.activityId}` }}
                  </RouterLink>
                  <span v-else class="admin-muted">未知活动</span>
                  <div v-if="item.startTime && item.endTime" class="admin-cell-sub">
                    {{ formatSessionTime(item.startTime, item.endTime) }}
                  </div>
                </td>
                <td class="admin-num">
                  <template v-if="item.capacity !== null">{{ item.remainingCapacity }} / {{ item.capacity }}</template>
                  <template v-else>—</template>
                </td>
                <td>
                  <span class="badge" :class="phaseTone(item.phase)">{{ phaseLabel(item.phase) }}</span>
                  <div class="admin-mono admin-cell-sub">{{ item.phase }}</div>
                </td>
                <td class="admin-mono">G{{ item.generation }} · offset {{ item.processedOffset }}</td>
                <td>
                  <div class="admin-actions">
                    <button
                      v-if="item.phase === 'READY'"
                      type="button"
                      class="btn btn--secondary btn--sm"
                      :disabled="busy"
                      @click="confirmAction = { kind: 'pause', item }"
                    >
                      暂停
                    </button>
                    <button
                      v-if="item.phase === 'PAUSED' || item.phase === 'RECOVERED'"
                      type="button"
                      class="btn btn--primary btn--sm"
                      :disabled="busy"
                      @click="handleResume(item)"
                    >
                      恢复
                    </button>
                    <button
                      type="button"
                      class="btn btn--secondary btn--sm"
                      @click="diagSessionId = item.sessionId"
                    >
                      积压诊断
                    </button>
                    <button
                      v-if="item.phase !== 'REMOVAL_DRAINING' && item.phase !== 'DISABLING'"
                      type="button"
                      class="btn btn--ghost btn--sm"
                      :disabled="busy"
                      @click="confirmAction = { kind: 'remove', item }"
                    >
                      移除
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <section class="admin-panel">
        <div class="admin-panel__head">
          <h2 class="admin-panel__title">公开活动详情缓存热点名单（{{ detailIds.length }}）</h2>
        </div>
        <p class="admin-head__sub" style="margin-top: 0; margin-bottom: var(--space-4)">
          列入名单的活动会由后台定时预热详情短时快照，降低热点页刷新期间的数据库读压力。
        </p>

        <form class="admin-toolbar" @submit.prevent="addDetailHotspot">
          <input
            v-model="detailInput"
            type="text"
            inputmode="numeric"
            class="admin-input"
            placeholder="输入活动 ID"
            aria-label="新增详情热点活动ID"
          />
          <button type="submit" class="btn btn--secondary btn--sm" :disabled="busy">加入名单</button>
        </form>

        <div v-if="!detailIds.length" class="admin-muted">当前详情缓存热点名单为空。</div>
        <div v-else class="detail-chips">
          <span v-for="actId in detailIds" :key="actId" class="detail-chip">
            <RouterLink :to="`/activities/${actId}`" class="detail-chip__link">
              <span>活动</span>
              <span class="detail-chip__id">#{{ actId }}</span>
            </RouterLink>
            <button
              type="button"
              class="detail-chip__del"
              :aria-label="`移出活动 #${actId}`"
              :disabled="busy"
              @click="removeDetailHotspot(actId)"
            >
              <IconGlyph name="close" :size="13" />
            </button>
          </span>
        </div>
      </section>
    </div>

    <HotSessionAddModal
      :open="addModalOpen"
      :existing-session-ids="summaries.map((s) => s.sessionId)"
      @close="addModalOpen = false"
      @added="(msg) => { feedback = { tone: 'success', text: msg }; reload += 1 }"
    />

    <HotBacklogDrawer :session-id="diagSessionId" @close="diagSessionId = null" />

    <ConfirmDialog
      v-if="confirmAction"
      :title="confirmAction.kind === 'pause' ? '确认暂停热点通道？' : '确认移除热点场次？'"
      :message="
        confirmAction.kind === 'pause'
          ? `暂停场次 #${confirmAction.item.sessionId} 将立即停止受理新的热点抢约请求并等待队列排空，用户端将显示「场次信息调整中」。`
          : `移除场次 #${confirmAction.item.sessionId} 后会进入移除排空阶段，完成后回落为普通预约通道。`
      "
      :confirm-label="confirmAction.kind === 'pause' ? '确认暂停' : '确认移除'"
      :busy="busy"
      @dismiss="confirmAction = null"
      @confirm="executeConfirm"
    />
  </AdminLayout>
</template>

<style scoped>
.hot-act-link {
  font-weight: var(--weight-semibold);
  color: var(--color-ink-900);
  text-decoration: none;
}
.hot-act-link:hover {
  color: var(--color-link);
  text-decoration: underline;
}
.detail-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 0.55rem;
}
.detail-chip {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  height: 2.125rem;
  padding: 0 0.4rem 0 0.7rem;
  border-radius: var(--radius-btn);
  border: 1px solid var(--color-border-default);
  background: var(--color-surface-subtle);
  transition: border-color var(--duration-fast), background-color var(--duration-fast);
}
.detail-chip:hover {
  border-color: var(--color-border-strong);
  background: #ffffff;
}
.detail-chip__link {
  display: inline-flex;
  align-items: center;
  gap: 0.3rem;
  font-family: var(--font-sans);
  font-size: 0.8125rem;
  font-weight: var(--weight-medium);
  line-height: 1;
  color: var(--color-ink-800);
  text-decoration: none;
}
.detail-chip__link:hover {
  color: var(--color-link);
}
.detail-chip__id {
  font-family: var(--font-mono);
  font-size: 0.8rem;
  font-weight: var(--weight-semibold);
  font-variant-numeric: tabular-nums;
  color: var(--color-ink-900);
}
.detail-chip__link:hover .detail-chip__id {
  color: var(--color-link);
}
.detail-chip__del {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 1.375rem;
  height: 1.375rem;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: transparent;
  color: var(--color-ink-500);
  cursor: pointer;
  transition: background-color var(--duration-fast), color var(--duration-fast);
}
.detail-chip__del:hover {
  background: var(--color-danger-bg);
  color: var(--color-danger-text);
}
</style>
