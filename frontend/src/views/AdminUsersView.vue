<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  listAdminUsers,
  updateAdminUserRole,
  type AdminUserListItemResponse,
} from '../api/adminOps'
import { errorMessage } from '../api/client'
import AdminLayout from '../components/AdminLayout.vue'
import ConfirmDialog from '../components/ConfirmDialog.vue'
import IconGlyph from '../components/IconGlyph.vue'
import PaginationBar from '../components/PaginationBar.vue'
import { useAuth } from '../stores/auth'
import type { PageResponse, SystemRole } from '../types/api'
import { formatDateTime } from '../utils/format'

const auth = useAuth()
const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')
const currentUserId = computed(() => auth.user?.id ?? null)

const keywordInput = ref('')
const keyword = ref('')
const roleFilter = ref<'' | SystemRole>('')
const pageNum = ref(1)
const reload = ref(0)

const pageData = ref<PageResponse<AdminUserListItemResponse> | null>(null)
const loading = ref(false)
const loadError = ref('')
const feedback = ref<{ tone: 'success' | 'danger'; text: string } | null>(null)
const pendingChange = ref<{ user: AdminUserListItemResponse; targetRole: 'USER' | 'ORGANIZER' } | null>(null)
const busy = ref(false)

watch([isAdmin, keyword, roleFilter, pageNum, reload], async ([admin, kw, role, page], _prev, onCleanup) => {
  if (!admin) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true
  loadError.value = ''
  try {
    pageData.value = await listAdminUsers(
      { keyword: kw || undefined, role: role || undefined, pageNum: page, pageSize: 15 },
      controller.signal,
    )
  } catch (err) {
    if (!controller.signal.aborted) {
      loadError.value = errorMessage(err, '暂时无法加载账号列表，请重试。')
    }
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })

function applySearch() {
  keyword.value = keywordInput.value.trim()
  pageNum.value = 1
}

function changeRoleFilter(event: Event) {
  roleFilter.value = (event.target as HTMLSelectElement).value as '' | SystemRole
  pageNum.value = 1
}

function roleLabel(role: SystemRole) {
  if (role === 'ADMIN') return '平台管理员'
  if (role === 'ORGANIZER') return '活动主办方'
  return '普通用户'
}

function roleTone(role: SystemRole) {
  if (role === 'ADMIN') return 'badge--hot'
  if (role === 'ORGANIZER') return 'badge--info'
  return 'badge--neutral'
}

async function confirmRoleChange() {
  const target = pendingChange.value
  if (!target || busy.value) return
  busy.value = true
  feedback.value = null
  try {
    const updated = await updateAdminUserRole(target.user.id, target.targetRole)
    feedback.value = {
      tone: 'success',
      text: `已将「${updated.displayName}」调整为${roleLabel(updated.systemRole)}，其旧登录令牌已自动失效。`,
    }
    pendingChange.value = null
    reload.value += 1
  } catch (err) {
    feedback.value = { tone: 'danger', text: errorMessage(err, '调整账号角色失败，请重试。') }
    pendingChange.value = null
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
          <h1>账号与角色管理</h1>
          <p class="admin-head__sub">
            快速检索平台用户，在「普通用户」与「活动主办方」之间切换权限。角色变更后会即时递增账号版本并使旧令牌失效。
          </p>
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
            <input v-model="keywordInput" type="search" placeholder="搜索昵称或邮箱" aria-label="搜索账号" />
          </div>
          <select :value="roleFilter" class="admin-select" aria-label="按角色筛选" @change="changeRoleFilter">
            <option value="">全部角色</option>
            <option value="USER">普通用户</option>
            <option value="ORGANIZER">活动主办方</option>
            <option value="ADMIN">平台管理员</option>
          </select>
          <button type="submit" class="btn btn--secondary btn--sm">查询</button>
        </form>

        <div v-if="loadError" class="admin-alert admin-alert--danger" role="alert">
          <span>{{ loadError }}</span>
          <button type="button" class="btn btn--secondary btn--sm" @click="reload += 1">重试</button>
        </div>

        <div v-else-if="loading && !pageData" class="admin-empty">正在加载账号列表…</div>

        <div v-else-if="!pageData?.records.length" class="admin-empty">未找到符合条件的平台账号。</div>

        <template v-else>
          <div class="admin-table-wrap">
            <table class="admin-table">
              <thead>
                <tr>
                  <th>ID</th>
                  <th>昵称</th>
                  <th>邮箱</th>
                  <th>系统角色</th>
                  <th>状态</th>
                  <th>注册时间</th>
                  <th>角色操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="user in pageData.records" :key="user.id">
                  <td><span class="admin-id-pill">#{{ user.id }}</span></td>
                  <td>
                    <strong>{{ user.displayName }}</strong>
                    <span v-if="user.id === currentUserId" class="badge badge--neutral" style="margin-left: 0.4rem">我</span>
                  </td>
                  <td class="admin-mono">{{ user.email }}</td>
                  <td>
                    <span class="badge" :class="roleTone(user.systemRole)">{{ roleLabel(user.systemRole) }}</span>
                  </td>
                  <td>
                    <span class="badge" :class="user.status === 'ENABLED' ? 'badge--success' : 'badge--neutral'">
                      {{ user.status === 'ENABLED' ? '正常' : '已禁用' }}
                    </span>
                  </td>
                  <td class="admin-num">{{ formatDateTime(user.createdAt) }}</td>
                  <td>
                    <span v-if="user.id === currentUserId" class="admin-muted">当前登录账号</span>
                    <span v-else-if="user.systemRole === 'ADMIN'" class="admin-muted">系统管理员（受保护）</span>
                    <button
                      v-else-if="user.systemRole === 'USER'"
                      type="button"
                      class="btn btn--secondary btn--sm"
                      @click="pendingChange = { user, targetRole: 'ORGANIZER' }"
                    >
                      设为主办方
                    </button>
                    <button
                      v-else
                      type="button"
                      class="btn btn--ghost btn--sm"
                      @click="pendingChange = { user, targetRole: 'USER' }"
                    >
                      回收主办方权限
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <PaginationBar
            v-if="pageData.totalPages > 1"
            :page="pageData.pageNum"
            :total-pages="pageData.totalPages"
            @change="pageNum = $event"
          />
        </template>
      </section>
    </div>

    <ConfirmDialog
      v-if="pendingChange"
      :title="pendingChange.targetRole === 'ORGANIZER' ? '确认设为主办方？' : '确认回收主办方权限？'"
      :message="
        pendingChange.targetRole === 'ORGANIZER'
          ? `将「${pendingChange.user.displayName}」设为主办方后，该账号可进入活动创作台创建并管理自己发起的活动与场次。`
          : `将「${pendingChange.user.displayName}」降级为普通用户后，该账号将无法继续访问创作台，旧登录令牌会立即失效。`
      "
      :confirm-label="pendingChange.targetRole === 'ORGANIZER' ? '确认设为主办方' : '确认回收'"
      :busy="busy"
      @dismiss="pendingChange = null"
      @confirm="confirmRoleChange"
    />
  </AdminLayout>
</template>
