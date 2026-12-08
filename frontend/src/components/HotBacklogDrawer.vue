<script setup lang="ts">
import { ref, watch } from 'vue'
import { getHotPublishBacklog, type HotPublishBacklog } from '../api/adminOps'
import { errorMessage } from '../api/client'
import IconGlyph from './IconGlyph.vue'

const props = defineProps<{
  sessionId: number | null
}>()

const emit = defineEmits<{ close: [] }>()

const requestIdInput = ref('')
const loading = ref(false)
const errorText = ref('')
const backlog = ref<HotPublishBacklog | null>(null)

const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

watch(() => props.sessionId, (id) => {
  requestIdInput.value = ''
  backlog.value = null
  errorText.value = ''
  if (id !== null) void loadBacklog(id)
}, { immediate: true })

async function loadBacklog(id: number, requestId?: string) {
  loading.value = true
  errorText.value = ''
  try {
    backlog.value = await getHotPublishBacklog(id, requestId)
  } catch (err) {
    errorText.value = errorMessage(err, '暂时无法读取场次积压诊断。')
  } finally {
    loading.value = false
  }
}

function queryRequest() {
  if (props.sessionId === null) return
  const trimmed = requestIdInput.value.trim().toLowerCase()
  if (trimmed && !uuidPattern.test(trimmed)) {
    errorText.value = '申请号必须为标准 UUID 格式（如 550e8400-e29b-41d4-a716-446655440000）。'
    return
  }
  void loadBacklog(props.sessionId, trimmed || undefined)
}

function fmtNum(val: number | null | undefined, suffix = '') {
  return val === null || val === undefined ? '—' : `${val}${suffix}`
}
</script>

<template>
  <div v-if="sessionId !== null" class="admin-modal-backdrop" role="dialog" aria-modal="true" :aria-label="`场次 #${sessionId} 积压诊断`">
    <div class="admin-modal diag-modal">
      <div class="admin-modal__head">
        <h2>热点积压与请求诊断 · <span class="admin-mono">#{{ sessionId }}</span></h2>
        <button type="button" class="btn btn--ghost btn--sm" @click="emit('close')">
          <IconGlyph name="close" :size="16" />
        </button>
      </div>

      <form class="admin-toolbar" @submit.prevent="queryRequest">
        <div class="admin-search" style="max-width: none">
          <IconGlyph name="search" :size="15" />
          <input
            v-model="requestIdInput"
            type="search"
            class="admin-mono"
            placeholder="按申请 UUID 查询单笔进度"
            aria-label="按申请号查询"
          />
        </div>
        <button type="submit" class="btn btn--secondary btn--sm" :disabled="loading">
          {{ loading ? '查询中…' : '查询 / 刷新' }}
        </button>
      </form>

      <div v-if="errorText" class="admin-alert admin-alert--danger" role="alert">{{ errorText }}</div>
      <div v-else-if="loading && !backlog" class="admin-empty">正在读取诊断快照…</div>

      <div v-else-if="backlog" class="diag-body">
        <section class="diag-grid">
          <div class="diag-stat">
            <span>阶段 / 代次</span>
            <strong class="admin-mono">{{ backlog.phase }} · G{{ backlog.generation }}</strong>
          </div>
          <div class="diag-stat">
            <span>待发布积压</span>
            <strong class="admin-num">{{ fmtNum(backlog.pendingCount) }}</strong>
            <small>最久 {{ fmtNum(backlog.oldestPendingAgeMs, ' ms') }} · 到期重试 {{ fmtNum(backlog.dueRetryCount) }}</small>
          </div>
          <div class="diag-stat">
            <span>Stream 滞后</span>
            <strong class="admin-num">{{ fmtNum(backlog.stream?.offsetLag) }}</strong>
            <small>
              已处理 {{ fmtNum(backlog.stream?.processedOffset) }} / 已提交 {{ fmtNum(backlog.stream?.committedOffset) }}
            </small>
          </div>
          <div class="diag-stat">
            <span>Redis 回写积压</span>
            <strong class="admin-num">{{ fmtNum(backlog.redisSync?.pendingCount) }}</strong>
            <small>最久 {{ fmtNum(backlog.redisSync?.oldestAgeMs, ' ms') }}</small>
          </div>
        </section>

        <div v-if="backlog.stream" class="diag-meta">
          <span>Stream: <code class="admin-mono">{{ backlog.stream.streamName }}</code></span>
          <span>状态: <strong>{{ backlog.stream.statsStatus }}</strong></span>
          <span>本机消费者: <strong>{{ backlog.stream.localConsumerActive ? '活跃' : '未持锁' }}</strong></span>
        </div>

        <section v-if="backlog.request" class="diag-request">
          <h3>单笔申请进度</h3>
          <dl class="diag-dl">
            <div><dt>requestId</dt><dd class="admin-mono">{{ backlog.request.requestId }}</dd></div>
            <div><dt>当前阶段</dt><dd class="admin-mono">{{ backlog.request.stage }}</dd></div>
            <div><dt>结果</dt><dd>{{ backlog.request.result || '处理中' }}</dd></div>
            <div><dt>说明</dt><dd>{{ backlog.request.reason || '—' }}</dd></div>
            <div><dt>Stream 偏移</dt><dd class="admin-mono">{{ fmtNum(backlog.request.streamOffset) }}</dd></div>
            <div><dt>停留耗时</dt><dd class="admin-num">{{ fmtNum(backlog.request.stageAgeMs, ' ms') }}</dd></div>
          </dl>
        </section>
      </div>
    </div>
  </div>
</template>

<style scoped>
.diag-modal {
  width: min(44rem, 100%);
}
.diag-body {
  display: grid;
  gap: var(--space-4);
}
.diag-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0.75rem;
}
.diag-stat {
  display: grid;
  gap: 0.25rem;
  padding: 0.85rem;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-well);
  background: #faf9fc;
}
.diag-stat span {
  font-size: 0.75rem;
  color: var(--color-ink-500);
}
.diag-stat strong {
  font-size: 1.15rem;
  color: var(--color-ink-900);
}
.diag-stat small {
  font-size: 0.74rem;
  color: var(--color-ink-500);
}
.diag-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 0.85rem;
  font-size: 0.78rem;
  color: var(--color-ink-500);
}
.diag-request {
  border: 1px solid #c7d7fe;
  background: #f5f8ff;
  border-radius: var(--radius-well);
  padding: 0.9rem;
}
.diag-request h3 {
  margin: 0 0 0.65rem;
  font-size: var(--text-sm);
  color: var(--color-ink-900);
}
.diag-dl {
  margin: 0;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0.55rem 1rem;
}
.diag-dl dt {
  font-size: 0.72rem;
  color: var(--color-ink-500);
}
.diag-dl dd {
  margin: 0.1rem 0 0;
  font-size: 0.78rem;
  color: var(--color-ink-900);
  word-break: break-all;
}
@media (max-width: 640px) {
  .diag-grid,
  .diag-dl {
    grid-template-columns: 1fr;
  }
}
</style>
