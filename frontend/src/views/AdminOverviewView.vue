<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import {
  listActivityDetailHotspots,
  listAdminCategories,
  listAdminOutboxEvents,
  listAdminOutboxPublications,
  listAdminUsers,
  listAdminVenues,
  listAdminWaitlistFailures,
  listHotSessionIds,
} from '../api/adminOps'
import AdminLayout from '../components/AdminLayout.vue'
import IconGlyph, { type IconName } from '../components/IconGlyph.vue'
import { useAuth } from '../stores/auth'

const auth = useAuth()
const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')

const loading = ref(false)
const lastUpdated = ref('')
const metrics = ref({
  hotSessions: null as number | null,
  detailHotspots: null as number | null,
  deadOutbox: null as number | null,
  deadPublications: null as number | null,
  waitlistFailures: null as number | null,
  enabledVenues: null as number | null,
  totalVenues: null as number | null,
  enabledCategories: null as number | null,
  totalCategories: null as number | null,
  organizers: null as number | null,
})

const totalAlerts = computed(
  () =>
    (metrics.value.deadOutbox ?? 0)
    + (metrics.value.deadPublications ?? 0)
    + (metrics.value.waitlistFailures ?? 0),
)

const reload = ref(0)

watch([isAdmin, reload], async ([admin], _prev, onCleanup) => {
  if (!admin) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true

  const [
    hotRes,
    detailRes,
    outboxRes,
    pubRes,
    waitlistRes,
    venuesRes,
    catsRes,
    orgRes,
  ] = await Promise.allSettled([
    listHotSessionIds(controller.signal),
    listActivityDetailHotspots(controller.signal),
    listAdminOutboxEvents({ status: 'DEAD', pageNum: 1, pageSize: 1 }, controller.signal),
    listAdminOutboxPublications({ publishStatus: 'DEAD', pageNum: 1, pageSize: 1 }, controller.signal),
    listAdminWaitlistFailures({ pageNum: 1, pageSize: 1 }, controller.signal),
    listAdminVenues({}, controller.signal),
    listAdminCategories({}, controller.signal),
    listAdminUsers({ role: 'ORGANIZER', pageNum: 1, pageSize: 1 }, controller.signal),
  ])

  if (controller.signal.aborted) return

  metrics.value = {
    hotSessions: hotRes.status === 'fulfilled' ? hotRes.value.length : null,
    detailHotspots: detailRes.status === 'fulfilled' ? detailRes.value.length : null,
    deadOutbox: outboxRes.status === 'fulfilled' ? outboxRes.value.total : null,
    deadPublications: pubRes.status === 'fulfilled' ? pubRes.value.total : null,
    waitlistFailures: waitlistRes.status === 'fulfilled' ? waitlistRes.value.total : null,
    enabledVenues:
      venuesRes.status === 'fulfilled'
        ? venuesRes.value.filter((v) => v.status === 'ENABLED').length
        : null,
    totalVenues: venuesRes.status === 'fulfilled' ? venuesRes.value.length : null,
    enabledCategories:
      catsRes.status === 'fulfilled'
        ? catsRes.value.filter((c) => c.status === 'ENABLED').length
        : null,
    totalCategories: catsRes.status === 'fulfilled' ? catsRes.value.length : null,
    organizers: orgRes.status === 'fulfilled' ? orgRes.value.total : null,
  }
  lastUpdated.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
  loading.value = false
}, { immediate: true })

function fmt(val: number | null) {
  return val === null ? '—' : String(val)
}

const shortcuts: { to: string; icon: IconName; title: string; desc: string }[] = [
  { to: '/admin/hotspots', icon: 'flame', title: '热点抢约与详情缓存', desc: '管理高并发热点场次、暂停/恢复通道与详情热点预热名单。' },
  { to: '/admin/reliability', icon: 'activity', title: '消息可靠性与死信', desc: '排查 Outbox、MQ 发布异常与候补死信，支持幂等人工重试。' },
  { to: '/admin/venues', icon: 'building', title: '场馆资料维护', desc: '新增或维护各城市合作场馆，控制活动可选场馆状态。' },
  { to: '/admin/categories', icon: 'tag', title: '活动分类排序', desc: '管理首页与筛选栏展示的活动分类及排序权重。' },
  { to: '/admin/users', icon: 'users', title: '主办方权限管理', desc: '快速检索平台账号，将合作用户设为活动主办方或回收权限。' },
  { to: '/studio', icon: 'layers', title: '进入活动创作台', desc: '以管理员视角管理全平台活动草稿、场次排期与上下线。' },
]
</script>

<template>
  <AdminLayout>
    <div class="admin-page">
      <header class="admin-head">
        <div>
          <h1>运营概览</h1>
          <p class="admin-head__sub">
            查看热点通道、异常死信与基础资源状态。
            <span v-if="lastUpdated">上次刷新 <span class="admin-mono">{{ lastUpdated }}</span></span>
          </p>
        </div>
        <div class="admin-head__actions">
          <button type="button" class="btn btn--secondary btn--pill" :disabled="loading" @click="reload += 1">
            <IconGlyph name="refresh" :size="15" />
            <span>{{ loading ? '刷新中…' : '刷新数据' }}</span>
          </button>
        </div>
      </header>

      <div v-if="totalAlerts > 0" class="admin-alert admin-alert--danger" role="status">
        <span>
          当前有 <strong class="admin-num">{{ totalAlerts }}</strong> 条待处理的消息或候补死信异常（Outbox {{ fmt(metrics.deadOutbox) }} / MQ {{ fmt(metrics.deadPublications) }} / 候补死信 {{ fmt(metrics.waitlistFailures) }}）。
        </span>
        <RouterLink class="btn btn--secondary btn--sm" to="/admin/reliability">前往排查</RouterLink>
      </div>

      <section class="kpi-grid" aria-label="关键运行指标">
        <RouterLink class="kpi-card" to="/admin/hotspots">
          <span class="kpi-card__label">热点抢约场次</span>
          <strong class="kpi-card__value admin-num">{{ fmt(metrics.hotSessions) }}</strong>
          <span class="kpi-card__hint">详情缓存预热 {{ fmt(metrics.detailHotspots) }} 个活动</span>
        </RouterLink>

        <RouterLink class="kpi-card" :class="{ 'kpi-card--warn': totalAlerts > 0 }" to="/admin/reliability">
          <span class="kpi-card__label">待处理死信 / 异常</span>
          <strong class="kpi-card__value admin-num">{{ loading && metrics.deadOutbox === null ? '—' : totalAlerts }}</strong>
          <span class="kpi-card__hint">Outbox {{ fmt(metrics.deadOutbox) }} · MQ {{ fmt(metrics.deadPublications) }} · 候补 {{ fmt(metrics.waitlistFailures) }}</span>
        </RouterLink>

        <RouterLink class="kpi-card" to="/admin/venues">
          <span class="kpi-card__label">启用场馆</span>
          <strong class="kpi-card__value admin-num">{{ fmt(metrics.enabledVenues) }}</strong>
          <span class="kpi-card__hint">共登记 {{ fmt(metrics.totalVenues) }} 个场馆</span>
        </RouterLink>

        <RouterLink class="kpi-card" to="/admin/users">
          <span class="kpi-card__label">活跃主办方</span>
          <strong class="kpi-card__value admin-num">{{ fmt(metrics.organizers) }}</strong>
          <span class="kpi-card__hint">启用分类 {{ fmt(metrics.enabledCategories) }} / {{ fmt(metrics.totalCategories) }}</span>
        </RouterLink>
      </section>

      <section class="admin-panel" aria-label="快捷入口">
        <div class="admin-panel__head">
          <h2 class="admin-panel__title">常用运维模块</h2>
        </div>
        <div class="shortcut-grid">
          <RouterLink v-for="card in shortcuts" :key="card.to" :to="card.to" class="shortcut-card">
            <span class="shortcut-card__icon">
              <IconGlyph :name="card.icon" :size="19" />
            </span>
            <div>
              <h3>{{ card.title }}</h3>
              <p>{{ card.desc }}</p>
            </div>
          </RouterLink>
        </div>
      </section>
    </div>
  </AdminLayout>
</template>

<style scoped>
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-4);
  margin-bottom: var(--space-5);
}

.kpi-card {
  display: flex;
  flex-direction: column;
  gap: 0.35rem;
  padding: 1.15rem 1.2rem;
  background: #ffffff;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  box-shadow: var(--shadow-xs);
  text-decoration: none;
  transition: border-color 140ms ease, box-shadow 140ms ease;
}

.kpi-card:hover {
  border-color: var(--color-border-strong);
  box-shadow: var(--shadow-sm);
}

.kpi-card--warn {
  border-color: #fecdca;
  background: #fffbfa;
}

.kpi-card__label {
  font-size: 0.78rem;
  font-weight: var(--weight-semibold);
  color: var(--color-ink-500);
}

.kpi-card__value {
  font-size: 1.85rem;
  font-weight: var(--weight-heavy);
  color: var(--color-ink-900);
  line-height: 1.15;
}

.kpi-card--warn .kpi-card__value {
  color: #b42318;
}

.kpi-card__hint {
  font-size: 0.78rem;
  color: var(--color-ink-500);
}

.shortcut-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-4);
}

.shortcut-card {
  display: flex;
  align-items: flex-start;
  gap: 0.85rem;
  padding: 1rem;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-well);
  text-decoration: none;
  transition: border-color 140ms ease, background-color 140ms ease;
}

.shortcut-card:hover {
  border-color: var(--color-link);
  background: #fafbff;
}

.shortcut-card__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 38px;
  height: 38px;
  border-radius: 10px;
  background: var(--color-surface-muted);
  color: var(--color-ink-800);
  flex-shrink: 0;
}

.shortcut-card h3 {
  margin: 0 0 0.25rem;
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
  color: var(--color-ink-900);
}

.shortcut-card p {
  margin: 0;
  font-size: 0.8rem;
  line-height: 1.5;
  color: var(--color-ink-500);
}

@media (max-width: 1040px) {
  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .shortcut-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 640px) {
  .kpi-grid,
  .shortcut-grid {
    grid-template-columns: 1fr;
  }
}
</style>
