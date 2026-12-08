import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { ActivityCategoryResponse, PublicActivityListItemResponse, VenueResponse } from '../types/api'
import HomeView from '../views/HomeView.vue'

const auth = vi.hoisted(() => ({
  user: null as { systemRole?: string } | null,
}))
vi.mock('../stores/auth', () => ({ useAuth: () => auth }))

enableAutoUnmount(afterEach)
beforeEach(() => {
  auth.user = null
})

const categories = [
  { id: 3, name: '手工', iconUrl: null, sortOrder: 20 },
  { id: 4, name: '球类', iconUrl: null, sortOrder: 10 },
] satisfies ActivityCategoryResponse[]

const venues = [
  { id: 23, name: '滨江体育馆', city: '上海', district: '浦东新区', address: '滨江大道 9 号', description: null, contactPhone: null },
  { id: 24, name: '天河球馆', city: '广州', district: '天河区', address: '天河路 21 号', description: null, contactPhone: null },
] satisfies VenueResponse[]

const activity = {
  id: 9,
  title: '滨江周末羽毛球',
  summary: '双打练习',
  coverUrl: null,
  categoryId: 4,
  categoryName: '球类',
  venueId: 23,
  venueName: '滨江体育馆',
  city: '上海',
  district: '浦东新区',
  address: '滨江大道 9 号',
  nextSessionStartTime: '2027-01-09T14:00:00',
} satisfies PublicActivityListItemResponse

async function openHome(path = '/') {
  const fetchApi = vi.fn(async (input: RequestInfo | URL, options?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    if (options?.method !== 'GET') throw new Error('Unexpected write request: ' + url.pathname)
    const dataByPath: Record<string, unknown> = {
      '/api/categories': categories,
      '/api/venues': venues,
      '/api/activities': {
        total: 1,
        totalPages: 1,
        pageNum: 1,
        pageSize: 8,
        records: [activity],
      },
    }
    const data = dataByPath[url.pathname]
    if (!data) throw new Error('Unexpected endpoint: ' + url.pathname)
    return new Response(JSON.stringify({ code: 200, message: 'ok', data }), {
      headers: { 'Content-Type': 'application/json' },
    })
  })
  vi.stubGlobal('fetch', fetchApi)

  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: HomeView },
      { path: '/events', component: { template: '<div />' } },
      { path: '/activities/:id', component: { template: '<div />' } },
      { path: '/studio', component: { template: '<div />' } },
      { path: '/studio/new', component: { template: '<div />' } },
      { path: '/admin', component: { template: '<div />' } },
    ],
  })
  await router.push(path)
  const wrapper = mount(HomeView, { global: { plugins: [router] } })
  await flushPromises()
  return { fetchApi, router, wrapper }
}

describe('精选落地首页 (/)', () => {
  it('展示 Hero 城市切换、分类入口、近期活动与本周末分区，切换城市触发实时重新拉取', async () => {
    const { fetchApi, router, wrapper } = await openHome('/')
    expect(wrapper.get('h1').text()).toContain('同城精选')
    expect(wrapper.findAll('.ticket-card__name').map((el) => el.text())).toEqual(['球类', '手工'])
    expect(wrapper.get('article h3').text()).toBe(activity.title)
    expect(wrapper.get('article a').attributes('href')).toBe('/activities/9')
    expect(wrapper.find('.creator-strip').exists()).toBe(false)

    expect(wrapper.get('#hero-city-link').attributes('href')).toBe('/events')

    await wrapper.get('#hero-city-trigger').trigger('click')
    await flushPromises()
    const menuItems = wrapper.findAll('#hero-city-menu [role="menuitem"]')
    expect(menuItems.map((el) => el.text())).toContain('上海')
    await menuItems.find((el) => el.text().includes('上海'))!.trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/')
    expect(router.currentRoute.value.query).toEqual({ city: '上海' })
    expect(wrapper.get('h1').text()).toContain('上海')
    expect(decodeURIComponent(wrapper.get('#hero-city-link').attributes('href') ?? '')).toBe('/events?city=上海')
    const activityUrls = fetchApi.mock.calls.map(([input]) => String(input)).filter((u) => u.startsWith('/api/activities'))
    expect(activityUrls.some((u) => decodeURIComponent(u).includes('city=上海'))).toBe(true)

    await wrapper.get('#hero-city-trigger').trigger('click')
    await flushPromises()
    await wrapper.get('.eb-city-menu__item--all').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/')
    expect(router.currentRoute.value.query).toEqual({})
    expect(wrapper.get('#hero-city-link').attributes('href')).toBe('/events')

    const todayTab = wrapper.findAll('.feed-tab').find((b) => b.text() === '今天')
    expect(todayTab).toBeTruthy()
    await todayTab!.trigger('click')
    await flushPromises()
    expect(todayTab!.attributes('aria-selected')).toBe('true')
    const latestUrl = fetchApi.mock.calls
      .map(([input]) => String(input))
      .filter((u) => u.startsWith('/api/activities'))
      .pop()
    expect(latestUrl).toContain('beginDate=')
  })

  it('管理员登录时展示顶部创建活动快捷横幅与平台管理入口，主办方仅见创作台入口', async () => {
    auth.user = { systemRole: 'ADMIN' }
    const { wrapper } = await openHome('/')
    expect(wrapper.find('.creator-strip').exists()).toBe(true)
    expect(wrapper.get('.creator-strip__cta').attributes('href')).toBe('/studio/new')
    expect(wrapper.find('a[href="/admin"]').exists()).toBe(true)

    auth.user = { systemRole: 'ORGANIZER' }
    const org = await openHome('/')
    expect(org.wrapper.find('.creator-strip').exists()).toBe(true)
    expect(org.wrapper.find('a[href="/admin"]').exists()).toBe(false)
  })

  it('竖向卡片上的分享和收藏按钮保持禁用占位且点击不发请求', async () => {
    const { fetchApi, wrapper } = await openHome('/')
    const before = fetchApi.mock.calls.length
    const disabled = wrapper.findAll('[aria-disabled="true"]')
    expect(disabled.length).toBeGreaterThanOrEqual(2)
    for (const btn of disabled) {
      expect(btn.attributes()).toHaveProperty('disabled')
      ;(btn.element as HTMLElement).click()
    }
    await flushPromises()
    expect(fetchApi).toHaveBeenCalledTimes(before)
  })
})
