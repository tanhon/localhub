import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { ActivityCategoryResponse, PublicActivityListItemResponse, VenueResponse } from '../types/api'
import EventsView from '../views/EventsView.vue'

enableAutoUnmount(afterEach)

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

const secondActivity = {
  ...activity,
  id: 10,
  title: '徐汇周末网球热身局',
} satisfies PublicActivityListItemResponse

async function openEvents(path = '/events') {
  const fetchApi = vi.fn(async (input: RequestInfo | URL, options?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    if (options?.method !== 'GET') throw new Error('Unexpected write request: ' + url.pathname)
    const pageNum = Number(url.searchParams.get('pageNum') ?? 1)
    const dataByPath: Record<string, unknown> = {
      '/api/categories': categories,
      '/api/venues': venues,
      '/api/activities': {
        total: 2,
        totalPages: 2,
        pageNum,
        pageSize: 12,
        records: pageNum === 1 ? [activity] : [secondActivity],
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
      { path: '/', component: { template: '<div />' } },
      { path: '/events', component: EventsView },
      { path: '/activities/:id', component: { template: '<div />' } },
    ],
  })
  await router.push(path)
  const wrapper = mount(EventsView, { global: { plugins: [router] } })
  await flushPromises()

  function requestedFilters() {
    const url = fetchApi.mock.calls.map(([input]) => String(input))
      .filter((value) => value.startsWith('/api/activities?')).at(-1)
    return Object.fromEntries(new URL(url ?? '/', 'http://localhost').searchParams)
  }

  return { fetchApi, requestedFilters, router, wrapper }
}

describe('全部活动检索页 (/events)', () => {
  it('同步分类、地点级联和自选日期到 URL 与后端请求，展示横向卡片与场馆分布', async () => {
    const { requestedFilters, router, wrapper } = await openEvents('/events?keyword=羽毛球&pageNum=2')
    const categoryButtons = wrapper.get('[aria-label="按分类筛选"]').findAll('button')
    expect(categoryButtons.map((b) => b.text())).toEqual(['全部分类', '球类', '手工'])
    expect(wrapper.get('article h3').text()).toBe(secondActivity.title)
    expect(wrapper.get('article a').attributes('href')).toBe('/activities/10')
    expect(wrapper.get('.map-panel__summary').text()).toContain('上海 · 浦东新区')
    expect(requestedFilters()).toMatchObject({ keyword: '羽毛球', pageNum: '2', pageSize: '12' })

    await categoryButtons[1].trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.query).toMatchObject({ categoryId: '4', keyword: '羽毛球' })
    expect(router.currentRoute.value.query.pageNum).toBeUndefined()
    expect(requestedFilters()).toMatchObject({ categoryId: '4', keyword: '羽毛球', pageNum: '1' })

    await wrapper.get('select[name="city"]').setValue('上海')
    await flushPromises()
    const district = wrapper.get('select[name="district"]')
    expect(district.findAll('option').map((o) => o.text())).toEqual(['全部区县', '浦东新区'])
    await district.setValue('浦东新区')
    await flushPromises()

    await wrapper.get('input[name="datePreset"][value="custom"]').setValue()
    await flushPromises()
    await wrapper.get('input[name="beginDate"]').setValue('2027-01-01')
    await flushPromises()
    await wrapper.get('input[name="endDate"]').setValue('2027-01-10')
    await flushPromises()

    expect(router.currentRoute.value.query).toMatchObject({
      city: '上海', district: '浦东新区', beginDate: '2027-01-01', endDate: '2027-01-10',
    })
    expect(requestedFilters()).toMatchObject({
      city: '上海', district: '浦东新区', beginDate: '2027-01-01', endDate: '2027-01-10',
    })

    await wrapper.get('select[name="city"]').setValue('广州')
    await flushPromises()
    expect(router.currentRoute.value.query.district).toBeUndefined()
    expect(requestedFilters()).not.toHaveProperty('district')
    expect(district.findAll('option').map((o) => o.text())).toEqual(['全部区县', '天河区'])
  })

  it('禁用地图、收藏、分享、价格、活动形式、语言和替代排序，点击占位控件不发请求', async () => {
    const { fetchApi, router, wrapper } = await openEvents()
    const requestCount = fetchApi.mock.calls.length
    const disabled = wrapper.findAll('[aria-disabled="true"]')
    expect(disabled.length).toBeGreaterThanOrEqual(10)
    expect(wrapper.text()).toContain('地图找活动功能暂未开放')

    for (const control of disabled) {
      expect(control.attributes()).toHaveProperty('disabled')
      ;(control.element as HTMLElement).click()
    }
    await flushPromises()

    expect(fetchApi).toHaveBeenCalledTimes(requestCount)
    expect(router.currentRoute.value.query).toEqual({})
  })

  it('滚动触底（或点击加载更多）自动追加下一页活动并去重展示结束提示', async () => {
    const { requestedFilters, wrapper } = await openEvents('/events')
    expect(wrapper.findAll('article')).toHaveLength(1)
    expect(wrapper.text()).toContain(activity.title)
    expect(wrapper.find('.events-sentinel__btn').exists()).toBe(true)

    await wrapper.get('.events-sentinel__btn').trigger('click')
    await flushPromises()

    expect(requestedFilters()).toMatchObject({ pageNum: '2', pageSize: '12' })
    expect(wrapper.findAll('article')).toHaveLength(2)
    expect(wrapper.text()).toContain(secondActivity.title)
    expect(wrapper.find('.events-end').text()).toContain('已展示全部 2 个活动')
  })

  it('支持勾选「仅看热门活动」筛选与切换「热门优先 / 按最近场次」排序', async () => {
    const { requestedFilters, router, wrapper } = await openEvents('/events')

    await wrapper.get('input[name="hotOnly"]').setValue(true)
    await flushPromises()
    expect(router.currentRoute.value.query.hotOnly).toBe('true')
    expect(requestedFilters().hotOnly).toBe('true')
    expect(wrapper.get('.active-chips').text()).toContain('仅看热门活动')

    await wrapper.get('select[name="sort"]').setValue('TIME')
    await flushPromises()
    expect(router.currentRoute.value.query.sort).toBe('TIME')
    expect(requestedFilters().sort).toBe('TIME')
  })
})
