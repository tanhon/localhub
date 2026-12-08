<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter, type LocationQueryRaw } from 'vue-router'
import { listVenues } from '../api/activities'
import { errorMessage } from '../api/client'
import { useAuth } from '../stores/auth'
import IconGlyph from './IconGlyph.vue'

const auth = useAuth()
const route = useRoute()
const router = useRouter()
const keyword = ref('')
const city = ref('')
const venueCities = ref<string[]>([])
const accountMenu = ref<HTMLDetailsElement>()
const logoutPending = ref(false)
const logoutError = ref('')

const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')
const canManageStudio = computed(() =>
  auth.user?.systemRole === 'ADMIN' || auth.user?.systemRole === 'ORGANIZER',
)
const avatarLetter = computed(() => (auth.user?.displayName?.trim()?.[0] ?? 'U').toUpperCase())

const cities = computed(() => {
  const values = new Set(venueCities.value)
  if (city.value) values.add(city.value)
  return [...values].sort((a, b) => a.localeCompare(b, 'zh-CN'))
})

watch(() => [route.path, route.query.keyword, route.query.city], () => {
  if (route.path !== '/' && route.path !== '/events') return
  keyword.value = typeof route.query.keyword === 'string' ? route.query.keyword : ''
  city.value = typeof route.query.city === 'string' ? route.query.city : ''
}, { immediate: true })

onMounted(async () => {
  try {
    const venues = await listVenues()
    venueCities.value = venues.map((v) => v.city).filter(Boolean)
  } catch {
    // Keyword search stays usable even when venue list is unavailable.
  }
})

function search() {
  const query: LocationQueryRaw = route.path === '/events' ? { ...route.query } : {}
  if (city.value !== query.city) delete query.district
  delete query.pageNum
  query.keyword = keyword.value.trim() || undefined
  query.city = city.value || undefined
  void router.push({ path: '/events', query })
}

function closeMenu() {
  if (accountMenu.value) accountMenu.value.open = false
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
    closeMenu()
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
  <header class="eb-header">
    <a class="lh-skip-link" href="#main-content" @click="skipToContent">跳至主内容</a>
    <div class="eb-header__inner">
      <RouterLink class="eb-brand" to="/" aria-label="LocalHub 首页">
        <svg viewBox="0 0 28 28" width="26" height="26" aria-hidden="true">
          <path d="M14 2a9.5 9.5 0 0 0-9.5 9.5C4.5 18.4 14 26 14 26s9.5-7.6 9.5-14.5A9.5 9.5 0 0 0 14 2Z" fill="currentColor" />
          <circle cx="14" cy="11.2" r="3.4" fill="#FFFFFF" />
        </svg>
        <span>localhub</span>
      </RouterLink>

      <form class="eb-search" role="search" aria-label="搜索活动" @submit.prevent="search">
        <div class="eb-search__field eb-search__keyword">
          <IconGlyph name="search" :size="18" class="eb-search__icon" />
          <label class="sr-only" for="header-keyword">关键词</label>
          <input id="header-keyword" v-model="keyword" type="search" placeholder="搜索活动" maxlength="100" />
        </div>
        <span class="eb-search__divider" aria-hidden="true" />
        <div class="eb-search__field eb-search__city">
          <IconGlyph name="pin" :size="17" class="eb-search__icon" />
          <label class="sr-only" for="header-city">城市</label>
          <select id="header-city" v-model="city">
            <option value="">全部城市</option>
            <option v-for="name in cities" :key="name" :value="name">{{ name }}</option>
          </select>
        </div>
        <button class="eb-search__submit" type="submit" aria-label="搜索活动">
          <IconGlyph name="search" :size="17" />
        </button>
      </form>

      <RouterLink class="eb-ai-pill" to="/assistant-entry">
        <IconGlyph name="sparkles" :size="16" class="eb-ai-pill__icon" />
        <span>AI 助手</span>
      </RouterLink>

      <nav class="eb-nav" aria-label="主导航">
        <template v-if="auth.user">
          <RouterLink
            v-if="canManageStudio"
            class="eb-stack-item"
            to="/studio/new"
            :class="{ 'is-active': route.path.startsWith('/studio') }"
          >
            <IconGlyph name="plus" :size="18" />
            <span>创建活动</span>
          </RouterLink>
          <RouterLink
            v-if="isAdmin"
            class="eb-stack-item"
            to="/admin"
            :class="{ 'is-active': route.path.startsWith('/admin') }"
          >
            <IconGlyph name="shield" :size="18" />
            <span>平台管理</span>
          </RouterLink>
          <RouterLink
            class="eb-stack-item eb-stack-item--bell"
            :to="{ path: '/me', query: { tab: 'notifications' } }"
            :aria-label="auth.unreadCount ? `站内通知，${auth.unreadCount} 条未读` : '站内通知'"
          >
            <IconGlyph name="bell" :size="18" />
            <span>通知</span>
            <span v-if="auth.unreadCount" class="eb-nav__badge" aria-hidden="true">
              {{ auth.unreadCount > 99 ? '99+' : auth.unreadCount }}
            </span>
          </RouterLink>
          <button
            class="eb-stack-item"
            type="button"
            disabled
            aria-disabled="true"
            title="收藏功能暂未开放"
          >
            <IconGlyph name="heart" :size="18" />
            <span>收藏</span>
          </button>
          <RouterLink
            class="eb-stack-item"
            to="/me"
            :class="{ 'is-active': route.path === '/me' && route.query.tab !== 'notifications' }"
          >
            <IconGlyph name="ticket" :size="18" />
            <span>我的预约</span>
          </RouterLink>

          <details ref="accountMenu" class="eb-account">
            <summary class="eb-account__trigger">
              <span class="eb-avatar" aria-hidden="true">{{ avatarLetter }}</span>
              <span class="eb-account__name">{{ auth.user.displayName }}</span>
              <IconGlyph name="chevronDown" :size="15" />
            </summary>
            <div class="eb-account__menu">
              <div class="eb-account__group">
                <RouterLink class="eb-account__link" to="/events" @click="closeMenu">浏览全部活动</RouterLink>
                <RouterLink v-if="canManageStudio" class="eb-account__link" to="/studio" @click="closeMenu">活动创作台</RouterLink>
                <RouterLink v-if="canManageStudio" class="eb-account__link" to="/studio/new" @click="closeMenu">发布新活动</RouterLink>
                <RouterLink v-if="isAdmin" class="eb-account__link" to="/admin" @click="closeMenu">平台管理后台</RouterLink>
                <RouterLink class="eb-account__link" to="/assistant-entry" @click="closeMenu">AI 活动助手</RouterLink>
              </div>
              <div class="eb-account__group">
                <RouterLink class="eb-account__link" to="/me" @click="closeMenu">我的预约</RouterLink>
                <RouterLink class="eb-account__link" :to="{ path: '/me', query: { tab: 'waitlists' } }" @click="closeMenu">我的候补</RouterLink>
                <RouterLink class="eb-account__link eb-account__link--split" :to="{ path: '/me', query: { tab: 'notifications' } }" @click="closeMenu">
                  <span>站内通知</span>
                  <span v-if="auth.unreadCount" class="badge badge--peach">{{ auth.unreadCount }}</span>
                </RouterLink>
              </div>
              <div class="eb-account__group">
                <button type="button" class="eb-account__logout" :disabled="logoutPending" :aria-busy="logoutPending" @click="logout">
                  {{ logoutPending ? '正在退出…' : '退出登录' }}
                </button>
              </div>
            </div>
          </details>
        </template>

        <template v-else>
          <RouterLink
            class="eb-nav__item"
            to="/events"
            :class="{ 'is-active': route.path === '/events' }"
            :aria-current="route.path === '/events' ? 'page' : undefined"
          >全部活动</RouterLink>
          <RouterLink class="eb-nav__item" to="/me">我的预约</RouterLink>
          <template v-if="auth.initialized">
            <RouterLink class="eb-nav__item" to="/login">登录</RouterLink>
            <RouterLink class="eb-nav__cta" to="/register">注册</RouterLink>
          </template>
        </template>
      </nav>
    </div>

    <div v-if="logoutError" class="eb-header__alert" role="alert">
      <div class="container--wide eb-header__alert-inner">
        <span>{{ logoutError }}</span>
        <button class="btn btn--secondary" type="button" :disabled="logoutPending" @click="logout">重试退出</button>
      </div>
    </div>
  </header>
</template>

<style scoped>
.eb-header {
  position: sticky;
  top: 0;
  z-index: var(--z-header);
  background: var(--color-surface-page);
  border-bottom: 1px solid var(--color-border-subtle);
}
.eb-header__inner {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  max-width: var(--container-wide);
  min-height: var(--shell-header-height);
  margin-inline: auto;
  padding: 0.45rem clamp(1rem, 2vw, 1.5rem);
}
.eb-brand {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  flex: none;
  color: var(--color-brand-mark);
  font-family: var(--font-brand);
  font-size: 1.52rem;
  font-weight: var(--weight-heavy);
  letter-spacing: var(--tracking-brand);
  text-decoration: none;
  padding-right: var(--space-2);
}
.eb-brand:hover { color: var(--color-cta-bg); }

.eb-search {
  display: flex;
  align-items: center;
  flex: 1 1 22rem;
  max-width: 32rem;
  height: 46px;
  padding: 0 5px 0 14px;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-pill);
  background: var(--color-surface-subtle);
  transition: background-color var(--duration-fast), border-color var(--duration-fast), box-shadow var(--duration-fast);
}
.eb-search:hover { border-color: var(--color-border-strong); }
.eb-search:focus-within {
  background: var(--color-surface-page);
  border-color: var(--color-focus);
  box-shadow: var(--shadow-sm);
}
.eb-search__field {
  display: flex;
  align-items: center;
  gap: 0.45rem;
  min-width: 0;
  height: 100%;
}
.eb-search__keyword { flex: 1.35 1 0; }
.eb-search__city { position: relative; flex: 0.85 1 0; padding-left: 0.75rem; }
.eb-search__icon { flex: none; color: var(--color-ink-500); }
.eb-search__divider { width: 1px; height: 22px; background: var(--color-border-default); flex: none; }
.eb-search input,
.eb-search select {
  width: 100%;
  min-width: 0;
  height: 36px;
  min-height: 36px;
  padding: 0;
  border: 0;
  border-radius: 0;
  background: transparent;
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
  line-height: 36px;
}
.eb-search select { padding-right: 6px; }
.eb-search input::placeholder { color: var(--color-ink-500); font-weight: var(--weight-regular); }
.eb-search input:focus-visible,
.eb-search select:focus-visible { outline: none; }
.eb-search__submit {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 36px;
  height: 36px;
  margin-left: 4px;
  border: 0;
  border-radius: var(--radius-pill);
  background: var(--color-cta-bg);
  color: var(--color-cta-text);
  transition: background-color var(--duration-fast);
}
.eb-search__submit:hover { background: var(--color-cta-hover); }

.eb-ai-pill {
  display: inline-flex;
  align-items: center;
  gap: 0.4rem;
  flex: none;
  height: 40px;
  padding: 0 0.85rem;
  border: 1px solid var(--color-border-default);
  border-radius: var(--radius-pill);
  background: var(--color-surface-page);
  color: var(--color-ink-900);
  font-size: var(--text-sm);
  font-weight: var(--weight-bold);
  text-decoration: none;
  white-space: nowrap;
  box-shadow: var(--shadow-xs);
  transition: background-color var(--duration-fast), border-color var(--duration-fast);
}
.eb-ai-pill:hover {
  background: var(--color-brand-subtle);
  border-color: var(--color-brand-border);
  color: var(--color-ink-900);
}
.eb-ai-pill__icon { color: var(--color-brand-mark); }

.eb-nav {
  display: flex;
  align-items: center;
  gap: 0.25rem;
  margin-left: auto;
  flex: none;
}
.eb-nav__item {
  display: inline-flex;
  align-items: center;
  gap: 0.3rem;
  min-height: 40px;
  padding: 0 0.75rem;
  border-radius: var(--radius-pill);
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-decoration: none;
  white-space: nowrap;
  transition: background-color var(--duration-fast);
}
.eb-nav__item:hover { background: var(--color-surface-subtle); color: var(--color-ink-900); }
.eb-nav__item.is-active { background: var(--color-surface-muted); color: var(--color-ink-900); }
.eb-nav__cta {
  display: inline-flex;
  align-items: center;
  min-height: 40px;
  padding: 0 1rem;
  margin-left: 0.2rem;
  border-radius: var(--radius-btn);
  background: var(--color-cta-bg);
  color: var(--color-cta-text);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  text-decoration: none;
  white-space: nowrap;
}
.eb-nav__cta:hover { background: var(--color-cta-hover); color: var(--color-cta-text); }

/* Eventbrite logged-in icon-above-label nav */
.eb-stack-item {
  position: relative;
  display: inline-flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 2px;
  min-width: 56px;
  height: 48px;
  padding: 0 0.6rem;
  border: 0;
  border-radius: 10px;
  background: transparent;
  color: var(--color-ink-800);
  font-size: var(--text-badge);
  font-weight: var(--weight-semibold);
  line-height: 1.2;
  text-decoration: none;
  white-space: nowrap;
  transition: background-color var(--duration-fast), color var(--duration-fast);
}
.eb-stack-item:hover:not(:disabled) {
  background: var(--color-surface-subtle);
  color: var(--color-ink-900);
}
.eb-stack-item.is-active {
  color: var(--color-brand-text);
  background: var(--color-brand-subtle);
}
.eb-nav__badge {
  position: absolute;
  top: 2px;
  right: 8px;
  min-width: 17px;
  height: 17px;
  padding: 0 4px;
  border-radius: var(--radius-pill);
  background: var(--color-cta-bg);
  color: var(--color-cta-text);
  font-size: 0.6875rem;
  font-weight: var(--weight-bold);
  line-height: 17px;
  text-align: center;
}

.eb-account { position: relative; margin-left: 0.2rem; }
.eb-account__trigger {
  display: inline-flex;
  align-items: center;
  gap: 0.45rem;
  min-height: 42px;
  padding: 0 0.65rem 0 0.35rem;
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-pill);
  background: var(--color-surface-subtle);
  color: var(--color-ink-900);
  font-size: var(--text-sm);
  font-weight: var(--weight-semibold);
  list-style: none;
  cursor: pointer;
}
.eb-account__trigger::-webkit-details-marker { display: none; }
.eb-account__trigger:hover { background: var(--color-surface-muted); }
.eb-avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border-radius: var(--radius-pill);
  background: var(--color-ink-900);
  color: var(--color-ink-inverse);
  font-size: 0.8125rem;
  font-weight: var(--weight-bold);
}
.eb-account__name { max-width: 6.5rem; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.eb-account__menu {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  z-index: var(--z-popover);
  min-width: 13.5rem;
  border: 1px solid var(--color-border-subtle);
  border-radius: 12px;
  background: var(--color-surface-page);
  box-shadow: var(--shadow-lg);
  overflow: hidden;
}
.eb-account__group {
  display: grid;
  padding: 0.35rem;
}
.eb-account__group + .eb-account__group {
  border-top: 1px solid var(--color-border-subtle);
}
.eb-account__link,
.eb-account__logout {
  display: flex;
  align-items: center;
  width: 100%;
  min-height: 40px;
  padding: 0 0.75rem;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--color-ink-800);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
  text-align: left;
  text-decoration: none;
}
.eb-account__link--split { justify-content: space-between; gap: var(--space-2); }
.eb-account__link:hover,
.eb-account__logout:hover { background: var(--color-surface-subtle); color: var(--color-ink-900); }

.eb-header__alert {
  border-top: 1px solid var(--color-danger-border);
  background: var(--color-danger-bg);
  color: var(--color-danger-text);
  font-size: var(--text-sm);
  font-weight: var(--weight-medium);
}
.eb-header__alert-inner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding-block: var(--space-2);
}

@media (max-width: 1180px) {
  .eb-header__inner { flex-wrap: wrap; row-gap: 0.5rem; }
  .eb-search { order: 3; flex: 1 1 100%; max-width: none; }
}
@media (max-width: 640px) {
  .eb-ai-pill__tag { display: none; }
  .eb-stack-item { min-width: 44px; padding: 0 0.35rem; }
  .eb-stack-item span:not(.eb-nav__badge) { display: none; }
  .eb-account__name { display: none; }
  .eb-search__city { max-width: 7.5rem; }
}
</style>
