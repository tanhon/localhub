<script setup lang="ts">
import { computed, watch } from 'vue'
import { RouterView, useRoute, useRouter } from 'vue-router'
import AppFooter from './components/AppFooter.vue'
import AppHeader from './components/AppHeader.vue'
import { useAuth } from './stores/auth'

const auth = useAuth()
const route = useRoute()
const router = useRouter()

const hideFooter = computed(() =>
  route.path === '/login'
  || route.path === '/register'
  || route.path.startsWith('/studio')
  || route.path.startsWith('/admin'),
)

watch(() => auth.user, (user) => {
  if (!user && route.meta.requiresAuth) {
    void router.replace({ path: '/login', query: { redirect: route.fullPath } })
  }
})
</script>

<template>
  <div class="app-shell">
    <AppHeader />
    <main id="main-content" class="app-main" tabindex="-1">
      <RouterView />
    </main>
    <AppFooter v-if="!hideFooter" />
  </div>
</template>

<style scoped>
.app-shell {
  display: flex;
  flex-direction: column;
  min-height: 100dvh;
}
.app-main {
  flex: 1 0 auto;
  scroll-margin-top: calc(var(--shell-header-height) + var(--space-4));
}
</style>
