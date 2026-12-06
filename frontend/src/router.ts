import { createRouter, createWebHistory } from 'vue-router'
import { useAuth } from './stores/auth'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', component: () => import('./views/DiscoverView.vue') },
    { path: '/activities/:id', component: () => import('./views/ActivityDetailView.vue') },
    { path: '/login', component: () => import('./views/LoginView.vue') },
    { path: '/register', component: () => import('./views/RegisterView.vue') },
    { path: '/me', component: () => import('./views/MemberCenterView.vue'), meta: { requiresAuth: true } },
    { path: '/:pathMatch(.*)*', component: () => import('./views/NotFoundView.vue') },
  ],
  scrollBehavior(to, from, savedPosition) {
    return savedPosition ?? (to.path === from.path ? undefined : { top: 0 })
  },
})

router.beforeEach(async (to) => {
  if (!to.meta.requiresAuth) return
  const auth = useAuth()
  await auth.bootstrap()
  if (!auth.user) return { path: '/login', query: { redirect: to.fullPath } }
})

export default router
