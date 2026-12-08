<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { exchangeAgentSession } from '../api/agent'
import { ApiError, errorMessage, refreshAccessToken } from '../api/client'
import IconGlyph from '../components/IconGlyph.vue'
import { useAuth } from '../stores/auth'

const props = withDefaults(
  defineProps<{
    redirectToAssistant?: (url: string) => void
  }>(),
  {
    redirectToAssistant: (url: string) => {
      window.location.replace(url)
    },
  },
)

const router = useRouter()
const auth = useAuth()
const loading = ref(true)
const errorText = ref('')

async function bridgeToAssistant() {
  loading.value = true
  errorText.value = ''

  await auth.bootstrap()
  if (!auth.user || !auth.accessToken) {
    await router.replace({ path: '/login', query: { redirect: '/assistant-entry' } })
    return
  }

  try {
    await exchangeAgentSession(auth.accessToken)
    props.redirectToAssistant('/assistant/?from=entry')
    return
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      const refreshed = await refreshAccessToken().catch(() => false)
      if (refreshed && auth.accessToken) {
        try {
          await exchangeAgentSession(auth.accessToken)
          props.redirectToAssistant('/assistant/?from=entry')
          return
        } catch (retryError) {
          if (retryError instanceof ApiError && retryError.status === 401) {
            await router.replace({ path: '/login', query: { redirect: '/assistant-entry' } })
            return
          }
          errorText.value = errorMessage(retryError, 'AI 助手服务暂时不可用，请稍后重试。')
          loading.value = false
          return
        }
      }
      await router.replace({ path: '/login', query: { redirect: '/assistant-entry' } })
      return
    }
    errorText.value = errorMessage(error, 'AI 助手暂时不可用，请稍后重试。')
    loading.value = false
  }
}

onMounted(() => {
  void bridgeToAssistant()
})
</script>

<template>
  <section class="assistant-entry" aria-live="polite" :aria-busy="loading">
    <div class="assistant-entry__card">
      <div class="assistant-entry__badge">
        <IconGlyph name="sparkles" :size="16" />
        <span>LocalHub AI 助手</span>
      </div>

      <template v-if="loading">
        <div class="assistant-entry__spinner" aria-hidden="true" />
        <h1>正在进入 AI 活动助手…</h1>
        <p>正在同步你的 LocalHub 登录状态，无需重复输入密码。</p>
      </template>

      <template v-else>
        <h1>暂时无法进入 AI 活动助手</h1>
        <p class="notice notice--danger" role="alert">{{ errorText }}</p>
        <div class="assistant-entry__actions">
          <button class="btn btn--primary" type="button" @click="bridgeToAssistant">重试进入</button>
          <RouterLink class="btn btn--secondary" to="/">返回首页</RouterLink>
        </div>
      </template>
    </div>
  </section>
</template>

<style scoped>
.assistant-entry {
  display: grid;
  place-items: center;
  min-height: calc(100dvh - 140px);
  padding: var(--space-8) var(--space-4);
}

.assistant-entry__card {
  width: min(100%, 460px);
  display: grid;
  justify-items: center;
  gap: var(--space-4);
  padding: var(--space-8);
  text-align: center;
  background: var(--color-surface-card);
  border: 1px solid var(--color-border-subtle);
  border-radius: var(--radius-card-lg);
  box-shadow: var(--shadow-card);
}

.assistant-entry__badge {
  display: inline-flex;
  align-items: center;
  gap: 0.4rem;
  padding: 0.3rem 0.75rem;
  border-radius: var(--radius-pill);
  background: var(--color-pill-peach-bg);
  color: var(--color-cta-bg);
  font-size: var(--text-xs);
  font-weight: var(--weight-bold);
}

.assistant-entry__spinner {
  width: 34px;
  height: 34px;
  border: 3px solid var(--color-border-subtle);
  border-top-color: var(--color-cta-bg);
  border-radius: var(--radius-pill);
  animation: entry-spin 0.8s linear infinite;
}

@keyframes entry-spin {
  to {
    transform: rotate(360deg);
  }
}

.assistant-entry__card h1 {
  margin: 0;
  font-size: var(--text-xl);
  color: var(--color-ink-900);
}

.assistant-entry__card p {
  margin: 0;
  color: var(--color-ink-500);
  font-size: var(--text-sm);
}

.assistant-entry__actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: var(--space-3);
  margin-top: var(--space-2);
}
</style>
