<script setup lang="ts">
import { ref, watch } from 'vue'
import IconGlyph from './IconGlyph.vue'

export interface RetryAuditTarget {
  kind: 'outbox' | 'publication' | 'waitlist'
  eventId: string
  title: string
  hint: string
}

const props = defineProps<{
  target: RetryAuditTarget | null
  busy: boolean
  errorText: string
}>()

const emit = defineEmits<{
  close: []
  submit: [payload: { requestId: string; reason: string }]
}>()

const presets = [
  '下游依赖已恢复，发起幂等人工重试',
  '已核对业务状态一致，补发该事件',
  '瞬时超时进入死信，确认安全后恢复',
]

const requestId = ref('')
const reason = ref('')
const copied = ref(false)
const localError = ref('')

function generateUuid(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID().toLowerCase()
  }
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = Math.floor(Math.random() * 16)
    const v = c === 'x' ? r : (r & 0x3) | 0x8
    return v.toString(16)
  })
}

watch(() => props.target, (next) => {
  if (!next) return
  requestId.value = generateUuid()
  reason.value = ''
  copied.value = false
  localError.value = ''
})

async function copyRequestId() {
  try {
    await navigator.clipboard.writeText(requestId.value)
    copied.value = true
    window.setTimeout(() => { copied.value = false }, 1800)
  } catch {
    copied.value = false
  }
}

function submit() {
  localError.value = ''
  const trimmed = reason.value.trim()
  if (!trimmed) {
    localError.value = '请填写本次重试/恢复的操作理由（最多 200 字）。'
    return
  }
  if (trimmed.length > 200) {
    localError.value = '操作理由不能超过 200 个字符。'
    return
  }
  emit('submit', { requestId: requestId.value, reason: trimmed })
}
</script>

<template>
  <div v-if="target" class="admin-modal-backdrop" role="dialog" aria-modal="true" :aria-label="target.title">
    <div class="admin-modal">
      <div class="admin-modal__head">
        <h2>{{ target.title }}</h2>
        <button type="button" class="btn btn--ghost btn--sm" :disabled="busy" @click="emit('close')">
          <IconGlyph name="close" :size="16" />
        </button>
      </div>

      <p class="admin-head__sub" style="margin-top: 0; margin-bottom: var(--space-4)">{{ target.hint }}</p>

      <form class="admin-form" @submit.prevent="submit">
        <div v-if="localError || errorText" class="admin-alert admin-alert--danger" role="alert">
          {{ localError || errorText }}
        </div>

        <div class="admin-field">
          <label>目标事件 ID</label>
          <input :value="target.eventId" class="admin-mono" readonly />
        </div>

        <div class="admin-field">
          <label for="audit-request-id">幂等请求编号（requestId，同弹窗重试将自动复用）</label>
          <div class="req-id-row">
            <input id="audit-request-id" :value="requestId" class="admin-mono" readonly />
            <button type="button" class="btn btn--secondary btn--sm" @click="copyRequestId">
              <IconGlyph :name="copied ? 'check' : 'copy'" :size="15" />
              <span>{{ copied ? '已复制' : '复制' }}</span>
            </button>
          </div>
        </div>

        <div class="admin-field">
          <label for="audit-reason">操作理由 *（{{ reason.trim().length }} / 200）</label>
          <div class="preset-row">
            <button
              v-for="text in presets"
              :key="text"
              type="button"
              class="preset-pill"
              @click="reason = text"
            >
              {{ text }}
            </button>
          </div>
          <textarea
            id="audit-reason"
            v-model="reason"
            rows="3"
            maxlength="200"
            placeholder="请记录排障结论或重试原因，便于审计追踪"
            required
          />
        </div>

        <div class="admin-modal__foot">
          <button type="button" class="btn btn--secondary" :disabled="busy" @click="emit('close')">取消</button>
          <button type="submit" class="btn btn--primary" :disabled="busy">
            {{ busy ? '提交中…' : '确认提交' }}
          </button>
        </div>
      </form>
    </div>
  </div>
</template>

<style scoped>
.req-id-row {
  display: flex;
  align-items: center;
  gap: 0.5rem;
}
.req-id-row input {
  flex: 1;
  background: var(--color-surface-muted);
}
.preset-row {
  display: flex;
  flex-wrap: wrap;
  gap: 0.4rem;
  margin-bottom: 0.25rem;
}
.preset-pill {
  border: 1px solid var(--color-border-strong);
  border-radius: var(--radius-pill);
  background: #ffffff;
  color: var(--color-ink-700);
  font-size: 0.74rem;
  padding: 0.25rem 0.65rem;
  cursor: pointer;
}
.preset-pill:hover {
  border-color: var(--color-link);
  color: var(--color-link);
}
</style>
