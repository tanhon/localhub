<script setup lang="ts">
import { watch } from 'vue'
import { RouterView, useRoute, useRouter } from 'vue-router'
import AppHeader from './components/AppHeader.vue'
import { useAuth } from './stores/auth'

const auth = useAuth()
const route = useRoute()
const router = useRouter()

watch(() => auth.user, (user) => {
  if (!user && route.meta.requiresAuth) {
    void router.replace({ path: '/login', query: { redirect: route.fullPath } })
  }
})
</script>

<template>
  <AppHeader />
  <main id="main-content" tabindex="-1">
    <RouterView />
  </main>
</template>

<style scoped>
main { scroll-margin-top: var(--space-4); }
@media (max-width: 959px) {
  main { scroll-margin-top: calc(var(--shell-header-height) + var(--space-4)); }
}
@media (max-width: 580px) {
  main { scroll-margin-top: calc(2 * var(--shell-header-height) + var(--space-4)); }
}
</style>
