import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { ActivityCategoryResponse, PublicActivityListItemResponse, VenueResponse } from '../types/api'
import DiscoverView from '../views/DiscoverView.vue'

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

async function openDiscover(path = '/') {
  const fetchApi = vi.fn(async (input: RequestInfo | URL, options?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost')
    if (options?.method !== 'GET') throw new Error('Unexpected write request: ' + url.pathname)
    const dataByPath: Record<string, unknown> = {
      '/api/categories': categories,
      '/api/venues': venues,
      '/api/activities': {
        total: 26,
        totalPages: 3,
        pageNum: Number(url.searchParams.get('pageNum') ?? 1),
        pageSize: 12,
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
      { path: '/', component: DiscoverView },
      { path: '/activities/:id', component: { template: '<div />' } },
    ],
  })
  await router.push(path)
  const wrapper = mount(DiscoverView, { global: { plugins: [router] } })
  await flushPromises()

  function requestedFilters() {
    const url = fetchApi.mock.calls.map(([input]) => String(input))
      .filter((value) => value.startsWith('/api/activities?')).at(-1)
    return Object.fromEntries(new URL(url ?? '/', 'http://localhost').searchParams)
  }

  return { fetchApi, requestedFilters, router, wrapper }
}

describe('活动发现', () => {
  it('显示 API 返回的分类、活动和场馆分布，筛选条件与 URL 和活动请求同步', async () => {
    const { requestedFilters, router, wrapper } = await openDiscover('/?keyword=羽毛球&pageNum=2')
    const categoryButtons = wrapper.get('[aria-label="活动分类快捷筛选"]').findAll('button')
    expect(categoryButtons.map((button) => button.text())).toEqual(['全部分类', '球类', '手工'])
    expect(wrapper.get('article h3').text()).toBe(activity.title)
    expect(wrapper.get('article a').attributes('href')).toBe('/activities/9')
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
    expect(district.findAll('option').map((option) => option.text())).toEqual(['全部区县', '浦东新区'])
    await district.setValue('浦东新区')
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
    expect(district.findAll('option').map((option) => option.text())).toEqual(['全部区县', '天河区'])
  })

  it('禁用地图、收藏、分享、价格、活动形式、语言和替代排序，操作占位控件不发请求', async () => {
    const { fetchApi, router, wrapper } = await openDiscover()
    const requestCount = fetchApi.mock.calls.length
    const disabled = wrapper.findAll('[aria-disabled="true"]')
    expect(disabled).toHaveLength(13)
    expect(wrapper.text()).toContain('互动地图视图暂未开放（待后端补充场馆经纬度）')

    for (const control of disabled) {
      expect(control.attributes()).toHaveProperty('disabled')
      const element = control.element as HTMLElement
      element.click()
    }
    await flushPromises()

    expect(fetchApi).toHaveBeenCalledTimes(requestCount)
    expect(router.currentRoute.value.query).toEqual({})
  })
})
