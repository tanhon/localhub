<script setup lang="ts">
import { computed, nextTick, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { errorMessage } from '../api/client'
import AuthFormCard from '../components/AuthFormCard.vue'
import { useAuth } from '../stores/auth'
import { safeRedirect } from '../utils/redirect'

const MIN_PASSWORD_LENGTH = 8
const MAX_PASSWORD_LENGTH = 72
const ALLOWED_PASSWORD_RE = /^[A-Za-z0-9!@#$%^&*._-]+$/

function hasRequiredCharacterTypes(value: string) {
  return /[A-Z]/.test(value) && /[a-z]/.test(value) && /\d/.test(value)
}

const route = useRoute()
const router = useRouter()
const auth = useAuth()
const redirect = computed(() => safeRedirect(route.query.redirect))
const form = ref<HTMLFormElement>()
const emailField = ref<HTMLInputElement>()
const email = ref('')
const password = ref('')
const confirmPassword = ref('')
const passwordTouched = ref(false)
const confirmTouched = ref(false)
const errors = reactive({ email: '', password: '', confirmPassword: '' })
const serverError = ref('')
const submitting = ref(false)

function passwordError(value: string) {
  if (!value.trim()) return '请输入密码。'
  if (!ALLOWED_PASSWORD_RE.test(value)) return '包含非法字符，仅支持字母、数字及 !@#$%^&*._-'
  if (value.length < MIN_PASSWORD_LENGTH) return `密码至少 ${MIN_PASSWORD_LENGTH} 个字符`
  if (value.length > MAX_PASSWORD_LENGTH) return `密码不能超过 ${MAX_PASSWORD_LENGTH} 个字符`
  if (!hasRequiredCharacterTypes(value)) return '密码需包含大小写字母和数字'
  return ''
}

const livePasswordFeedback = computed<{ tone: 'muted' | 'danger' | 'success'; text: string } | null>(() => {
  if (errors.password) return { tone: 'danger', text: errors.password }
  const val = password.value
  if (!val) return null
  if (!ALLOWED_PASSWORD_RE.test(val)) {
    return { tone: 'danger', text: '包含非法字符，仅支持字母、数字及 !@#$%^&*._-' }
  }
  if (val.length < MIN_PASSWORD_LENGTH) {
    return {
      tone: passwordTouched.value ? 'danger' : 'muted',
      text: `密码至少 ${MIN_PASSWORD_LENGTH} 个字符`,
    }
  }
  if (val.length > MAX_PASSWORD_LENGTH) {
    return { tone: 'danger', text: `密码不能超过 ${MAX_PASSWORD_LENGTH} 个字符` }
  }
  if (!hasRequiredCharacterTypes(val)) {
    return {
      tone: passwordTouched.value ? 'danger' : 'muted',
      text: '密码需包含大小写字母和数字',
    }
  }
  return { tone: 'success', text: '密码格式符合要求' }
})

const liveConfirmFeedback = computed<{ tone: 'danger' | 'success'; text: string } | null>(() => {
  if (errors.confirmPassword) return { tone: 'danger', text: errors.confirmPassword }
  if (!confirmPassword.value) return null
  if (confirmPassword.value !== password.value) {
    return { tone: 'danger', text: '两次输入的密码不一致' }
  }
  if (!passwordError(password.value)) {
    return { tone: 'success', text: '两次密码输入一致' }
  }
  return null
})

function onPasswordInput() {
  errors.password = ''
  if (confirmTouched.value) errors.confirmPassword = ''
}

function onPasswordBlur() {
  if (password.value) {
    passwordTouched.value = true
    errors.password = passwordError(password.value)
  }
}

function onConfirmBlur() {
  if (confirmPassword.value) {
    confirmTouched.value = true
    if (confirmPassword.value !== password.value) {
      errors.confirmPassword = '两次输入的密码不一致。'
    }
  }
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
          placeholder="name@example.com"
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
          placeholder="请输入密码"
          required
          :aria-invalid="Boolean(errors.password)"
          :aria-describedby="livePasswordFeedback ? 'register-password-feedback' : undefined"
          @input="onPasswordInput"
          @blur="onPasswordBlur"
        />
        <p
          v-if="livePasswordFeedback"
          id="register-password-feedback"
          :class="[
            'password-feedback',
            `password-feedback--${livePasswordFeedback.tone}`,
            livePasswordFeedback.tone === 'danger' ? 'field-error' : '',
          ]"
          aria-live="polite"
        >
          {{ livePasswordFeedback.text }}
        </p>
      </div>

      <div class="field">
        <label for="register-confirm-password">确认密码</label>
        <input
          id="register-confirm-password"
          v-model="confirmPassword"
          name="confirmPassword"
          type="password"
          autocomplete="new-password"
          placeholder="请再次输入密码"
          required
          :aria-invalid="Boolean(errors.confirmPassword)"
          :aria-describedby="liveConfirmFeedback ? 'register-confirm-feedback' : undefined"
          @input="errors.confirmPassword = ''"
          @blur="onConfirmBlur"
        />
        <p
          v-if="liveConfirmFeedback"
          id="register-confirm-feedback"
          :class="[
            'password-feedback',
            `password-feedback--${liveConfirmFeedback.tone}`,
            liveConfirmFeedback.tone === 'danger' ? 'field-error' : '',
          ]"
          aria-live="polite"
        >
          {{ liveConfirmFeedback.text }}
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
.password-feedback {
  margin: 0;
  font-size: 0.8125rem;
  font-weight: var(--weight-medium);
  line-height: 1.4;
}
.password-feedback--muted { color: var(--color-ink-500); }
.password-feedback--danger { color: var(--color-danger-text); }
.password-feedback--success { color: var(--color-success-text); }
</style>
