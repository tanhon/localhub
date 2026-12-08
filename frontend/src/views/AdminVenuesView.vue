<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import {
  createAdminVenue,
  disableAdminVenue,
  listAdminVenues,
  updateAdminVenue,
  type AdminVenueResponse,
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
const cityInput = ref('')
const city = ref('')
const statusFilter = ref<'' | ResourceStatus>('')
const reload = ref(0)

const venues = ref<AdminVenueResponse[]>([])
const pageNum = ref(1)
const pageSize = 15
const totalPages = computed(() => Math.max(1, Math.ceil(venues.value.length / pageSize)))
const pagedVenues = computed(() => {
  const start = (pageNum.value - 1) * pageSize
  return venues.value.slice(start, start + pageSize)
})
const loading = ref(false)
const loadError = ref('')
const feedback = ref<{ tone: 'success' | 'danger'; text: string } | null>(null)
const pendingDisable = ref<AdminVenueResponse | null>(null)
const busy = ref(false)

const modalOpen = ref(false)
const editingId = ref<number | null>(null)
const formError = ref('')
const form = reactive({
  name: '',
  city: '',
  district: '',
  address: '',
  contactPhone: '',
  description: '',
})

watch([isAdmin, keyword, city, statusFilter, reload], async ([admin, kw, c, st], _prev, onCleanup) => {
  if (!admin) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true
  loadError.value = ''
  try {
    venues.value = await listAdminVenues(
      { keyword: kw || undefined, city: c || undefined, status: st || undefined },
      controller.signal,
    )
    if (pageNum.value > Math.max(1, Math.ceil(venues.value.length / pageSize))) {
      pageNum.value = 1
    }
  } catch (err) {
    if (!controller.signal.aborted) {
      loadError.value = errorMessage(err, '暂时无法加载场馆列表，请重试。')
    }
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })

function applySearch() {
  keyword.value = keywordInput.value.trim()
  city.value = cityInput.value.trim()
  pageNum.value = 1
}

function openCreate() {
  editingId.value = null
  form.name = ''
  form.city = ''
  form.district = ''
  form.address = ''
  form.contactPhone = ''
  form.description = ''
  formError.value = ''
  modalOpen.value = true
}

function openEdit(item: AdminVenueResponse) {
  editingId.value = item.id
  form.name = item.name
  form.city = item.city
  form.district = item.district ?? ''
  form.address = item.address
  form.contactPhone = item.contactPhone ?? ''
  form.description = item.description ?? ''
  formError.value = ''
  modalOpen.value = true
}

async function submitForm() {
  if (busy.value) return
  formError.value = ''
  const payload = {
    name: form.name.trim(),
    city: form.city.trim(),
    district: form.district.trim() || null,
    address: form.address.trim(),
    contactPhone: form.contactPhone.trim(),
    description: form.description.trim() || null,
  }
  if (!payload.name || !payload.city || !payload.address || !payload.contactPhone) {
    formError.value = '请完整填写场馆名称、所在城市、详细地址与联系电话。'
    return
  }
  busy.value = true
  feedback.value = null
  try {
    if (editingId.value === null) {
      await createAdminVenue(payload)
      feedback.value = { tone: 'success', text: `已新建场馆「${payload.name}」。` }
    } else {
      await updateAdminVenue(editingId.value, payload)
      feedback.value = { tone: 'success', text: `已更新场馆「${payload.name}」。` }
    }
    modalOpen.value = false
    reload.value += 1
  } catch (err) {
    formError.value = errorMessage(err, '保存场馆信息失败，请检查输入后重试。')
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
    await disableAdminVenue(target.id)
    feedback.value = { tone: 'success', text: `已停用场馆「${target.name}」。` }
    pendingDisable.value = null
    reload.value += 1
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '停用场馆失败，请重试。') }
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
          <h1>场馆管理</h1>
          <p class="admin-head__sub">维护平台合作场馆资料，停用后将不再作为新活动可选场地。</p>
        </div>
        <div class="admin-head__actions">
          <button type="button" class="btn btn--primary btn--pill" @click="openCreate">
            <IconGlyph name="plus" :size="16" />
            <span>新建场馆</span>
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
            <input v-model="keywordInput" type="search" placeholder="搜索场馆名或地址" aria-label="搜索场馆" />
          </div>
          <input
            v-model="cityInput"
            type="search"
            class="admin-input admin-input--compact"
            placeholder="城市"
            aria-label="按城市筛选"
          />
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

        <div v-else-if="loading && !venues.length" class="admin-empty">正在加载场馆列表…</div>

        <div v-else-if="!venues.length" class="admin-empty">暂无符合条件的场馆记录。</div>

        <template v-else>
          <div class="admin-table-wrap">
            <table class="admin-table">
              <thead>
                <tr>
                  <th>ID</th>
                  <th>场馆名称</th>
                  <th>城市 / 区域</th>
                  <th>详细地址</th>
                  <th>联系电话</th>
                  <th>状态</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="venue in pagedVenues" :key="venue.id">
                  <td><span class="admin-id-pill">#{{ venue.id }}</span></td>
                  <td><strong>{{ venue.name }}</strong></td>
                  <td>{{ venue.city }}{{ venue.district ? ` · ${venue.district}` : '' }}</td>
                  <td>{{ venue.address }}</td>
                  <td>
                    <span v-if="venue.contactPhone" class="admin-mono">{{ venue.contactPhone }}</span>
                    <span v-else class="admin-muted">—</span>
                  </td>
                  <td>
                    <span class="badge" :class="venue.status === 'ENABLED' ? 'badge--success' : 'badge--neutral'">
                      {{ venue.status === 'ENABLED' ? '启用中' : '已停用' }}
                    </span>
                  </td>
                  <td>
                    <div class="admin-actions">
                      <button type="button" class="btn btn--secondary btn--sm" @click="openEdit(venue)">编辑</button>
                      <button
                        v-if="venue.status === 'ENABLED'"
                        type="button"
                        class="btn btn--ghost btn--sm"
                        @click="pendingDisable = venue"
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

    <div v-if="modalOpen" class="admin-modal-backdrop" role="dialog" aria-modal="true" :aria-label="editingId === null ? '新建场馆' : '编辑场馆'">
      <div class="admin-modal">
        <div class="admin-modal__head">
          <h2>{{ editingId === null ? '新建场馆' : `编辑场馆 #${editingId}` }}</h2>
          <button type="button" class="btn btn--ghost btn--sm" @click="modalOpen = false">
            <IconGlyph name="close" :size="16" />
          </button>
        </div>
        <form class="admin-form" @submit.prevent="submitForm">
          <div v-if="formError" class="admin-alert admin-alert--danger" role="alert">{{ formError }}</div>
          <div class="admin-field">
            <label for="venue-name">场馆名称 *</label>
            <input id="venue-name" v-model="form.name" maxlength="100" required />
          </div>
          <div class="admin-form__row">
            <div class="admin-field">
              <label for="venue-city">所在城市 *</label>
              <input id="venue-city" v-model="form.city" maxlength="50" placeholder="上海市" required />
            </div>
            <div class="admin-field">
              <label for="venue-district">所在区县</label>
              <input id="venue-district" v-model="form.district" maxlength="50" placeholder="徐汇区" />
            </div>
          </div>
          <div class="admin-field">
            <label for="venue-address">详细地址 *</label>
            <input id="venue-address" v-model="form.address" maxlength="255" required />
          </div>
          <div class="admin-field">
            <label for="venue-phone">联系电话 *</label>
            <input id="venue-phone" v-model="form.contactPhone" maxlength="30" required />
          </div>
          <div class="admin-field">
            <label for="venue-desc">场馆介绍</label>
            <textarea id="venue-desc" v-model="form.description" rows="3" maxlength="2000" />
          </div>
          <div class="admin-modal__foot">
            <button type="button" class="btn btn--secondary" @click="modalOpen = false">取消</button>
            <button type="submit" class="btn btn--primary" :disabled="busy">
              {{ busy ? '保存中…' : '保存场馆' }}
            </button>
          </div>
        </form>
      </div>
    </div>

    <ConfirmDialog
      v-if="pendingDisable"
      title="确认停用该场馆？"
      :message="`停用「${pendingDisable.name}」后，主办方将无法再选择该场馆创建或发布新活动。`"
      confirm-label="确认停用"
      :busy="busy"
      @dismiss="pendingDisable = null"
      @confirm="confirmDisable"
    />
  </AdminLayout>
</template>
