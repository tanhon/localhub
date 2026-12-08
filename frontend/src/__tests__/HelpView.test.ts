import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, describe, expect, it } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import HelpView from '../views/HelpView.vue'

enableAutoUnmount(afterEach)

async function openHelp() {
  const blank = { template: '<div />' }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: blank },
      { path: '/events', component: blank },
      { path: '/me', component: blank },
      { path: '/help', component: HelpView },
    ],
  })
  await router.push('/help')
  const wrapper = mount(HelpView, { global: { plugins: [router] } })
  await flushPromises()
  return { wrapper, router }
}

describe('HelpView (/help)', () => {
  it('renders public booking and waitlist FAQ topics and toggles answers cleanly', async () => {
    const { wrapper } = await openHelp()
    expect(wrapper.get('h1').text()).toBe('报名与候补常见问题')
    expect(wrapper.findAll('.faq-group')).toHaveLength(4)
    expect(wrapper.get('.aside-card--accent').text()).toContain('不理解的地方')
    expect(wrapper.get('.aside-card--accent').text()).toContain('进一步解释')

    const secondTrigger = wrapper.findAll('.faq-item__trigger')[1]!
    expect(secondTrigger.attributes('aria-expanded')).toBe('false')
    await secondTrigger.trigger('click')
    expect(secondTrigger.attributes('aria-expanded')).toBe('true')
  })

  it('filters questions by topic tab and live keyword search', async () => {
    const { wrapper } = await openHelp()
    const waitlistTab = wrapper.findAll('.help-topic').find((b) => b.text().includes('候补与转正'))
    await waitlistTab!.trigger('click')
    expect(wrapper.findAll('.faq-group')).toHaveLength(1)
    expect(wrapper.text()).toContain('候补是如何排队和自动转正的')

    const allTab = wrapper.findAll('.help-topic')[0]!
    await allTab.trigger('click')
    await wrapper.get('#help-search-input').setValue('密码')
    expect(wrapper.findAll('.faq-item')).toHaveLength(1)
    expect(wrapper.text()).toContain('至少 8 个字符')

    await wrapper.get('#help-search-input').setValue('不存在的冷门词xyz')
    expect(wrapper.find('.help-empty').exists()).toBe(true)
    await wrapper.get('.help-empty button').trigger('click')
    expect(wrapper.findAll('.faq-group')).toHaveLength(4)
  })
})
