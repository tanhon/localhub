import { createRouter, createWebHistory } from 'vue-router'
import { useAuth } from './stores/auth'
import ActivityDetailView from './views/ActivityDetailView.vue'
import EventsView from './views/EventsView.vue'
import HomeView from './views/HomeView.vue'

const searchOnlyKeys = ['keyword', 'categoryId', 'district', 'beginDate', 'endDate', 'pageNum', 'hotOnly', 'sort']

const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/',
      component: HomeView,
      beforeEnter(to) {
        if (searchOnlyKeys.some((key) => to.query[key] !== undefined)) {
          return { path: '/events', query: to.query }
        }
      },
    },
    { path: '/events', component: EventsView },
    { path: '/activities/:id', component: ActivityDetailView },
    { path: '/help', component: () => import('./views/HelpView.vue') },
    { path: '/login', component: () => import('./views/LoginView.vue') },
    { path: '/register', component: () => import('./views/RegisterView.vue') },
    { path: '/assistant-entry', component: () => import('./views/AssistantEntryView.vue'), meta: { requiresAuth: true } },
    { path: '/me', component: () => import('./views/MemberCenterView.vue'), meta: { requiresAuth: true } },
    { path: '/studio', component: () => import('./views/StudioEventsView.vue'), meta: { requiresAuth: true } },
    { path: '/studio/new', component: () => import('./views/StudioEditorView.vue'), meta: { requiresAuth: true } },
    { path: '/studio/events/:id', component: () => import('./views/StudioEditorView.vue'), meta: { requiresAuth: true } },
    { path: '/admin', component: () => import('./views/AdminOverviewView.vue'), meta: { requiresAuth: true } },
    { path: '/admin/venues', component: () => import('./views/AdminVenuesView.vue'), meta: { requiresAuth: true } },
    { path: '/admin/categories', component: () => import('./views/AdminCategoriesView.vue'), meta: { requiresAuth: true } },
    { path: '/admin/hotspots', component: () => import('./views/AdminHotspotsView.vue'), meta: { requiresAuth: true } },
    { path: '/admin/reliability', component: () => import('./views/AdminReliabilityView.vue'), meta: { requiresAuth: true } },
    { path: '/admin/users', component: () => import('./views/AdminUsersView.vue'), meta: { requiresAuth: true } },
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
