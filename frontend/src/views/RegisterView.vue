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
const confirmPassword = ref('')
const errors = reactive({ email: '', password: '', confirmPassword: '' })
const serverError = ref('')
const submitting = ref(false)

function passwordError(value: string) {
  if (!value.trim()) return '请输入密码。'
  if (value.length < 15 || value.length > 72) return '密码须为 15 至 72 个字符。'
  return /^[A-Za-z0-9!@#$%^&*._-]+$/.test(value) ? '' : '密码含有不支持的字符。'
}

async function submit() {
  if (submitting.value) return
  serverError.value = ''
  errors.email = email.value.trim() ? '' : '请输入邮箱。'
  if (emailField.value?.validity.typeMismatch) errors.email = '请输入正确的邮箱地址。'
  errors.password = passwordError(password.value)
  errors.confirmPassword = ''
  if (!confirmPassword.value.trim()) errors.confirmPassword = '请再次输入密码。'
  else if (password.value !== confirmPassword.value) errors.confirmPassword = '两次输入的密码不一致。'
  if (errors.email || errors.password || errors.confirmPassword) {
    await nextTick()
    form.value?.querySelector<HTMLInputElement>('[aria-invalid="true"]')?.focus()
    return
  }

  submitting.value = true
  try {
    await auth.register({
      email: email.value.trim(),
      password: password.value,
      confirmPassword: confirmPassword.value,
    })
    await router.replace({
      path: '/login',
      query: { registered: '1', redirect: redirect.value === '/' ? undefined : redirect.value },
    })
  } catch (error) {
    serverError.value = errorMessage(error, '注册未成功，请检查表单后重试。')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <AuthFormCard title="注册 LocalHub">
    <form
      ref="form"
      novalidate
      :aria-describedby="serverError ? 'register-error' : undefined"
      @submit.prevent="submit"
    >
      <p v-if="serverError" id="register-error" class="notice notice--danger" role="alert">{{ serverError }}</p>

      <div class="field">
        <label for="register-email">邮箱</label>
        <input
          id="register-email"
          ref="emailField"
          v-model="email"
          name="email"
          type="email"
          autocomplete="email"
          maxlength="255"
          required
          :aria-invalid="Boolean(errors.email)"
          :aria-describedby="errors.email ? 'register-email-error' : undefined"
          @input="errors.email = ''"
        />
        <p v-if="errors.email" id="register-email-error" class="field-error">{{ errors.email }}</p>
      </div>

      <div class="field">
        <label for="register-password">密码</label>
        <input
          id="register-password"
          v-model="password"
          name="password"
          type="password"
          autocomplete="new-password"
          required
          :aria-invalid="Boolean(errors.password)"
          :aria-describedby="errors.password ? 'register-password-error register-password-hint' : 'register-password-hint'"
          @input="errors.password = ''; errors.confirmPassword = ''"
        />
        <p id="register-password-hint" class="field-hint">
          使用 15 至 72 个英文字母、数字或以下符号 <span class="password-symbols">! @ # $ % ^ &amp; * . _ -</span>
        </p>
        <p v-if="errors.password" id="register-password-error" class="field-error">{{ errors.password }}</p>
      </div>

      <div class="field">
        <label for="register-confirm-password">确认密码</label>
        <input
          id="register-confirm-password"
          v-model="confirmPassword"
          name="confirmPassword"
          type="password"
          autocomplete="new-password"
          required
          :aria-invalid="Boolean(errors.confirmPassword)"
          :aria-describedby="errors.confirmPassword ? 'register-confirm-password-error' : undefined"
          @input="errors.confirmPassword = ''"
        />
        <p v-if="errors.confirmPassword" id="register-confirm-password-error" class="field-error">
          {{ errors.confirmPassword }}
        </p>
      </div>

      <button class="btn btn--primary" type="submit" :disabled="submitting" :aria-busy="submitting">
        {{ submitting ? '注册中…' : '注册' }}
      </button>
    </form>

    <template #footer>
      <span>已有账号？</span>
      <RouterLink :to="{ path: '/login', query: { redirect: redirect === '/' ? undefined : redirect } }">
        登录
      </RouterLink>
    </template>
  </AuthFormCard>
</template>

<style scoped>
.password-symbols {
  white-space: nowrap;
}
</style>
