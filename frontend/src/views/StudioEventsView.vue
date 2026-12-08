<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import {
  cancelAdminActivity,
  deleteAdminActivity,
  listAdminActivities,
  publishAdminActivity,
} from '../api/admin'
import { errorMessage } from '../api/client'
import ActivityCover from '../components/ActivityCover.vue'
import ConfirmDialog from '../components/ConfirmDialog.vue'
import IconGlyph from '../components/IconGlyph.vue'
import PaginationBar from '../components/PaginationBar.vue'
import StudioLayout from '../components/StudioLayout.vue'
import { useAuth } from '../stores/auth'
import type { ActivityStatus, AdminActivityListItemResponse, PageResponse } from '../types/api'
import { formatDateTime } from '../utils/format'
import { activityStatusLabel, activityStatusTone } from '../utils/studio'

const auth = useAuth()
const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')
const canManageStudio = computed(() =>
  auth.user?.systemRole === 'ADMIN' || auth.user?.systemRole === 'ORGANIZER',
)

const statusTabs: { value: '' | ActivityStatus; label: string }[] = [
  { value: '', label: '全部活动' },
  { value: 'DRAFT', label: '草稿' },
  { value: 'PUBLISHED', label: '已发布' },
  { value: 'CANCELLED', label: '已取消' },
]

const keywordInput = ref('')
const keyword = ref('')
const statusFilter = ref<'' | ActivityStatus>('')
const pageNum = ref(1)
const reload = ref(0)

const pageData = ref<PageResponse<AdminActivityListItemResponse> | null>(null)
const loading = ref(false)
const loadError = ref('')
const feedback = ref<{ tone: 'success' | 'danger'; text: string } | null>(null)
const busyId = ref<number | null>(null)
const pendingConfirm = ref<{ kind: 'delete' | 'cancel'; item: AdminActivityListItemResponse } | null>(null)

watch([canManageStudio, keyword, statusFilter, pageNum, reload], async ([allowed, kw, st, page], _prev, onCleanup) => {
  if (!allowed) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true
  loadError.value = ''
  try {
    const res = await listAdminActivities(
      {
        keyword: kw || undefined,
        status: st || undefined,
        pageNum: page,
        pageSize: 10,
      },
      controller.signal,
    )
    if (controller.signal.aborted) return
    pageData.value = res
  } catch (err) {
    if (!controller.signal.aborted) {
      loadError.value = errorMessage(err, '暂时无法加载活动列表，请重试。')
    }
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })

function submitSearch() {
  keyword.value = keywordInput.value.trim()
  pageNum.value = 1
}

function setStatus(val: '' | ActivityStatus) {
  statusFilter.value = val
  pageNum.value = 1
}

async function handleQuickPublish(item: AdminActivityListItemResponse) {
  if (busyId.value !== null) return
  busyId.value = item.id
  feedback.value = null
  try {
    await publishAdminActivity(item.id)
    feedback.value = { tone: 'success', text: `「${item.title}」已发布上线。` }
    reload.value += 1
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '发布失败，请先确认活动已配置至少一个有效场次。') }
  } finally {
    busyId.value = null
  }
}

async function confirmAction() {
  const target = pendingConfirm.value
  if (!target || busyId.value !== null) return
  busyId.value = target.item.id
  feedback.value = null
  try {
    if (target.kind === 'delete') {
      await deleteAdminActivity(target.item.id)
      feedback.value = { tone: 'success', text: `已删除草稿「${target.item.title}」。` }
    } else {
      await cancelAdminActivity(target.item.id)
      feedback.value = { tone: 'success', text: `已取消活动「${target.item.title}」。` }
    }
    pendingConfirm.value = null
    reload.value += 1
  } catch (err) {
    feedback.value = {
      tone: 'danger',
      text: errorMessage(err, target.kind === 'delete' ? '删除草稿失败，请重试。' : '取消活动失败，请重试。'),
    }
    pendingConfirm.value = null
  } finally {
    busyId.value = null
  }
}
</script>

<template>
  <StudioLayout>
    <div class="studio-page">
      <header class="studio-head">
        <div>
          <h1>活动管理</h1>
          <p class="studio-head__sub">
            {{ isAdmin ? '管理全平台活动、场次排期与发布状态。' : '创建并管理你发起的本地活动与场次排期。' }}
          </p>
        </div>
        <RouterLink class="btn btn--primary btn--pill" to="/studio/new">
          <IconGlyph name="plus" :size="16" />
          <span>创建新活动</span>
        </RouterLink>
      </header>

      <div class="studio-toolbar">
        <form class="studio-search" @submit.prevent="submitSearch">
          <IconGlyph name="search" :size="17" />
          <input
            v-model="keywordInput"
            type="search"
            placeholder="搜索活动名称"
            aria-label="搜索活动名称"
          />
          <button class="btn btn--secondary btn--sm btn--pill" type="submit">搜索</button>
        </form>

        <div class="status-pills" role="tablist" aria-label="按状态筛选活动">
          <button
            v-for="tab in statusTabs"
            :key="tab.value || 'all'"
            type="button"
            role="tab"
            class="status-pill"
            :aria-selected="statusFilter === tab.value"
            @click="setStatus(tab.value)"
          >
            {{ tab.label }}
          </button>
        </div>
      </div>

      <p
        v-if="feedback"
        class="notice studio-notice"
        :class="`notice--${feedback.tone}`"
        :role="feedback.tone === 'danger' ? 'alert' : 'status'"
      >
        {{ feedback.text }}
      </p>

      <div v-if="loading" class="studio-list" aria-busy="true">
        <div v-for="n in 3" :key="n" class="skeleton studio-row-skeleton" aria-hidden="true" />
      </div>

      <div v-else-if="loadError" class="notice notice--danger studio-error" role="alert">
        <p>{{ loadError }}</p>
        <button class="btn btn--secondary" type="button" @click="reload += 1">重试</button>
      </div>

      <div v-else-if="!pageData?.records.length" class="studio-empty">
        <span class="studio-empty__icon" aria-hidden="true"><IconGlyph name="calendar" :size="28" /></span>
        <h2>{{ keyword || statusFilter ? '没有找到符合条件的活动' : '还没有创建过活动' }}</h2>
        <p>{{ keyword || statusFilter ? '试试切换状态筛选或清空搜索关键词。' : '填写活动介绍并添加场次后，就能立刻开放给同城用户预约。' }}</p>
        <RouterLink class="btn btn--primary btn--pill" to="/studio/new">
          <IconGlyph name="plus" :size="16" />
          <span>创建第一场活动</span>
        </RouterLink>
      </div>

      <template v-else>
        <ul class="studio-list">
          <li v-for="item in pageData.records" :key="item.id" class="studio-row">
            <RouterLink class="studio-row__thumb" :to="`/studio/events/${item.id}`">
              <ActivityCover :cover-url="item.coverUrl" :category-name="item.categoryName" :title="item.title" />
            </RouterLink>

            <div class="studio-row__main">
              <div class="studio-row__top">
                <span class="badge" :class="`badge--${activityStatusTone(item.status)}`">
                  {{ activityStatusLabel(item.status) }}
                </span>
                <span class="studio-row__cat">{{ item.categoryName }}</span>
              </div>
              <h2>
                <RouterLink :to="`/studio/events/${item.id}`">{{ item.title }}</RouterLink>
              </h2>
              <p class="studio-row__meta">
                <span><IconGlyph name="pin" :size="14" /> {{ item.venueName }}</span>
                <span>更新于 {{ formatDateTime(item.updatedAt) }}</span>
              </p>
            </div>

            <div class="studio-row__actions">
              <RouterLink class="btn btn--secondary btn--sm" :to="`/studio/events/${item.id}`">
                <IconGlyph name="edit" :size="15" />
                <span>编辑与场次</span>
              </RouterLink>
              <button
                v-if="item.status === 'DRAFT'"
                class="btn btn--primary btn--sm"
                type="button"
                :disabled="busyId === item.id"
                @click="handleQuickPublish(item)"
              >
                {{ busyId === item.id ? '发布中…' : '发布' }}
              </button>
              <button
                v-if="item.status === 'DRAFT'"
                class="btn btn--ghost btn--sm studio-danger-btn"
                type="button"
                :disabled="busyId === item.id"
                @click="pendingConfirm = { kind: 'delete', item }"
              >
                删除草稿
              </button>
              <RouterLink
                v-if="item.status === 'PUBLISHED'"
                class="btn btn--ghost btn--sm"
                :to="`/activities/${item.id}`"
              >
                <IconGlyph name="eye" :size="15" />
                <span>查看前台</span>
              </RouterLink>
              <button
                v-if="item.status === 'PUBLISHED'"
                class="btn btn--ghost btn--sm studio-danger-btn"
                type="button"
                :disabled="busyId === item.id"
                @click="pendingConfirm = { kind: 'cancel', item }"
              >
                取消活动
              </button>
            </div>
          </li>
        </ul>

        <PaginationBar
          :page="pageData.pageNum"
          :total-pages="pageData.totalPages"
          @change="pageNum = $event"
        />
      </template>

      <ConfirmDialog
        v-if="pendingConfirm"
        :title="pendingConfirm.kind === 'delete' ? '删除活动草稿？' : '取消已发布活动？'"
        :message="pendingConfirm.kind === 'delete'
          ? `确定删除草稿「${pendingConfirm.item.title}」吗？删除后无法恢复。`
          : `取消「${pendingConfirm.item.title}」后，前台将不再展示该活动，已有预约也会同步取消。`"
        :confirm-label="pendingConfirm.kind === 'delete' ? '确认删除' : '确认取消活动'"
        :busy="busyId !== null"
        @dismiss="pendingConfirm = null"
        @confirm="confirmAction"
      />
    </div>
  </StudioLayout>
</template>


<style scoped>
.studio-page {
  max-width: 72rem;
  margin-inline: auto;
  padding: clamp(1.5rem, 3vw, 2.5rem) clamp(1rem, 2.5vw, 2rem) var(--space-12);
}

.studio-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  margin-bottom: var(--space-6);
}

.studio-head h1 {
  margin: 0;
  color: var(--color-ink-900);
  font-family: var(--font-display);
  font-size: clamp(1.65rem, 3vw, 2.1rem);
  font-weight: var(--weight-bold);
  letter-spacing: var(--tracking-display);
}

.studio-head__sub {
  margin: 0.3rem 0 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

.studio-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.9rem;
  margin-bottom: var(--space-5);
}

.studio-search {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  flex: 1;
  min-width: 15rem;
  max-width: 26rem;
  padding: 0.3rem 0.45rem 0.3rem 0.85rem;
  border-radius: var(--radius-pill);
  border: 1px solid var(--color-border-default);
  background: #ffffff;
  color: var(--color-ink-500);
}

.studio-search input {
  flex: 1;
  min-width: 0;
  min-height: 0;
  border: 0;
  background: transparent;
  padding: 0.35rem 0;
  color: var(--color-ink-900);
  font: inherit;
  font-size: var(--text-sm);
  outline: none;
}

.status-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 0.45rem;
}

.status-pill {
  padding: 0.45rem 0.9rem;
  border-radius: var(--radius-pill);
  border: 1px solid var(--color-border-subtle);
  background: #ffffff;
  color: var(--color-ink-700);
  font: inherit;
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease, border-color 140ms ease;
}

.status-pill[aria-selected='true'] {
  background: var(--color-ink-900);
  border-color: var(--color-ink-900);
  color: #ffffff;
}

.studio-notice,
.studio-error {
  margin-bottom: var(--space-5);
}

.studio-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
}

.studio-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: 0.9rem;
}

.studio-row-skeleton {
  height: 7.2rem;
  border-radius: var(--radius-card);
}

.studio-row {
  display: grid;
  grid-template-columns: 136px minmax(0, 1fr) auto;
  align-items: center;
  gap: 1.15rem;
  padding: 1rem 1.2rem;
  border-radius: var(--radius-card);
  border: 1px solid var(--color-border-subtle);
  background: #ffffff;
  transition: box-shadow 150ms ease, border-color 150ms ease;
}

.studio-row:hover {
  box-shadow: var(--shadow-sm);
  border-color: var(--color-border-default);
}

.studio-row__thumb {
  display: block;
  border-radius: 10px;
  overflow: hidden;
}

.studio-row__main {
  min-width: 0;
}

.studio-row__top {
  display: flex;
  align-items: center;
  gap: 0.55rem;
  margin-bottom: 0.35rem;
}

.studio-row__cat {
  color: var(--color-ink-500);
  font-size: 0.8rem;
  font-weight: var(--weight-semibold);
}

.studio-row h2 {
  margin: 0;
  font-size: var(--text-md);
  font-weight: var(--weight-bold);
  color: var(--color-ink-900);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.studio-row h2 a {
  color: inherit;
  text-decoration: none;
}

.studio-row h2 a:hover {
  color: var(--color-link);
}

.studio-row__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 0.35rem 1rem;
  margin: 0.35rem 0 0;
  color: var(--color-ink-500);
  font-size: 0.82rem;
}

.studio-row__meta span {
  display: inline-flex;
  align-items: center;
  gap: 0.25rem;
}

.studio-row__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: flex-end;
  gap: 0.5rem;
}

.btn--sm {
  min-height: 36px;
  padding: 0 0.85rem;
  font-size: 0.82rem;
}

.studio-danger-btn {
  color: var(--color-danger-text, #b42318);
}

.studio-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: 0.65rem;
  padding: 3.5rem 1.5rem;
  border-radius: var(--radius-card);
  border: 1px solid var(--color-border-subtle);
  background: #ffffff;
}

.studio-empty__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 64px;
  height: 64px;
  border-radius: 50%;
  background: #f5f3fa;
  color: var(--color-ink-500);
}

.studio-empty h2 {
  margin: 0.25rem 0 0;
  font-size: var(--text-lg);
  color: var(--color-ink-900);
}

.studio-empty p {
  margin: 0 0 0.5rem;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

@media (max-width: 860px) {
  .studio-row {
    grid-template-columns: 96px minmax(0, 1fr);
  }

  .studio-row__actions {
    grid-column: 1 / -1;
    justify-content: flex-start;
  }
}

@media (max-width: 560px) {
  .studio-head {
    flex-direction: column;
    align-items: flex-start;
  }

  .studio-row {
    grid-template-columns: 1fr;
  }
}
</style>
