<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import {
  createAdminCategory,
  disableAdminCategory,
  listAdminCategories,
  updateAdminCategory,
  type AdminCategoryResponse,
  type ResourceStatus,
} from '../api/adminOps'
import { errorMessage } from '../api/client'
import AdminLayout from '../components/AdminLayout.vue'
import ConfirmDialog from '../components/ConfirmDialog.vue'
import IconGlyph from '../components/IconGlyph.vue'
import PaginationBar from '../components/PaginationBar.vue'
import { useAuth } from '../stores/auth'

const auth = useAuth()
const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')

const keywordInput = ref('')
const keyword = ref('')
const statusFilter = ref<'' | ResourceStatus>('')
const reload = ref(0)

const categories = ref<AdminCategoryResponse[]>([])
const pageNum = ref(1)
const pageSize = 15
const totalPages = computed(() => Math.max(1, Math.ceil(categories.value.length / pageSize)))
const pagedCategories = computed(() => {
  const start = (pageNum.value - 1) * pageSize
  return categories.value.slice(start, start + pageSize)
})
const loading = ref(false)
const loadError = ref('')
const feedback = ref<{ tone: 'success' | 'danger'; text: string } | null>(null)
const pendingDisable = ref<AdminCategoryResponse | null>(null)
const busy = ref(false)

const modalOpen = ref(false)
const editingId = ref<number | null>(null)
const formError = ref('')
const form = reactive({
  name: '',
  sortOrder: 10,
  iconUrl: '',
})

watch([isAdmin, keyword, statusFilter, reload], async ([admin, kw, st], _prev, onCleanup) => {
  if (!admin) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true
  loadError.value = ''
  try {
    categories.value = await listAdminCategories(
      { keyword: kw || undefined, status: st || undefined },
      controller.signal,
    )
    if (pageNum.value > Math.max(1, Math.ceil(categories.value.length / pageSize))) {
      pageNum.value = 1
    }
  } catch (err) {
    if (!controller.signal.aborted) {
      loadError.value = errorMessage(err, '暂时无法加载分类列表，请重试。')
    }
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })

function applySearch() {
  keyword.value = keywordInput.value.trim()
  pageNum.value = 1
}

function openCreate() {
  editingId.value = null
  form.name = ''
  form.sortOrder = 10
  form.iconUrl = ''
  formError.value = ''
  modalOpen.value = true
}

function openEdit(item: AdminCategoryResponse) {
  editingId.value = item.id
  form.name = item.name
  form.sortOrder = item.sortOrder
  form.iconUrl = item.iconUrl ?? ''
  formError.value = ''
  modalOpen.value = true
}

async function submitForm() {
  if (busy.value) return
  formError.value = ''
  const name = form.name.trim()
  const sortOrder = Number(form.sortOrder)
  if (!name) {
    formError.value = '请输入分类名称。'
    return
  }
  if (!Number.isInteger(sortOrder) || sortOrder < 0) {
    formError.value = '展示顺序必须为大于或等于 0 的整数。'
    return
  }
  const payload = {
    name,
    sortOrder,
    iconUrl: form.iconUrl.trim() || null,
  }
  busy.value = true
  feedback.value = null
  try {
    if (editingId.value === null) {
      await createAdminCategory(payload)
      feedback.value = { tone: 'success', text: `已新建分类「${name}」。` }
    } else {
      await updateAdminCategory(editingId.value, payload)
      feedback.value = { tone: 'success', text: `已更新分类「${name}」。` }
    }
    modalOpen.value = false
    reload.value += 1
  } catch (err) {
    formError.value = errorMessage(err, '保存分类失败，请检查输入后重试。')
  } finally {
    busy.value = false
  }
}

async function confirmDisable() {
  const target = pendingDisable.value
  if (!target || busy.value) return
  busy.value = true
  feedback.value = null
  try {
    await disableAdminCategory(target.id)
    feedback.value = { tone: 'success', text: `已停用分类「${target.name}」。` }
    pendingDisable.value = null
    reload.value += 1
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '停用分类失败，请重试。') }
    pendingDisable.value = null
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
          <h1>分类管理</h1>
          <p class="admin-head__sub">管理本地活动的公开分类和展示顺序，数值越小排序越靠前。</p>
        </div>
        <div class="admin-head__actions">
          <button type="button" class="btn btn--primary btn--pill" @click="openCreate">
            <IconGlyph name="plus" :size="16" />
            <span>新建分类</span>
          </button>
        </div>
      </header>

      <div v-if="feedback" class="admin-alert" :class="`admin-alert--${feedback.tone}`" role="status">
        <span>{{ feedback.text }}</span>
        <button type="button" class="btn btn--ghost btn--sm" @click="feedback = null">关闭</button>
      </div>

      <section class="admin-panel">
        <form class="admin-toolbar" @submit.prevent="applySearch">
          <div class="admin-search">
            <IconGlyph name="search" :size="16" />
            <input v-model="keywordInput" type="search" placeholder="搜索分类名称" aria-label="搜索分类名称" />
          </div>
          <select v-model="statusFilter" class="admin-select" aria-label="按状态筛选" @change="pageNum = 1">
            <option value="">全部状态</option>
            <option value="ENABLED">启用中</option>
            <option value="DISABLED">已停用</option>
          </select>
          <button type="submit" class="btn btn--secondary btn--sm">查询</button>
        </form>

        <div v-if="loadError" class="admin-alert admin-alert--danger" role="alert">
          <span>{{ loadError }}</span>
          <button type="button" class="btn btn--secondary btn--sm" @click="reload += 1">重试</button>
        </div>

        <div v-else-if="loading && !categories.length" class="admin-empty">正在加载分类列表…</div>

        <div v-else-if="!categories.length" class="admin-empty">暂无符合条件的活动分类。</div>

        <template v-else>
          <div class="admin-table-wrap">
            <table class="admin-table">
              <thead>
                <tr>
                  <th>ID</th>
                  <th>分类名称</th>
                  <th>展示顺序</th>
                  <th>图标链接</th>
                  <th>状态</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="item in pagedCategories" :key="item.id">
                  <td><span class="admin-id-pill">#{{ item.id }}</span></td>
                  <td><strong>{{ item.name }}</strong></td>
                  <td class="admin-num">{{ item.sortOrder }}</td>
                  <td>
                    <span v-if="item.iconUrl" class="admin-mono">{{ item.iconUrl }}</span>
                    <span v-else class="admin-muted">默认内置图标</span>
                  </td>
                  <td>
                    <span class="badge" :class="item.status === 'ENABLED' ? 'badge--success' : 'badge--neutral'">
                      {{ item.status === 'ENABLED' ? '启用中' : '已停用' }}
                    </span>
                  </td>
                  <td>
                    <div class="admin-actions">
                      <button type="button" class="btn btn--secondary btn--sm" @click="openEdit(item)">编辑</button>
                      <button
                        v-if="item.status === 'ENABLED'"
                        type="button"
                        class="btn btn--ghost btn--sm"
                        @click="pendingDisable = item"
                      >
                        停用
                      </button>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <PaginationBar
            v-if="totalPages > 1"
            :page="pageNum"
            :total-pages="totalPages"
            @change="pageNum = $event"
          />
        </template>
      </section>
    </div>

    <div v-if="modalOpen" class="admin-modal-backdrop" role="dialog" aria-modal="true" :aria-label="editingId === null ? '新建分类' : '编辑分类'">
      <div class="admin-modal">
        <div class="admin-modal__head">
          <h2>{{ editingId === null ? '新建分类' : `编辑分类 #${editingId}` }}</h2>
          <button type="button" class="btn btn--ghost btn--sm" @click="modalOpen = false">
            <IconGlyph name="close" :size="16" />
          </button>
        </div>
        <form class="admin-form" @submit.prevent="submitForm">
          <div v-if="formError" class="admin-alert admin-alert--danger" role="alert">{{ formError }}</div>
          <div class="admin-form__row">
            <div class="admin-field">
              <label for="cat-name">分类名称 *</label>
              <input id="cat-name" v-model="form.name" maxlength="50" required />
            </div>
            <div class="admin-field">
              <label for="cat-sort">展示顺序 *</label>
              <input id="cat-sort" v-model.number="form.sortOrder" type="number" min="0" step="1" required />
            </div>
          </div>
          <div class="admin-field">
            <label for="cat-icon">图标 URL（可选）</label>
            <input id="cat-icon" v-model="form.iconUrl" maxlength="500" placeholder="留空使用内置图标" />
          </div>
          <div class="admin-modal__foot">
            <button type="button" class="btn btn--secondary" @click="modalOpen = false">取消</button>
            <button type="submit" class="btn btn--primary" :disabled="busy">
              {{ busy ? '保存中…' : '保存分类' }}
            </button>
          </div>
        </form>
      </div>
    </div>

    <ConfirmDialog
      v-if="pendingDisable"
      title="确认停用该分类？"
      :message="`停用「${pendingDisable.name}」后，前台筛选与新建活动将不再显示该分类。`"
      confirm-label="确认停用"
      :busy="busy"
      @dismiss="pendingDisable = null"
      @confirm="confirmDisable"
    />
  </AdminLayout>
</template>
