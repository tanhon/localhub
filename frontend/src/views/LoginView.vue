<script setup lang="ts">
import { computed, nextTick, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { errorMessage } from '../api/client'
import AuthFormCard from '../components/AuthFormCard.vue'
import { useAuth } from '../stores/auth'
import { safeRedirect } from '../utils/redirect'

const route = useRoute()
const router = useRouter()
const auth = useAuth()
const redirect = computed(() => safeRedirect(route.query.redirect))
const form = ref<HTMLFormElement>()
const emailField = ref<HTMLInputElement>()
const email = ref('')
const password = ref('')
const errors = reactive({ email: '', password: '' })
const serverError = ref('')
const submitting = ref(false)

async function submit() {
  if (submitting.value) return
  serverError.value = ''
  errors.email = email.value.trim() ? '' : '请输入邮箱。'
  if (emailField.value?.validity.typeMismatch) errors.email = '请输入正确的邮箱地址。'
  errors.password = password.value.trim() ? '' : '请输入密码。'
  if (errors.email || errors.password) {
    await nextTick()
    form.value?.querySelector<HTMLInputElement>('[aria-invalid="true"]')?.focus()
    return
  }

  submitting.value = true
  try {
    await auth.login({ email: email.value.trim(), password: password.value })
    await router.replace(redirect.value)
  } catch (error) {
    serverError.value = errorMessage(error, '登录未成功，请检查邮箱和密码后重试。')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <AuthFormCard title="登录 LocalHub">
    <form
      ref="form"
      novalidate
      :aria-describedby="serverError ? 'login-error' : undefined"
      @submit.prevent="submit"
    >
      <p v-if="route.query.registered === '1'" class="notice notice--success" role="status">
        注册成功，请用新账号登录。
      </p>
      <p v-else-if="route.query.loggedOut === '1'" class="notice notice--success" role="status">
        你已安全退出，重新登录后可继续使用 LocalHub 与 AI 助手。
      </p>
      <p v-else-if="redirect === '/assistant-entry'" class="notice notice--info" role="status">
        请先登录你的 LocalHub 账号，再使用 AI 活动助手。
      </p>
      <p v-if="serverError" id="login-error" class="notice notice--danger" role="alert">{{ serverError }}</p>

      <div class="field">
        <label for="login-email">邮箱</label>
        <input
          id="login-email"
          ref="emailField"
          v-model="email"
          name="email"
          type="email"
          autocomplete="username"
          maxlength="255"
          required
          :aria-invalid="Boolean(errors.email)"
          :aria-describedby="errors.email ? 'login-email-error' : undefined"
          @input="errors.email = ''"
        />
        <p v-if="errors.email" id="login-email-error" class="field-error">{{ errors.email }}</p>
      </div>

      <div class="field">
        <label for="login-password">密码</label>
        <input
          id="login-password"
          v-model="password"
          name="password"
          type="password"
          autocomplete="current-password"
          required
          :aria-invalid="Boolean(errors.password)"
          :aria-describedby="errors.password ? 'login-password-error' : undefined"
          @input="errors.password = ''"
        />
        <p v-if="errors.password" id="login-password-error" class="field-error">{{ errors.password }}</p>
      </div>

      <button class="btn btn--primary" type="submit" :disabled="submitting" :aria-busy="submitting">
        {{ submitting ? '登录中…' : '登录' }}
      </button>
    </form>

    <template #footer>
      <span>还没有账号？</span>
      <RouterLink :to="{ path: '/register', query: { redirect: redirect === '/' ? undefined : redirect } }">
        注册
      </RouterLink>
    </template>
  </AuthFormCard>
</template>
