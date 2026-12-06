<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter, type LocationQueryRaw } from 'vue-router'
import { listVenues } from '../api/activities'
import { errorMessage } from '../api/client'
import { useAuth } from '../stores/auth'
import IconGlyph from './IconGlyph.vue'

const auth = useAuth()
const agentUrl = import.meta.env.VITE_AGENT_URL
const route = useRoute()
const router = useRouter()
const keyword = ref('')
const city = ref('')
const venueCities = ref<string[]>([])
const accountMenu = ref<HTMLDetailsElement>()
const logoutPending = ref(false)
const logoutError = ref('')

const cities = computed(() => {
  const values = new Set(venueCities.value)
  if (city.value) values.add(city.value)
  return [...values].sort((first, second) => first.localeCompare(second, 'zh-CN'))
})

watch(() => [route.path, route.query.keyword, route.query.city], () => {
  if (route.path !== '/') return
  keyword.value = typeof route.query.keyword === 'string' ? route.query.keyword : ''
  city.value = typeof route.query.city === 'string' ? route.query.city : ''
}, { immediate: true })

onMounted(async () => {
  try {
    const venues = await listVenues()
    venueCities.value = venues.map((venue) => venue.city).filter(Boolean)
  } catch {
    // Keyword search remains usable and discovery can retry loading venues.
  }
})

function search() {
  const query: LocationQueryRaw = route.path === '/' ? { ...route.query } : {}
  if (city.value !== query.city) delete query.district
  delete query.pageNum
  query.keyword = keyword.value.trim() || undefined
  query.city = city.value || undefined
  void router.push({ path: '/', query })
}

async function logout() {
  if (logoutPending.value) return
  logoutPending.value = true
  logoutError.value = ''
  try {
    await auth.logout()
  } catch (error) {
    logoutError.value = errorMessage(error, '退出登录未完成，请重试。')
  } finally {
    logoutPending.value = false
    if (accountMenu.value) accountMenu.value.open = false
  }
}

function skipToContent(event: MouseEvent) {
  const main = document.getElementById('main-content')
  if (!main) return
  event.preventDefault()
  main.focus({ preventScroll: true })
  main.scrollIntoView()
}
</script>

<template>
  <header class="app-header">
    <a class="lh-skip-link" href="#main-content" @click="skipToContent">跳至主内容</a>
    <div class="container header-inner">
      <RouterLink class="brand" to="/" aria-label="LocalHub 首页">
        <svg viewBox="0 0 32 32" width="32" height="32" aria-hidden="true">
          <path d="M16 2a11 11 0 0 0-11 11c0 8 11 17 11 17s11-9 11-17A11 11 0 0 0 16 2Z" fill="currentColor" />
          <path d="m10 14 6-6 6 6m-10-1.8v6.3h8v-6.3" fill="none" stroke="var(--color-ink-inverse)"
            stroke-width="2" stroke-linecap="round" stroke-linejoin="round" />
        </svg>
        <span>LocalHub</span>
      </RouterLink>

      <form class="header-search" role="search" aria-label="搜索活动" @submit.prevent="search">
        <div class="keyword-field">
          <label for="header-keyword">关键词</label>
          <input id="header-keyword" v-model="keyword" type="search" placeholder="搜索活动" maxlength="100" />
        </div>
        <div class="city-field">
          <label for="header-city">城市</label>
          <select id="header-city" v-model="city">
            <option value="">所有城市</option>
            <option v-for="name in cities" :key="name" :value="name">{{ name }}</option>
          </select>
        </div>
        <button class="btn btn--primary btn--icon search-submit" type="submit" aria-label="搜索活动">
          <IconGlyph name="search" />
        </button>
      </form>

      <nav class="header-nav" aria-label="主导航">
        <RouterLink class="nav-item" to="/" :class="{ 'nav-current': route.path === '/' }"
          :aria-current="route.path === '/' ? 'page' : undefined">发现活动</RouterLink>
        <a class="nav-item agent-link" :href="agentUrl">
          <IconGlyph name="sparkles" :size="17" />AI 活动助手
        </a>
        <RouterLink class="nav-item" to="/me">我的活动</RouterLink>
        <RouterLink class="nav-item notifications-link" :to="{ path: '/me', query: { tab: 'notifications' } }"
          :aria-label="auth.unreadCount ? `站内通知，${auth.unreadCount} 条未读` : '站内通知'">
          <IconGlyph name="bell" />
          <span v-if="auth.unreadCount" class="unread-count" aria-hidden="true">
            {{ auth.unreadCount > 99 ? '99+' : auth.unreadCount }}
          </span>
        </RouterLink>
        <details v-if="auth.user" ref="accountMenu" class="account">
          <summary class="nav-item">
            <IconGlyph name="user" :size="18" />
            <span>{{ auth.user.displayName }}</span>
          </summary>
          <div class="account-popover">
            <button class="btn btn--ghost" type="button" :disabled="logoutPending" :aria-busy="logoutPending"
              @click="logout">{{ logoutPending ? '正在退出' : '退出登录' }}</button>
          </div>
        </details>
        <template v-else-if="auth.initialized">
          <RouterLink class="nav-item" to="/login">登录</RouterLink>
          <RouterLink class="nav-item register-link" to="/register">注册</RouterLink>
        </template>
      </nav>
    </div>
    <div v-if="logoutError" class="notice notice--danger logout-notice" role="alert">
      <span>退出登录未完成。{{ logoutError }}</span>
      <button class="btn btn--secondary" type="button" :disabled="logoutPending" @click="logout">重试退出</button>
    </div>
  </header>
</template>

<style scoped>
.app-header {
  position: sticky;
  top: 0;
  z-index: var(--z-header);
  background: var(--color-surface-page);
  border-bottom: 1px solid var(--color-border-subtle);
}
.header-inner {
  display: grid;
  grid-template-columns: auto minmax(16rem, 1fr) auto;
  align-items: center;
  gap: clamp(var(--space-2), 1.5vw, var(--space-6));
  height: var(--shell-header-height);
}
.brand {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
  min-height: var(--touch-target-min);
  color: var(--color-ink-900);
  font-size: var(--text-lg);
  font-weight: var(--weight-bold);
  text-decoration: none;
  letter-spacing: -0.04em;
}
.brand svg { flex: none; color: var(--color-brand-mark); }
.header-search {
  display: grid;
  grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr) auto;
  align-items: center;
  width: 100%;
  max-width: 32rem;
  padding: 2px;
  justify-self: center;
  border: 1px solid var(--color-border-strong);
  border-radius: var(--radius-pill);
  background: var(--color-surface-subtle);
}
.keyword-field, .city-field { display: flex; align-items: center; min-width: 0; }
.keyword-field { padding-inline-start: var(--space-3); }
.city-field { padding-inline-start: var(--space-2); border-inline-start: 1px solid var(--color-border-default); }
.header-search label {
  flex: none;
  color: var(--color-ink-700);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
}
.header-search :is(input, select) {
  width: 100%;
  min-width: 0;
  padding-inline: var(--space-2);
  border-color: transparent;
  background: transparent;
  font-size: var(--text-sm);
}
.search-submit { border-radius: var(--radius-pill); }
.header-nav { display: flex; align-items: center; gap: var(--space-1); }
.nav-item {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: var(--space-1);
  min-height: var(--touch-target-min);
  padding-inline: var(--space-2);
  color: var(--color-ink-700);
  border-radius: var(--radius-btn);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-decoration: none;
  white-space: nowrap;
}
.nav-item:hover { background: var(--color-surface-subtle); color: var(--color-ink-900); }
.nav-current { color: var(--color-ink-900); }
.nav-current::after {
  position: absolute;
  inset: auto var(--space-2) 0;
  height: 2px;
  border-radius: var(--radius-pill);
  background: var(--color-brand-mark);
  content: '';
}
.agent-link, .register-link { background: var(--color-brand-subtle); color: var(--color-brand-text); }
.notifications-link { min-width: var(--touch-target-min); }
.unread-count {
  position: absolute;
  top: 2px;
  right: 0;
  min-width: 1.15rem;
  padding-inline: 3px;
  color: var(--color-info-text);
  background: var(--color-info-bg);
  border-radius: var(--radius-pill);
  font-size: var(--text-badge);
  text-align: center;
}
.account { position: relative; }
.account summary { list-style: none; cursor: pointer; }
.account summary::-webkit-details-marker { display: none; }
.account summary span { max-width: 7rem; overflow: hidden; text-overflow: ellipsis; }
.account summary:focus-visible { outline: 2px solid var(--color-focus); outline-offset: 2px; }
.account-popover {
  position: absolute;
  inset: 100% 0 auto auto;
  padding: var(--space-2);
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card);
  background: var(--color-surface-page);
  white-space: nowrap;
}
.logout-notice {
  position: absolute;
  right: var(--space-4);
  display: grid;
  justify-items: start;
  gap: var(--space-2);
  max-width: calc(100% - 2 * var(--space-4));
}
@media (max-width: 959px) {
  .header-inner {
    grid-template-columns: max-content minmax(0, 1fr);
    height: auto;
    min-height: var(--shell-header-height);
    padding-block: var(--space-2);
    row-gap: var(--space-2);
  }
  .header-nav { justify-self: end; flex-wrap: wrap; justify-content: end; }
  .header-search { grid-column: 1 / -1; grid-row: 2; max-width: none; }
}
@media (max-width: 580px) {
  .header-inner { grid-template-columns: 1fr; }
  .header-nav { justify-self: start; justify-content: start; gap: 0; }
  .nav-item { padding-inline: var(--space-1); }
  .agent-link svg { display: none; }
  .register-link { padding-inline: var(--space-2); }
  .header-search { grid-row: 3; }
}
</style>
