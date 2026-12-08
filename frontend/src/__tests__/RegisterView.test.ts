import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import RegisterView from '../views/RegisterView.vue'

const auth = vi.hoisted(() => ({
  register: vi.fn(),
}))

vi.mock('../stores/auth', () => ({ useAuth: () => auth }))
enableAutoUnmount(afterEach)

async function openRegister() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/register', component: RegisterView },
      { path: '/login', component: { template: '<div />' } },
      { path: '/', component: { template: '<div />' } },
    ],
  })
  await router.push('/register')
  const wrapper = mount(RegisterView, { global: { plugins: [router] } })
  await flushPromises()
  return { wrapper, router }
}

beforeEach(() => {
  vi.resetAllMocks()
})

describe('RegisterView live password feedback', () => {
  it('hides static password rule text until user types and validates dynamically on input', async () => {
    const { wrapper } = await openRegister()

    expect(wrapper.find('#register-password-feedback').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('使用 15 至 72 个英文字母')

    const pwd = wrapper.get('#register-password')
    await pwd.setValue('abc12')
    expect(wrapper.get('#register-password-feedback').text()).toBe('密码至少 8 个字符')

    await pwd.setValue('abc 12345')
    expect(wrapper.get('#register-password-feedback').text()).toContain('包含非法字符')

    await pwd.setValue('abcdef12')
    expect(wrapper.get('#register-password-feedback').text()).toBe('密码需包含大小写字母和数字')

    await pwd.setValue('Abcdefgh')
    expect(wrapper.get('#register-password-feedback').text()).toBe('密码需包含大小写字母和数字')

    await pwd.setValue('Abc12345')
    const feedback = wrapper.get('#register-password-feedback')
    expect(feedback.text()).toBe('密码格式符合要求')
    expect(feedback.classes()).toContain('password-feedback--success')

    await pwd.setValue('Abc12345!')
    expect(wrapper.get('#register-password-feedback').text()).toBe('密码格式符合要求')

    const confirm = wrapper.get('#register-confirm-password')
    await confirm.setValue('Wrong123')
    expect(wrapper.get('#register-confirm-feedback').text()).toContain('两次输入的密码不一致')

    await confirm.setValue('Abc12345!')
    expect(wrapper.get('#register-confirm-feedback').text()).toContain('两次密码输入一致')
  })
})
