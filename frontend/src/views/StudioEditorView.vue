<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { listCategories, listVenues } from '../api/activities'
import {
  cancelAdminActivity,
  createAdminActivity,
  getAdminActivity,
  listAdminSessions,
  publishAdminActivity,
  updateAdminActivity,
} from '../api/admin'
import { errorMessage } from '../api/client'
import ActivityCover from '../components/ActivityCover.vue'
import ConfirmDialog from '../components/ConfirmDialog.vue'
import IconGlyph from '../components/IconGlyph.vue'
import StudioLayout from '../components/StudioLayout.vue'
import StudioSessionsStep from '../components/StudioSessionsStep.vue'
import { useAuth } from '../stores/auth'
import type {
  ActivityCategoryResponse,
  AdminActivityResponse,
  AdminActivitySessionResponse,
  VenueResponse,
} from '../types/api'
import { formatDateTime } from '../utils/format'
import { activityStatusLabel, activityStatusTone } from '../utils/studio'

type StepId = 'details' | 'sessions' | 'publish'

const route = useRoute()
const router = useRouter()
const auth = useAuth()

const canManageStudio = computed(() =>
  auth.user?.systemRole === 'ADMIN' || auth.user?.systemRole === 'ORGANIZER',
)
const routeId = computed(() => {
  const raw = Number(route.params.id)
  return Number.isSafeInteger(raw) && raw > 0 ? raw : null
})

const categories = ref<ActivityCategoryResponse[]>([])
const venues = ref<VenueResponse[]>([])
const activity = ref<AdminActivityResponse | null>(null)
const sessions = ref<AdminActivitySessionResponse[]>([])

const loadingPage = ref(false)
const sessionsLoading = ref(false)
const saving = ref(false)
const publishing = ref(false)
const cancelling = ref(false)
const showCancelDialog = ref(false)
const loadError = ref('')
const feedback = ref<{ tone: 'success' | 'danger'; text: string } | null>(null)
const activeStep = ref<StepId>('details')

const form = reactive({
  title: '',
  summary: '',
  categoryId: 0,
  venueId: 0,
  coverUrl: '',
  description: '',
  reason: '',
})

const selectedCategoryName = computed(
  () => categories.value.find((c) => c.id === form.categoryId)?.name ?? '本地活动',
)
const selectedVenue = computed(() => venues.value.find((v) => v.id === form.venueId) ?? null)
const scheduledSessionCount = computed(
  () => sessions.value.filter((s) => s.status === 'SCHEDULED').length,
)
const canUnlockLaterSteps = computed(() => activity.value !== null)
const isCancelled = computed(() => activity.value?.status === 'CANCELLED')

const steps = computed(() => [
  {
    id: 'details' as const,
    num: 1,
    title: '活动页面',
    desc: '封面、标题、分类与场馆',
    locked: false,
    done: activity.value !== null,
  },
  {
    id: 'sessions' as const,
    num: 2,
    title: '添加场次',
    desc: activity.value ? `已配置 ${scheduledSessionCount.value} 个开放场次` : '保存草稿后解锁',
    locked: !canUnlockLaterSteps.value,
    done: scheduledSessionCount.value > 0,
  },
  {
    id: 'publish' as const,
    num: 3,
    title: '发布上线',
    desc: activity.value?.status === 'PUBLISHED' ? '已正式上线' : '核对信息并开放预约',
    locked: !canUnlockLaterSteps.value,
    done: activity.value?.status === 'PUBLISHED',
  },
])

function syncFormFromActivity(item: AdminActivityResponse) {
  form.title = item.title
  form.summary = item.summary ?? ''
  form.categoryId = item.categoryId
  form.venueId = item.venueId
  form.coverUrl = item.coverUrl ?? ''
  form.description = item.description ?? ''
  form.reason = ''
}

async function loadMeta() {
  const [catRes, venueRes] = await Promise.allSettled([listCategories(), listVenues()])
  if (catRes.status === 'fulfilled') {
    categories.value = [...catRes.value].sort((a, b) => a.sortOrder - b.sortOrder)
    if (!form.categoryId && categories.value[0]) form.categoryId = categories.value[0].id
  }
  if (venueRes.status === 'fulfilled') {
    venues.value = venueRes.value
    if (!form.venueId && venues.value[0]) form.venueId = venues.value[0].id
  }
}

async function loadSessions() {
  if (!activity.value) return
  sessionsLoading.value = true
  try {
    sessions.value = await listAdminSessions(activity.value.id)
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '加载场次失败，请刷新重试。') }
  } finally {
    sessionsLoading.value = false
  }
}

watch([canManageStudio, routeId], async ([allowed, id], _prev, onCleanup) => {
  if (!allowed) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  feedback.value = null
  loadError.value = ''

  if (!id) {
    activity.value = null
    sessions.value = []
    activeStep.value = 'details'
    form.title = ''
    form.summary = ''
    form.coverUrl = ''
    form.description = ''
    form.reason = ''
    form.categoryId = categories.value[0]?.id ?? 0
    form.venueId = venues.value[0]?.id ?? 0
    return
  }

  if (activity.value?.id === id) {
    const stepQuery = route.query.step
    if (stepQuery === 'sessions' || stepQuery === 'publish') activeStep.value = stepQuery
    return
  }

  loadingPage.value = true
  try {
    const [act, sess] = await Promise.all([
      getAdminActivity(id, controller.signal),
      listAdminSessions(id, controller.signal),
    ])
    if (controller.signal.aborted) return
    activity.value = act
    sessions.value = sess
    syncFormFromActivity(act)
    const stepQuery = route.query.step
    if (stepQuery === 'sessions' || stepQuery === 'publish') activeStep.value = stepQuery
  } catch (err) {
    if (!controller.signal.aborted) {
      loadError.value = errorMessage(err, '暂时无法加载该活动，请返回列表重试。')
    }
  } finally {
    if (!controller.signal.aborted) loadingPage.value = false
  }
}, { immediate: true })

onMounted(loadMeta)

function switchStep(id: StepId) {
  if (id !== 'details' && !canUnlockLaterSteps.value) return
  feedback.value = null
  activeStep.value = id
}

async function saveDetails(advanceToSessions: boolean) {
  if (saving.value || isCancelled.value) return
  feedback.value = null
  if (!form.title.trim() || !form.summary.trim() || !form.description.trim()) {
    feedback.value = { tone: 'danger', text: '请完整填写活动标题、一句话亮点与详细介绍。' }
    return
  }
  if (!form.categoryId || !form.venueId) {
    feedback.value = { tone: 'danger', text: '请选择活动分类和举办场馆。' }
    return
  }
  saving.value = true
  try {
    if (!activity.value) {
      const created = await createAdminActivity({
        categoryId: form.categoryId,
        venueId: form.venueId,
        title: form.title.trim(),
        summary: form.summary.trim(),
        description: form.description.trim(),
        coverUrl: form.coverUrl.trim() || null,
      })
      activity.value = created
      feedback.value = { tone: 'success', text: '活动草稿已创建，接下来请添加场次排期。' }
      await router.replace({ path: `/studio/events/${created.id}`, query: advanceToSessions ? { step: 'sessions' } : {} })
      if (advanceToSessions) activeStep.value = 'sessions'
    } else {
      const updated = await updateAdminActivity(activity.value.id, {
        categoryId: form.categoryId,
        venueId: form.venueId,
        title: form.title.trim(),
        summary: form.summary.trim(),
        description: form.description.trim(),
        coverUrl: form.coverUrl.trim(),
        reason: form.reason.trim() || null,
      })
      activity.value = updated
      form.reason = ''
      feedback.value = { tone: 'success', text: '活动页面修改已保存。' }
      if (advanceToSessions) activeStep.value = 'sessions'
    }
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '保存活动信息失败，请核对填写内容。') }
  } finally {
    saving.value = false
  }
}

async function handlePublish() {
  if (!activity.value || publishing.value) return
  publishing.value = true
  feedback.value = null
  try {
    const published = await publishAdminActivity(activity.value.id)
    activity.value = published
    feedback.value = { tone: 'success', text: '活动已正式发布上线，现在可以接受预约。' }
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '发布失败，请确认至少存在一个有效开放场次。') }
  } finally {
    publishing.value = false
  }
}

async function handleCancelActivity() {
  if (!activity.value || cancelling.value) return
  cancelling.value = true
  feedback.value = null
  try {
    const cancelled = await cancelAdminActivity(activity.value.id)
    activity.value = cancelled
    showCancelDialog.value = false
    feedback.value = { tone: 'success', text: '活动已取消。' }
  } catch (err) {
    showCancelDialog.value = false
    feedback.value = { tone: 'danger', text: errorMessage(err, '取消活动失败，请重试。') }
  } finally {
    cancelling.value = false
  }
}
</script>

<template>
  <StudioLayout>
    <div class="editor-shell">
      <aside class="editor-sidebar" aria-label="活动创建步骤">
        <RouterLink class="back-link" to="/studio">
          <IconGlyph name="chevronLeft" :size="16" />
          <span>返回活动管理</span>
        </RouterLink>

        <div class="draft-card">
          <span
            class="badge"
            :class="`badge--${activity ? activityStatusTone(activity.status) : 'warning'}`"
          >
            {{ activity ? activityStatusLabel(activity.status) : '未保存草稿' }}
          </span>
          <h2 class="draft-card__title">{{ form.title.trim() || '未命名活动' }}</h2>
          <p class="draft-card__meta">
            <IconGlyph name="pin" :size="14" />
            <span>{{ selectedVenue ? `${selectedVenue.city} · ${selectedVenue.name}` : '待选择举办场馆' }}</span>
          </p>
          <p v-if="activity" class="draft-card__time">最近更新：{{ formatDateTime(activity.updatedAt) }}</p>
          <RouterLink
            v-if="activity?.status === 'PUBLISHED'"
            class="draft-card__preview"
            :to="`/activities/${activity.id}`"
          >
            <IconGlyph name="eye" :size="15" />
            <span>查看前台页面</span>
          </RouterLink>
        </div>

        <ol class="step-list">
          <li v-for="step in steps" :key="step.id">
            <button
              type="button"
              class="step-btn"
              :class="{
                'step-btn--active': activeStep === step.id,
                'step-btn--done': step.done,
              }"
              :disabled="step.locked"
              @click="switchStep(step.id)"
            >
              <span class="step-btn__badge" aria-hidden="true">
                <IconGlyph v-if="step.done && activeStep !== step.id" name="check" :size="14" />
                <template v-else>{{ step.num }}</template>
              </span>
              <span class="step-btn__text">
                <strong>{{ step.title }}</strong>
                <small>{{ step.desc }}</small>
              </span>
            </button>
          </li>
        </ol>
      </aside>

      <div class="editor-main">
        <div class="editor-content">
          <div v-if="loadingPage" class="builder-stack" aria-busy="true">
            <div class="skeleton editor-skel" aria-hidden="true" />
            <div class="skeleton editor-skel" aria-hidden="true" />
          </div>

          <div v-else-if="loadError" class="notice notice--danger" role="alert">
            <p>{{ loadError }}</p>
            <RouterLink class="btn btn--secondary" to="/studio">返回活动列表</RouterLink>
          </div>

          <template v-else>
            <p
              v-if="feedback"
              class="notice editor-notice"
              :class="`notice--${feedback.tone}`"
              :role="feedback.tone === 'danger' ? 'alert' : 'status'"
            >
              {{ feedback.text }}
            </p>

            <form
              v-if="activeStep === 'details'"
              id="studio-details-form"
              class="builder-stack"
              @submit.prevent="saveDetails(true)"
            >
              <section class="builder-card">
                <div class="builder-card__top">
                  <h2>活动封面</h2>
                  <span class="builder-card__hint">不填写时自动使用对应分类默认封面</span>
                </div>
                <div class="cover-preview">
                  <ActivityCover
                    :cover-url="form.coverUrl.trim() || null"
                    :category-name="selectedCategoryName"
                    :title="form.title || '活动封面预览'"
                  />
                </div>
                <label class="field">
                  <span>封面图片链接（选填）</span>
                  <input
                    v-model="form.coverUrl"
                    type="url"
                    maxlength="500"
                    :disabled="isCancelled"
                    placeholder="https://example.com/cover.jpg"
                  />
                </label>
              </section>

              <section class="builder-card">
                <h2>活动标题与亮点</h2>
                <div class="field-stack">
                  <label class="field">
                    <span>活动标题 *</span>
                    <input
                      v-model="form.title"
                      type="text"
                      maxlength="100"
                      required
                      :disabled="isCancelled"
                      placeholder="例如：周六上午滨江羽毛球双打局"
                    />
                  </label>
                  <label class="field">
                    <span>一句话亮点 *</span>
                    <input
                      v-model="form.summary"
                      type="text"
                      maxlength="300"
                      required
                      :disabled="isCancelled"
                      placeholder="简要说明活动亮点与适合人群，将展示在卡片与详情顶部"
                    />
                  </label>
                </div>
              </section>

              <section class="builder-card">
                <h2>分类与举办场馆</h2>
                <div class="field-row">
                  <label class="field">
                    <span>活动分类 *</span>
                    <select v-model.number="form.categoryId" required :disabled="isCancelled">
                      <option v-for="cat in categories" :key="cat.id" :value="cat.id">{{ cat.name }}</option>
                    </select>
                  </label>
                  <label class="field">
                    <span>举办场馆 *</span>
                    <select v-model.number="form.venueId" required :disabled="isCancelled">
                      <option v-for="v in venues" :key="v.id" :value="v.id">
                        {{ v.city }} · {{ v.name }}
                      </option>
                    </select>
                  </label>
                </div>
                <label v-if="activity?.status === 'PUBLISHED'" class="field field--spaced">
                  <span>变更原因（更换已发布活动的场馆时必填）</span>
                  <input
                    v-model="form.reason"
                    type="text"
                    maxlength="200"
                    placeholder="例如：原场馆临时维护，调整至邻近场地"
                  />
                </label>
              </section>

              <section class="builder-card">
                <h2>活动详细介绍</h2>
                <label class="field">
                  <span>详细流程、装备建议与注意事项 *</span>
                  <textarea
                    v-model="form.description"
                    rows="6"
                    required
                    :disabled="isCancelled"
                    placeholder="写清集合方式、活动安排、适合水平以及现场提供哪些物资。"
                  />
                </label>
              </section>
            </form>

            <StudioSessionsStep
              v-else-if="activeStep === 'sessions' && activity"
              :activity-id="activity.id"
              :activity-status="activity.status"
              :sessions="sessions"
              :loading="sessionsLoading"
              @refresh="loadSessions"
            />

            <section v-else-if="activeStep === 'publish' && activity" class="builder-card publish-card">
              <h2>确认并发布活动</h2>
              <p class="publish-card__sub">发布后活动将立刻出现在首页与同城发现页，用户可以按场次在线预约。</p>

              <div class="publish-preview">
                <div class="publish-preview__img">
                  <ActivityCover
                    :cover-url="form.coverUrl.trim() || null"
                    :category-name="selectedCategoryName"
                    :title="form.title"
                  />
                </div>
                <div class="publish-preview__body">
                  <span class="badge badge--neutral">{{ selectedCategoryName }}</span>
                  <h3>{{ form.title }}</h3>
                  <p>{{ form.summary }}</p>
                  <p class="publish-preview__venue">
                    <IconGlyph name="pin" :size="15" />
                    <span>{{ selectedVenue ? `${selectedVenue.city} ${selectedVenue.district} · ${selectedVenue.name}` : '已选场馆' }}</span>
                  </p>
                </div>
              </div>

              <ul class="checklist">
                <li class="checklist__item checklist__item--ok">
                  <IconGlyph name="check" :size="16" />
                  <span>活动标题、简介、分类与场馆信息已完善</span>
                </li>
                <li
                  class="checklist__item"
                  :class="scheduledSessionCount > 0 ? 'checklist__item--ok' : 'checklist__item--warn'"
                >
                  <IconGlyph :name="scheduledSessionCount > 0 ? 'check' : 'alert'" :size="16" />
                  <span>
                    {{ scheduledSessionCount > 0
                      ? `已配置 ${scheduledSessionCount} 个开放预约场次`
                      : '尚未添加开放场次，请先返回第二步添加场次后再发布' }}
                  </span>
                  <button
                    v-if="scheduledSessionCount === 0"
                    class="btn btn--secondary btn--sm"
                    type="button"
                    @click="activeStep = 'sessions'"
                  >
                    去添加场次
                  </button>
                </li>
              </ul>

              <div class="publish-actions">
                <template v-if="activity.status === 'DRAFT'">
                  <button
                    class="btn btn--primary btn--pill"
                    type="button"
                    :disabled="publishing"
                    @click="handlePublish"
                  >
                    <IconGlyph name="send" :size="16" />
                    <span>{{ publishing ? '正在发布…' : '立即发布活动' }}</span>
                  </button>
                </template>
                <template v-else-if="activity.status === 'PUBLISHED'">
                  <RouterLink class="btn btn--primary btn--pill" :to="`/activities/${activity.id}`">
                    <IconGlyph name="eye" :size="16" />
                    <span>查看前台页面</span>
                  </RouterLink>
                  <button
                    class="btn btn--secondary btn--pill danger-outline"
                    type="button"
                    :disabled="cancelling"
                    @click="showCancelDialog = true"
                  >
                    取消该活动
                  </button>
                </template>
                <p v-else class="publish-cancelled">该活动已取消，无法重新发布。</p>
              </div>
            </section>
          </template>
        </div>

        <footer v-if="!loadingPage && !loadError" class="editor-footer">
          <span class="editor-footer__status">
            {{ activity ? `当前状态：${activityStatusLabel(activity.status)}` : '第一步：完善活动页面信息' }}
          </span>
          <div class="editor-footer__actions">
            <template v-if="activeStep === 'details' && !isCancelled">
              <button
                v-if="activity"
                class="btn btn--secondary"
                type="button"
                :disabled="saving"
                @click="saveDetails(false)"
              >
                仅保存修改
              </button>
              <button
                class="btn btn--primary"
                type="submit"
                form="studio-details-form"
                :disabled="saving"
              >
                {{ saving ? '保存中…' : activity ? '保存并前往场次排期' : '保存草稿并添加场次' }}
              </button>
            </template>
            <template v-else-if="activeStep === 'sessions'">
              <button class="btn btn--secondary" type="button" @click="activeStep = 'details'">上一步</button>
              <button class="btn btn--primary" type="button" @click="activeStep = 'publish'">下一步：确认发布</button>
            </template>
            <template v-else-if="activeStep === 'publish'">
              <button class="btn btn--secondary" type="button" @click="activeStep = 'sessions'">返回场次排期</button>
              <button
                v-if="activity?.status === 'DRAFT'"
                class="btn btn--primary"
                type="button"
                :disabled="publishing"
                @click="handlePublish"
              >
                {{ publishing ? '发布中…' : '立即发布活动' }}
              </button>
            </template>
          </div>
        </footer>
      </div>
    </div>

    <ConfirmDialog
      v-if="showCancelDialog && activity"
      title="取消已发布活动？"
      :message="`取消「${activity.title}」后，前台将不再展示该活动，已有预约也会同步取消。`"
      confirm-label="确认取消活动"
      :busy="cancelling"
      @dismiss="showCancelDialog = false"
      @confirm="handleCancelActivity"
    />
  </StudioLayout>
</template>


<style scoped>
.editor-shell {
  display: grid;
  grid-template-columns: 290px minmax(0, 1fr);
  min-height: calc(100vh - var(--shell-header-height));
}

.editor-sidebar {
  position: sticky;
  top: var(--shell-header-height);
  height: calc(100vh - var(--shell-header-height));
  overflow-y: auto;
  padding: 1.5rem 1.25rem;
  background: #ffffff;
  border-right: 1px solid var(--color-border-subtle);
}

.back-link {
  display: inline-flex;
  align-items: center;
  gap: 0.25rem;
  color: var(--color-link);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-decoration: none;
  margin-bottom: 1.25rem;
}

.back-link:hover {
  text-decoration: underline;
}

.draft-card {
  padding: 1rem 1.05rem;
  border-radius: 14px;
  border: 1px solid var(--color-border-subtle);
  background: #faf9fc;
  margin-bottom: 1.35rem;
}

.draft-card__title {
  margin: 0.55rem 0 0.35rem;
  color: var(--color-ink-900);
  font-size: var(--text-md);
  font-weight: var(--weight-bold);
  line-height: 1.35;
  overflow-wrap: anywhere;
}

.draft-card__meta,
.draft-card__time {
  display: flex;
  align-items: center;
  gap: 0.3rem;
  margin: 0.25rem 0 0;
  color: var(--color-ink-500);
  font-size: 0.8rem;
}

.draft-card__preview {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  margin-top: 0.75rem;
  color: var(--color-link);
  font-size: 0.82rem;
  font-weight: var(--weight-semibold);
  text-decoration: none;
}

.draft-card__preview:hover {
  text-decoration: underline;
}

.step-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: 0.55rem;
}

.step-btn {
  display: flex;
  align-items: flex-start;
  gap: 0.75rem;
  width: 100%;
  padding: 0.75rem 0.8rem;
  border-radius: 12px;
  border: 1px solid transparent;
  background: transparent;
  text-align: left;
  cursor: pointer;
  transition: background-color 140ms ease, border-color 140ms ease;
}

.step-btn:hover:not(:disabled) {
  background: var(--color-surface-subtle);
}

.step-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.step-btn--active {
  background: #f1f4ff;
  border-color: #c8d3ff;
}

.step-btn__badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  border: 1.5px solid var(--color-border-strong);
  background: #ffffff;
  color: var(--color-ink-700);
  font-size: 0.78rem;
  font-weight: var(--weight-bold);
  flex-shrink: 0;
}

.step-btn--active .step-btn__badge {
  border-color: var(--color-link);
  background: var(--color-link);
  color: #ffffff;
}

.step-btn--done:not(.step-btn--active) .step-btn__badge {
  border-color: #15803d;
  background: #ecfdf3;
  color: #15803d;
}

.step-btn__text {
  display: flex;
  flex-direction: column;
  gap: 0.15rem;
}

.step-btn__text strong {
  color: var(--color-ink-900);
  font-size: var(--text-sm);
}

.step-btn__text small {
  color: var(--color-ink-500);
  font-size: 0.76rem;
}

.editor-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.editor-content {
  flex: 1;
  width: 100%;
  max-width: 52rem;
  margin-inline: auto;
  padding: clamp(1.5rem, 3vw, 2.25rem) clamp(1rem, 2.5vw, 2rem) 2.5rem;
}

.editor-notice {
  margin-bottom: var(--space-5);
}

.builder-stack {
  display: grid;
  gap: 1.25rem;
}

.editor-skel {
  height: 12rem;
  border-radius: 16px;
}

.builder-card {
  padding: clamp(1.25rem, 2.5vw, 1.75rem);
  border-radius: 16px;
  border: 1px solid var(--color-border-subtle);
  background: #ffffff;
  box-shadow: 0 2px 8px rgba(30, 10, 60, 0.03);
}

.builder-card h2 {
  margin: 0 0 1rem;
  color: var(--color-ink-900);
  font-size: var(--text-lg);
  font-weight: var(--weight-heavy);
}

.builder-card__top {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 0.5rem;
  margin-bottom: 0.9rem;
}

.builder-card__top h2 {
  margin: 0;
}

.builder-card__hint {
  color: var(--color-ink-500);
  font-size: 0.8rem;
}

.cover-preview {
  max-width: 440px;
  border-radius: 12px;
  overflow: hidden;
  margin-bottom: 1rem;
  border: 1px solid var(--color-border-subtle);
}

.field-stack {
  display: grid;
  gap: 1rem;
}

.field-row {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 1rem;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 0.4rem;
}

.field--spaced {
  margin-top: 1rem;
}

.field span {
  color: var(--color-ink-700);
  font-size: 0.84rem;
  font-weight: var(--weight-semibold);
}

.field input,
.field select,
.field textarea {
  width: 100%;
  padding: 0.6rem 0.8rem;
  border-radius: 10px;
  border: 1px solid var(--color-border-default);
  background: #ffffff;
  color: var(--color-ink-900);
  font: inherit;
  font-size: var(--text-sm);
}

.field textarea {
  resize: vertical;
  line-height: 1.6;
}

.publish-card__sub {
  margin: -0.5rem 0 1.25rem;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

.publish-preview {
  display: grid;
  grid-template-columns: 220px minmax(0, 1fr);
  gap: 1.25rem;
  padding: 1rem;
  border-radius: 14px;
  border: 1px solid var(--color-border-subtle);
  background: #faf9fc;
  margin-bottom: 1.25rem;
}

.publish-preview__img {
  border-radius: 10px;
  overflow: hidden;
}

.publish-preview__body h3 {
  margin: 0.45rem 0 0.3rem;
  font-size: var(--text-md);
  color: var(--color-ink-900);
}

.publish-preview__body p {
  margin: 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  line-height: 1.5;
}

.publish-preview__venue {
  display: inline-flex;
  align-items: center;
  gap: 0.3rem;
  margin-top: 0.5rem !important;
  color: var(--color-ink-700) !important;
  font-weight: var(--weight-semibold);
}

.checklist {
  list-style: none;
  margin: 0 0 1.4rem;
  padding: 0;
  display: grid;
  gap: 0.65rem;
}

.checklist__item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.55rem;
  padding: 0.7rem 0.9rem;
  border-radius: 10px;
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
}

.checklist__item--ok {
  background: #ecfdf3;
  color: #166534;
}

.checklist__item--warn {
  background: #fff7ed;
  color: #9a3412;
}

.publish-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.85rem;
}

.danger-outline {
  color: var(--color-danger-text, #b42318);
  border-color: #f4c7c3;
}

.publish-cancelled {
  margin: 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

.editor-footer {
  position: sticky;
  bottom: 0;
  z-index: 10;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
  padding: 0.9rem clamp(1rem, 2.5vw, 2rem);
  background: rgba(255, 255, 255, 0.96);
  backdrop-filter: blur(8px);
  border-top: 1px solid var(--color-border-subtle);
}

.editor-footer__status {
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
}

.editor-footer__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.65rem;
}

.btn--sm {
  min-height: 34px;
  padding: 0 0.75rem;
  font-size: 0.8rem;
}

@media (max-width: 960px) {
  .editor-shell {
    grid-template-columns: 1fr;
  }

  .editor-sidebar {
    position: static;
    height: auto;
    border-right: 0;
    border-bottom: 1px solid var(--color-border-subtle);
  }

  .step-list {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 680px) {
  .step-list,
  .field-row,
  .publish-preview {
    grid-template-columns: 1fr;
  }

  .editor-footer {
    flex-direction: column;
    align-items: stretch;
  }

  .editor-footer__actions {
    justify-content: flex-end;
  }
}
</style>
