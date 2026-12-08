<script setup lang="ts">
import { computed } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { useAuth } from '../stores/auth'
import IconGlyph from './IconGlyph.vue'

const auth = useAuth()
const route = useRoute()

const isAdmin = computed(() => auth.user?.systemRole === 'ADMIN')
const canManageStudio = computed(() =>
  auth.user?.systemRole === 'ADMIN' || auth.user?.systemRole === 'ORGANIZER',
)
const isListRoute = computed(() => route.path === '/studio')
const isNewRoute = computed(() => route.path === '/studio/new')
</script>

<template>
  <div class="studio-shell">
    <aside v-if="canManageStudio" class="studio-rail" aria-label="创作后台导航">
      <RouterLink
        to="/studio"
        class="rail-item"
        :class="{ 'rail-item--active': isListRoute }"
        title="活动管理"
        aria-label="活动管理"
      >
        <IconGlyph name="layers" :size="20" />
        <span>活动</span>
      </RouterLink>
      <RouterLink
        to="/studio/new"
        class="rail-item"
        :class="{ 'rail-item--active': isNewRoute }"
        title="创建活动"
        aria-label="创建活动"
      >
        <IconGlyph name="plus" :size="20" />
        <span>创建</span>
      </RouterLink>
      <span class="rail-divider" aria-hidden="true" />
      <RouterLink
        v-if="isAdmin"
        to="/admin"
        class="rail-item"
        title="平台管理后台"
        aria-label="平台管理后台"
      >
        <IconGlyph name="shield" :size="20" />
        <span>平台</span>
      </RouterLink>
      <RouterLink to="/" class="rail-item" title="返回发现页" aria-label="返回发现页">
        <IconGlyph name="home" :size="20" />
        <span>主站</span>
      </RouterLink>
    </aside>

    <div class="studio-canvas">
      <section v-if="!canManageStudio" class="studio-gate" role="alert">
        <div class="studio-gate__card">
          <span class="studio-gate__icon" aria-hidden="true">
            <IconGlyph name="alert" :size="28" />
          </span>
          <h1>仅限活动主办方访问</h1>
          <p>当前账号为普通会员，无法创建或管理活动。如需组织并发布本地活动，请联系平台管理员开通主办方权限。</p>
          <div class="studio-gate__actions">
            <RouterLink class="btn btn--primary btn--pill" to="/">返回首页</RouterLink>
            <RouterLink class="btn btn--secondary btn--pill" to="/me">查看我的预约</RouterLink>
          </div>
        </div>
      </section>

      <slot v-else />
    </div>
  </div>
</template>

<style scoped>
.studio-shell {
  display: flex;
  min-height: calc(100vh - var(--shell-header-height));
  background: #f8f7fa;
}

.studio-rail {
  position: sticky;
  top: var(--shell-header-height);
  height: calc(100vh - var(--shell-header-height));
  width: 72px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 0.4rem;
  padding: 1rem 0.5rem;
  background: #ffffff;
  border-right: 1px solid var(--color-border-subtle);
}

.rail-item {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 0.2rem;
  width: 56px;
  height: 54px;
  border-radius: 12px;
  color: var(--color-ink-500);
  font-size: 0.72rem;
  font-weight: var(--weight-semibold);
  text-decoration: none;
  transition: background-color 140ms ease, color 140ms ease;
}

.rail-item:hover {
  background: var(--color-surface-muted);
  color: var(--color-ink-900);
}

.rail-item--active {
  background: #eff2ff;
  color: var(--color-link);
}

.rail-divider {
  width: 32px;
  height: 1px;
  margin: 0.35rem 0;
  background: var(--color-border-subtle);
}

.studio-canvas {
  flex: 1;
  min-width: 0;
}

.studio-gate {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 60vh;
  padding: var(--space-8) var(--space-4);
}

.studio-gate__card {
  max-width: 28rem;
  width: 100%;
  padding: var(--space-8);
  border-radius: var(--radius-card);
  border: 1px solid var(--color-border-subtle);
  background: #ffffff;
  box-shadow: var(--shadow-sm);
  text-align: center;
}

.studio-gate__icon {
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

.studio-gate__card h1 {
  margin: 0 0 var(--space-3);
  color: var(--color-ink-900);
  font-size: var(--text-xl);
}

.studio-gate__card p {
  margin: 0 0 var(--space-6);
  color: var(--color-ink-500);
  font-size: var(--text-sm);
  line-height: 1.6;
}

.studio-gate__actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 0.75rem;
}

@media (max-width: 780px) {
  .studio-shell {
    flex-direction: column;
  }

  .studio-rail {
    position: static;
    width: 100%;
    height: auto;
    flex-direction: row;
    justify-content: flex-start;
    padding: 0.5rem 0.75rem;
    border-right: 0;
    border-bottom: 1px solid var(--color-border-subtle);
  }

  .rail-item {
    flex-direction: row;
    width: auto;
    height: 38px;
    padding: 0 0.85rem;
    gap: 0.4rem;
    font-size: var(--text-sm);
  }

  .rail-divider {
    width: 1px;
    height: 22px;
    margin: 0 0.25rem;
  }
}
</style>
