<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import {
  cancelAdminSession,
  createAdminSession,
  deleteAdminSession,
  updateAdminSession,
} from '../api/admin'
import { listHotSessionIds } from '../api/adminOps'
import { errorMessage } from '../api/client'
import { useAuth } from '../stores/auth'
import type { ActivityStatus, AdminActivitySessionResponse } from '../types/api'
import { formatDateTime, formatSessionTime } from '../utils/format'
import {
  defaultSessionFormTimes,
  sessionStatusLabel,
  sessionStatusTone,
  toDateTimeInput,
  toLocalDateTimePayload,
} from '../utils/studio'
import ConfirmDialog from './ConfirmDialog.vue'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{
  activityId: number
  activityStatus: ActivityStatus
  sessions: AdminActivitySessionResponse[]
  loading: boolean
}>()

const emit = defineEmits<{ refresh: [] }>()

const showForm = ref(false)
const editingId = ref<number | null>(null)
const saving = ref(false)
const busySessionId = ref<number | null>(null)
const formError = ref('')
const feedback = ref<{ tone: 'success' | 'danger'; text: string } | null>(null)
const confirmTarget = ref<{ kind: 'delete' | 'cancel'; session: AdminActivitySessionResponse } | null>(null)

const form = reactive({
  ...defaultSessionFormTimes(),
  locationDetail: '',
  capacity: 20,
  reason: '',
})

const auth = useAuth()
const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')
const hotSessionIds = ref<Set<number>>(new Set())

watch(isAdmin, async (admin, _prev, onCleanup) => {
  if (!admin) {
    hotSessionIds.value = new Set()
    return
  }
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  try {
    const ids = await listHotSessionIds(controller.signal)
    if (!controller.signal.aborted) hotSessionIds.value = new Set(ids)
  } catch {
    // Hot session badges are optional hints; never block session editing.
  }
}, { immediate: true })

const isCancelled = computed(() => props.activityStatus === 'CANCELLED')
const scheduledCount = computed(() => props.sessions.filter((s) => s.status === 'SCHEDULED').length)

function openCreateForm() {
  editingId.value = null
  Object.assign(form, defaultSessionFormTimes(), { locationDetail: '', capacity: 20, reason: '' })
  formError.value = ''
  showForm.value = true
}

function openEditForm(session: AdminActivitySessionResponse) {
  editingId.value = session.id
  form.startTime = toDateTimeInput(session.startTime)
  form.endTime = toDateTimeInput(session.endTime)
  form.bookingStartTime = toDateTimeInput(session.bookingStartTime)
  form.bookingEndTime = toDateTimeInput(session.bookingEndTime)
  form.locationDetail = session.locationDetail ?? ''
  form.capacity = session.capacity
  form.reason = ''
  formError.value = ''
  showForm.value = true
}

function closeForm() {
  showForm.value = false
  editingId.value = null
  formError.value = ''
}

async function submitForm() {
  if (saving.value) return
  formError.value = ''
  feedback.value = null

  if (!form.startTime || !form.endTime || !form.bookingStartTime || !form.bookingEndTime) {
    formError.value = '请完整填写场次时间和预约开放时间。'
    return
  }
  if (form.endTime <= form.startTime) {
    formError.value = '场次结束时间必须晚于开始时间。'
    return
  }
  if (form.bookingEndTime <= form.bookingStartTime) {
    formError.value = '预约截止时间必须晚于开放时间。'
    return
  }
  if (!Number.isInteger(form.capacity) || form.capacity < 1) {
    formError.value = '开放名额必须为大于 0 的整数。'
    return
  }

  saving.value = true
  try {
    const payload = {
      startTime: toLocalDateTimePayload(form.startTime),
      endTime: toLocalDateTimePayload(form.endTime),
      bookingStartTime: toLocalDateTimePayload(form.bookingStartTime),
      bookingEndTime: toLocalDateTimePayload(form.bookingEndTime),
      locationDetail: form.locationDetail.trim() || null,
      capacity: form.capacity,
    }
    if (editingId.value !== null) {
      await updateAdminSession(props.activityId, editingId.value, {
        ...payload,
        reason: form.reason.trim() || null,
      })
      feedback.value = { tone: 'success', text: '场次信息已更新。' }
    } else {
      await createAdminSession(props.activityId, payload)
      feedback.value = { tone: 'success', text: '新场次已添加。' }
    }
    closeForm()
    emit('refresh')
  } catch (err) {
    formError.value = errorMessage(err, '保存场次失败，请核对时间范围和名额设置。')
  } finally {
    saving.value = false
  }
}

async function confirmRemoveOrCancel() {
  const target = confirmTarget.value
  if (!target || busySessionId.value !== null) return
  busySessionId.value = target.session.id
  feedback.value = null
  try {
    if (target.kind === 'delete') {
      await deleteAdminSession(props.activityId, target.session.id)
      feedback.value = { tone: 'success', text: '场次已删除。' }
    } else {
      await cancelAdminSession(props.activityId, target.session.id)
      feedback.value = { tone: 'success', text: '场次已发起取消。' }
    }
    confirmTarget.value = null
    emit('refresh')
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '操作失败，请重试。') }
    confirmTarget.value = null
  } finally {
    busySessionId.value = null
  }
}
</script>

<template>
  <div class="sessions-step">
    <section class="builder-card">
      <div class="builder-card__head">
        <div>
          <h2>场次与名额排期</h2>
          <p class="builder-card__desc">
            设置活动开始时间、开放预约时段和可预约名额。当前有 {{ scheduledCount }} 个开放场次。
          </p>
        </div>
        <button
          v-if="!isCancelled && !showForm"
          class="btn btn--primary btn--pill"
          type="button"
          @click="openCreateForm"
        >
          <IconGlyph name="plus" :size="16" />
          <span>添加场次</span>
        </button>
      </div>

      <p
        v-if="feedback"
        class="notice step-notice"
        :class="`notice--${feedback.tone}`"
        :role="feedback.tone === 'danger' ? 'alert' : 'status'"
      >
        {{ feedback.text }}
      </p>

      <form v-if="showForm" class="session-form" @submit.prevent="submitForm">
        <h3>{{ editingId !== null ? '编辑场次' : '新增场次' }}</h3>
        <p v-if="formError" class="notice notice--danger" role="alert">{{ formError }}</p>

        <div class="form-grid">
          <label class="field">
            <span>场次开始时间</span>
            <input v-model="form.startTime" type="datetime-local" required />
          </label>
          <label class="field">
            <span>场次结束时间</span>
            <input v-model="form.endTime" type="datetime-local" required />
          </label>
          <label class="field">
            <span>预约开放时间</span>
            <input v-model="form.bookingStartTime" type="datetime-local" required />
          </label>
          <label class="field">
            <span>预约截止时间</span>
            <input v-model="form.bookingEndTime" type="datetime-local" required />
          </label>
          <label class="field">
            <span>开放名额（人）</span>
            <input v-model.number="form.capacity" type="number" min="1" max="5000" required />
          </label>
          <label class="field">
            <span>集合地点说明（选填）</span>
            <input v-model="form.locationDetail" type="text" maxlength="255" placeholder="例如：A 馆 3 号场地集合" />
          </label>
        </div>

        <label v-if="editingId !== null && activityStatus === 'PUBLISHED'" class="field field--full">
          <span>变更原因（调整时间或地点时必填）</span>
          <input v-model="form.reason" type="text" maxlength="200" placeholder="例如：因天气原因顺延一小时" />
        </label>

        <div class="session-form__actions">
          <button class="btn btn--secondary" type="button" :disabled="saving" @click="closeForm">取消</button>
          <button class="btn btn--primary" type="submit" :disabled="saving">
            {{ saving ? '保存中…' : editingId !== null ? '保存场次修改' : '保存并添加场次' }}
          </button>
        </div>
      </form>

      <div v-if="loading" class="session-list" aria-busy="true">
        <div class="skeleton session-skel" aria-hidden="true" />
      </div>

      <div v-else-if="!sessions.length" class="session-empty">
        <p>还没有配置任何场次。至少添加一个有效场次后，才能将活动发布上线。</p>
        <button v-if="!isCancelled && !showForm" class="btn btn--secondary btn--pill" type="button" @click="openCreateForm">
          立即添加第一个场次
        </button>
      </div>

      <ul v-else class="session-list">
        <li v-for="s in sessions" :key="s.id" class="session-item">
          <div class="session-item__main">
            <div class="session-item__top">
              <strong>{{ formatSessionTime(s.startTime, s.endTime) }}</strong>
              <span class="badge" :class="`badge--${sessionStatusTone(s.status)}`">
                {{ sessionStatusLabel(s.status) }}
              </span>
              <span v-if="isAdmin && hotSessionIds.has(s.id)" class="badge badge--hot">
                热点通道
              </span>
              <RouterLink
                v-if="isAdmin && hotSessionIds.has(s.id)"
                to="/admin/hotspots"
                class="session-hot-link"
              >
                前往热点运维暂停 →
              </RouterLink>
            </div>
            <p class="session-item__meta">
              <span>名额：剩余 {{ s.remainingCapacity }} / {{ s.capacity }}</span>
              <span>预约窗口：{{ formatDateTime(s.bookingStartTime) }} 至 {{ formatDateTime(s.bookingEndTime) }}</span>
              <span v-if="s.locationDetail">集合点：{{ s.locationDetail }}</span>
            </p>
          </div>
          <div v-if="!isCancelled && s.status === 'SCHEDULED'" class="session-item__actions">
            <button class="btn btn--secondary btn--sm" type="button" @click="openEditForm(s)">编辑</button>
            <button
              v-if="activityStatus === 'DRAFT'"
              class="btn btn--ghost btn--sm session-danger"
              type="button"
              :disabled="busySessionId === s.id"
              @click="confirmTarget = { kind: 'delete', session: s }"
            >
              删除
            </button>
            <button
              v-else
              class="btn btn--ghost btn--sm session-danger"
              type="button"
              :disabled="busySessionId === s.id"
              @click="confirmTarget = { kind: 'cancel', session: s }"
            >
              取消场次
            </button>
          </div>
        </li>
      </ul>
    </section>

    <ConfirmDialog
      v-if="confirmTarget"
      :title="confirmTarget.kind === 'delete' ? '删除该场次？' : '取消该场次？'"
      :message="confirmTarget.kind === 'delete'
        ? '删除后将移除该场次排期，无法恢复。'
        : '取消该场次后将关闭预约并通知已预约用户，确定继续吗？'"
      :confirm-label="confirmTarget.kind === 'delete' ? '确认删除' : '确认取消场次'"
      :busy="busySessionId !== null"
      @dismiss="confirmTarget = null"
      @confirm="confirmRemoveOrCancel"
    />
  </div>
</template>


<style scoped>
.builder-card {
  padding: clamp(1.25rem, 2.5vw, 1.75rem);
  border-radius: 16px;
  border: 1px solid var(--color-border-subtle);
  background: #ffffff;
  box-shadow: 0 2px 8px rgba(30, 10, 60, 0.03);
}

.builder-card__head {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-4);
  margin-bottom: var(--space-5);
}

.builder-card__head h2 {
  margin: 0;
  color: var(--color-ink-900);
  font-size: var(--text-xl);
  font-weight: var(--weight-heavy);
}

.builder-card__desc {
  margin: 0.3rem 0 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

.step-notice {
  margin-bottom: var(--space-4);
}

.session-form {
  padding: 1.25rem;
  margin-bottom: var(--space-5);
  border-radius: 14px;
  border: 1px solid #d9d6fe;
  background: #faf9ff;
}

.session-form h3 {
  margin: 0 0 var(--space-4);
  font-size: var(--text-md);
  color: var(--color-ink-900);
}

.form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0.9rem 1rem;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 0.35rem;
}

.field--full {
  margin-top: 0.9rem;
}

.field span {
  color: var(--color-ink-700);
  font-size: 0.82rem;
  font-weight: var(--weight-semibold);
}

.field input {
  width: 100%;
  min-height: 42px;
  padding: 0.5rem 0.75rem;
  border-radius: 10px;
  border: 1px solid var(--color-border-default);
  background: #ffffff;
  color: var(--color-ink-900);
  font: inherit;
  font-size: var(--text-sm);
}

.session-form__actions {
  display: flex;
  justify-content: flex-end;
  gap: 0.65rem;
  margin-top: 1.15rem;
}

.session-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: 0.85rem;
}

.session-skel {
  height: 5.5rem;
  border-radius: 12px;
}

.session-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
  padding: 1rem 1.15rem;
  border-radius: 12px;
  border: 1px solid var(--color-border-subtle);
  background: var(--color-surface-subtle);
}

.session-item__main {
  min-width: 0;
}

.session-item__top {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.55rem;
}

.session-item__top strong {
  color: var(--color-ink-900);
  font-size: var(--text-base);
}

.session-item__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 0.35rem 1.1rem;
  margin: 0.4rem 0 0;
  color: var(--color-ink-500);
  font-size: 0.82rem;
}

.session-item__actions {
  display: flex;
  align-items: center;
  gap: 0.45rem;
  flex-shrink: 0;
}

.btn--sm {
  min-height: 36px;
  padding: 0 0.8rem;
  font-size: 0.82rem;
}

.session-danger {
  color: var(--color-danger-text, #b42318);
}

.session-hot-link {
  font-size: 0.78rem;
  font-weight: var(--weight-semibold);
  color: var(--color-link);
  text-decoration: none;
}

.session-hot-link:hover {
  text-decoration: underline;
}

.session-empty {
  padding: 2rem 1.25rem;
  border-radius: 12px;
  border: 1px dashed var(--color-border-strong);
  background: var(--color-surface-subtle);
  text-align: center;
}

.session-empty p {
  margin: 0 0 0.9rem;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

@media (max-width: 680px) {
  .form-grid {
    grid-template-columns: 1fr;
  }

  .session-item {
    flex-direction: column;
    align-items: flex-start;
  }
}
</style>
