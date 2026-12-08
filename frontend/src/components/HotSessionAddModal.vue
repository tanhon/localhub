<script setup lang="ts">
import { ref, watch } from 'vue'
import { listAdminActivities, listAdminSessions } from '../api/admin'
import {
  addHotSession,
  listActivityDetailHotspots,
  replaceActivityDetailHotspots,
} from '../api/adminOps'
import { errorMessage } from '../api/client'
import type { AdminActivityListItemResponse, AdminActivitySessionResponse } from '../types/api'
import { formatSessionTime } from '../utils/format'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{
  open: boolean
  existingSessionIds: number[]
}>()

const emit = defineEmits<{
  close: []
  added: [message: string]
}>()

const mode = ref<'picker' | 'manual'>('picker')
const keyword = ref('')
const activities = ref<AdminActivityListItemResponse[]>([])
const loadingActivities = ref(false)
const expandedId = ref<number | null>(null)
const sessionsMap = ref<Record<number, AdminActivitySessionResponse[]>>({})
const loadingSessionsId = ref<number | null>(null)
const alsoWarmDetail = ref(true)
const manualSessionId = ref('')
const busy = ref(false)
const errorText = ref('')

watch(() => props.open, (isOpen) => {
  if (!isOpen) return
  errorText.value = ''
  manualSessionId.value = ''
  void searchActivities()
})

async function searchActivities() {
  loadingActivities.value = true
  errorText.value = ''
  try {
    const res = await listAdminActivities({
      status: 'PUBLISHED',
      keyword: keyword.value.trim() || undefined,
      pageNum: 1,
      pageSize: 10,
    })
    activities.value = res.records
  } catch (err) {
    errorText.value = errorMessage(err, '暂时无法拉取已发布活动列表。')
  } finally {
    loadingActivities.value = false
  }
}

async function toggleExpand(activityId: number) {
  if (expandedId.value === activityId) {
    expandedId.value = null
    return
  }
  expandedId.value = activityId
  if (sessionsMap.value[activityId]) return
  loadingSessionsId.value = activityId
  try {
    const list = await listAdminSessions(activityId)
    sessionsMap.value = { ...sessionsMap.value, [activityId]: list.filter((s) => s.status === 'SCHEDULED') }
  } catch (err) {
    errorText.value = errorMessage(err, '拉取场次失败，请重试。')
  } finally {
    loadingSessionsId.value = null
  }
}

async function enableSession(sessionId: number, activityId?: number) {
  if (busy.value) return
  busy.value = true
  errorText.value = ''
  try {
    const state = await addHotSession(sessionId)
    let extra = ''
    if (alsoWarmDetail.value && activityId) {
      try {
        const current = await listActivityDetailHotspots()
        if (!current.includes(activityId)) {
          await replaceActivityDetailHotspots([...current, activityId])
          extra = '，并已同步加入详情缓存预热名单'
        }
      } catch {
        extra = '（详情缓存名单同步失败，可稍后手动添加）'
      }
    }
    emit('added', `场次 #${sessionId} 已登记为热点（当前阶段：${state.phase}）${extra}。`)
    emit('close')
  } catch (err) {
    errorText.value = errorMessage(err, '登记热点场次失败，请确认场次处于可预约状态。')
  } finally {
    busy.value = false
  }
}

function submitManual() {
  const parsed = Number(manualSessionId.value.trim())
  if (!Number.isSafeInteger(parsed) || parsed <= 0) {
    errorText.value = '请输入有效的正整数场次 ID。'
    return
  }
  void enableSession(parsed)
}
</script>

<template>
  <div v-if="open" class="admin-modal-backdrop" role="dialog" aria-modal="true" aria-label="添加热点场次">
    <div class="admin-modal hot-add-modal">
      <div class="admin-modal__head">
        <h2>添加热点抢约场次</h2>
        <button type="button" class="btn btn--ghost btn--sm" @click="emit('close')">
          <IconGlyph name="close" :size="16" />
        </button>
      </div>

      <div class="hot-tabs" role="tablist">
        <button type="button" role="tab" class="hot-tab" :aria-selected="mode === 'picker'" @click="mode = 'picker'">
          按已发布活动挑选
        </button>
        <button type="button" role="tab" class="hot-tab" :aria-selected="mode === 'manual'" @click="mode = 'manual'">
          手动输入场次 ID
        </button>
      </div>

      <div v-if="errorText" class="admin-alert admin-alert--danger" role="alert">{{ errorText }}</div>

      <template v-if="mode === 'picker'">
        <form class="admin-toolbar" @submit.prevent="searchActivities">
          <div class="admin-search">
            <IconGlyph name="search" :size="15" />
            <input v-model="keyword" type="search" placeholder="搜索已发布活动标题" aria-label="搜索已发布活动" />
          </div>
          <button type="submit" class="btn btn--secondary btn--sm" :disabled="loadingActivities">搜索</button>
        </form>

        <label class="warm-check">
          <input v-model="alsoWarmDetail" type="checkbox" />
          <span>同时将所属活动加入详情缓存预热名单</span>
        </label>

        <div v-if="loadingActivities" class="admin-empty">正在搜索已发布活动…</div>
        <div v-else-if="!activities.length" class="admin-empty">未找到匹配的已发布活动。</div>
        <ul v-else class="picker-list">
          <li v-for="act in activities" :key="act.id" class="picker-item">
            <button type="button" class="picker-item__head" @click="toggleExpand(act.id)">
              <div>
                <strong>{{ act.title }}</strong>
                <span class="picker-item__meta">#{{ act.id }} · {{ act.venueName }}</span>
              </div>
              <IconGlyph :name="expandedId === act.id ? 'chevronDown' : 'chevron'" :size="16" />
            </button>
            <div v-if="expandedId === act.id" class="picker-sessions">
              <p v-if="loadingSessionsId === act.id" class="admin-muted">正在加载开放场次…</p>
              <p v-else-if="!sessionsMap[act.id]?.length" class="admin-muted">该活动暂无可预约场次。</p>
              <div v-else v-for="s in sessionsMap[act.id]" :key="s.id" class="picker-session-row">
                <div class="picker-session-info">
                  <span class="admin-id-pill">#{{ s.id }}</span>
                  <span class="picker-session-time">{{ formatSessionTime(s.startTime, s.endTime) }}</span>
                  <span class="admin-muted admin-num">余 {{ s.remainingCapacity }}/{{ s.capacity }}</span>
                </div>
                <span v-if="existingSessionIds.includes(s.id)" class="badge badge--info">已在热点名单</span>
                <button
                  v-else
                  type="button"
                  class="btn btn--primary btn--sm"
                  :disabled="busy"
                  @click="enableSession(s.id, act.id)"
                >
                  设为热点
                </button>
              </div>
            </div>
          </li>
        </ul>
      </template>

      <form v-else class="admin-form" @submit.prevent="submitManual">
        <div class="admin-field">
          <label for="manual-hot-session-id">场次 ID *</label>
          <input
            id="manual-hot-session-id"
            v-model="manualSessionId"
            type="text"
            inputmode="numeric"
            placeholder="输入场次 ID"
            required
          />
        </div>
        <div class="admin-modal__foot">
          <button type="button" class="btn btn--secondary" @click="emit('close')">取消</button>
          <button type="submit" class="btn btn--primary" :disabled="busy">
            {{ busy ? '登记中…' : '登记为热点场次' }}
          </button>
        </div>
      </form>
    </div>
  </div>
</template>

<style scoped>
.hot-add-modal {
  width: min(40rem, 100%);
}
.hot-tabs {
  display: flex;
  gap: 0.5rem;
  border-bottom: 1px solid var(--color-border-subtle);
  margin-bottom: var(--space-4);
}
.hot-tab {
  border: 0;
  background: transparent;
  padding: 0.5rem 0.85rem;
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  color: var(--color-ink-500);
  border-bottom: 2px solid transparent;
  cursor: pointer;
}
.hot-tab[aria-selected='true'] {
  color: var(--color-link);
  border-bottom-color: var(--color-link);
}
.warm-check {
  display: inline-flex;
  align-items: center;
  gap: 0.45rem;
  font-size: 0.8125rem;
  color: var(--color-ink-700);
  margin-bottom: var(--space-3);
}
.picker-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: 0.55rem;
  max-height: 22rem;
  overflow-y: auto;
}
.picker-item {
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-well);
  overflow: hidden;
}
.picker-item__head {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.7rem 0.85rem;
  border: 0;
  background: #ffffff;
  text-align: left;
  cursor: pointer;
}
.picker-item__head:hover {
  background: var(--color-surface-muted);
}
.picker-item__meta {
  display: block;
  font-size: 0.75rem;
  color: var(--color-ink-500);
  margin-top: 0.15rem;
}
.picker-sessions {
  padding: 0.65rem 0.85rem;
  background: #faf9fc;
  border-top: 1px solid var(--color-border-subtle);
  display: grid;
  gap: 0.5rem;
}
.picker-session-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 0.5rem;
  font-size: 0.8125rem;
}
.picker-session-info {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.45rem;
}
.picker-session-time {
  font-weight: var(--weight-medium);
  color: var(--color-ink-800);
}
</style>
