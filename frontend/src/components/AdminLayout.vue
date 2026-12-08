<script setup lang="ts">
import { computed, ref } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { useAuth } from '../stores/auth'
import IconGlyph, { type IconName } from './IconGlyph.vue'
import '../styles/admin.css'

const auth = useAuth()
const route = useRoute()
const mobileMenuOpen = ref(false)

const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')

interface NavItem {
  to: string
  label: string
  icon: IconName
  exact?: boolean
}

const navGroups: { title: string; items: NavItem[] }[] = [
  {
    title: '平台概览',
    items: [{ to: '/admin', label: '运营概览', icon: 'grid', exact: true }],
  },
  {
    title: '基础资源',
    items: [
      { to: '/admin/venues', label: '场馆管理', icon: 'building' },
      { to: '/admin/categories', label: '分类管理', icon: 'tag' },
    ],
  },
  {
    title: '运维与可靠性',
    items: [
      { to: '/admin/hotspots', label: '热点运维', icon: 'flame' },
      { to: '/admin/reliability', label: '消息与死信', icon: 'activity' },
    ],
  },
  {
    title: '成员权限',
    items: [{ to: '/admin/users', label: '账号角色', icon: 'users' }],
  },
]

function isActive(item: NavItem) {
  if (item.exact) return route.path === item.to
  return route.path === item.to || route.path.startsWith(`${item.to}/`)
}
</script>

<template>
  <div class="admin-shell">
    <template v-if="isAdmin">
      <div class="admin-mobile-bar">
        <span class="admin-mobile-bar__title">
          <IconGlyph name="shield" :size="17" />
          <span>平台管理后台</span>
        </span>
        <button
          type="button"
          class="btn btn--secondary btn--sm"
          :aria-expanded="mobileMenuOpen"
          @click="mobileMenuOpen = !mobileMenuOpen"
        >
          <IconGlyph :name="mobileMenuOpen ? 'close' : 'menu'" :size="16" />
          <span>{{ mobileMenuOpen ? '收起菜单' : '管理菜单' }}</span>
        </button>
      </div>

      <aside class="admin-sidebar" :class="{ 'is-open': mobileMenuOpen }" aria-label="平台管理导航">
        <div class="admin-sidebar__head">
          <span class="admin-sidebar__badge">
            <IconGlyph name="shield" :size="16" />
          </span>
          <div>
            <p class="admin-sidebar__title">平台管理</p>
            <p class="admin-sidebar__sub">LocalHub Console</p>
          </div>
        </div>

        <nav class="admin-sidebar__nav">
          <div v-for="group in navGroups" :key="group.title" class="admin-nav-group">
            <p class="admin-nav-group__label">{{ group.title }}</p>
            <RouterLink
              v-for="item in group.items"
              :key="item.to"
              :to="item.to"
              class="admin-nav-item"
              :class="{ 'is-active': isActive(item) }"
              @click="mobileMenuOpen = false"
            >
              <IconGlyph :name="item.icon" :size="18" />
              <span>{{ item.label }}</span>
            </RouterLink>
          </div>
        </nav>

        <div class="admin-sidebar__foot">
          <RouterLink class="admin-nav-item" to="/studio" @click="mobileMenuOpen = false">
            <IconGlyph name="layers" :size="17" />
            <span>前往活动创作台</span>
          </RouterLink>
          <RouterLink class="admin-nav-item" to="/" @click="mobileMenuOpen = false">
            <IconGlyph name="home" :size="17" />
            <span>返回主站发现</span>
          </RouterLink>
        </div>
      </aside>
    </template>

    <div class="admin-canvas">
      <section v-if="!isAdmin" class="admin-gate" role="alert">
        <div class="admin-gate__card">
          <span class="admin-gate__icon" aria-hidden="true">
            <IconGlyph name="shield" :size="28" />
          </span>
          <h1>仅限系统管理员访问</h1>
          <p>
            平台管理后台用于维护场馆、分类、热点抢约通道、消息重试与账号角色，仅对平台管理员开放。
          </p>
          <div class="admin-gate__actions">
            <RouterLink
              v-if="auth.user?.systemRole === 'ORGANIZER'"
              class="btn btn--primary btn--pill"
              to="/studio"
            >
              前往活动创作台
            </RouterLink>
            <RouterLink class="btn btn--secondary btn--pill" to="/">返回首页</RouterLink>
          </div>
        </div>
      </section>

      <slot v-else />
    </div>
  </div>
</template>

<style scoped>
.admin-shell {
  display: flex;
  min-height: calc(100vh - var(--shell-header-height));
  background: #f8f7fa;
}

.admin-mobile-bar {
  display: none;
}

.admin-sidebar {
  position: sticky;
  top: var(--shell-header-height);
  height: calc(100vh - var(--shell-header-height));
  width: 228px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  background: #ffffff;
  border-right: 1px solid var(--color-border-subtle);
  padding: 1.1rem 0.75rem;
  overflow-y: auto;
}

.admin-sidebar__head {
  display: flex;
  align-items: center;
  gap: 0.65rem;
  padding: 0.25rem 0.55rem 0.9rem;
  border-bottom: 1px solid var(--color-border-subtle);
  margin-bottom: 0.85rem;
}

.admin-sidebar__badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  border-radius: 10px;
  background: #fff2ec;
  color: var(--color-brand-text);
  flex-shrink: 0;
}

.admin-sidebar__title {
  margin: 0;
  font-size: 0.92rem;
  font-weight: var(--weight-bold);
  color: var(--color-ink-900);
}

.admin-sidebar__sub {
  margin: 0.1rem 0 0;
  font-family: var(--font-brand);
  font-size: 0.72rem;
  color: var(--color-ink-500);
}

.admin-sidebar__nav {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 1rem;
}

.admin-nav-group__label {
  margin: 0 0 0.35rem;
  padding: 0 0.6rem;
  font-size: 0.7rem;
  font-weight: var(--weight-semibold);
  color: var(--color-ink-500);
  letter-spacing: 0.04em;
}

.admin-nav-item {
  display: flex;
  align-items: center;
  gap: 0.6rem;
  padding: 0.56rem 0.65rem;
  border-radius: 10px;
  color: var(--color-ink-700);
  font-size: 0.87rem;
  font-weight: var(--weight-medium);
  text-decoration: none;
  transition: background-color 140ms ease, color 140ms ease;
}

.admin-nav-item:hover {
  background: var(--color-surface-muted);
  color: var(--color-ink-900);
}

.admin-nav-item.is-active {
  background: #eff2ff;
  color: var(--color-link);
  font-weight: var(--weight-semibold);
}

.admin-sidebar__foot {
  margin-top: 1rem;
  padding-top: 0.8rem;
  border-top: 1px solid var(--color-border-subtle);
  display: grid;
  gap: 0.25rem;
}

.admin-canvas {
  flex: 1;
  min-width: 0;
}

.admin-gate {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 60vh;
  padding: var(--space-8) var(--space-4);
}

.admin-gate__card {
  max-width: 28rem;
  width: 100%;
  padding: var(--space-8);
  border-radius: var(--radius-card);
  border: 1px solid var(--color-border-subtle);
  background: #ffffff;
  box-shadow: var(--shadow-sm);
  text-align: center;
}

.admin-gate__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 56px;
  height: 56px;
  border-radius: 50%;
  background: #fff2ec;
  color: var(--color-brand-text);
  margin-bottom: var(--space-4);
}

.admin-gate__card h1 {
  margin: 0 0 var(--space-3);
  font-size: var(--text-xl);
  color: var(--color-ink-900);
}

.admin-gate__card p {
  margin: 0 0 var(--space-5);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  line-height: 1.65;
}

.admin-gate__actions {
  display: flex;
  justify-content: center;
  flex-wrap: wrap;
  gap: 0.75rem;
}

@media (max-width: 900px) {
  .admin-shell {
    flex-direction: column;
  }

  .admin-mobile-bar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 0.65rem 1rem;
    background: #ffffff;
    border-bottom: 1px solid var(--color-border-subtle);
  }

  .admin-mobile-bar__title {
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    font-size: 0.9rem;
    font-weight: var(--weight-bold);
    color: var(--color-ink-900);
  }

  .admin-sidebar {
    display: none;
    position: static;
    width: 100%;
    height: auto;
    border-right: 0;
    border-bottom: 1px solid var(--color-border-subtle);
  }

  .admin-sidebar.is-open {
    display: flex;
  }
}
</style>
