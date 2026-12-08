/// <reference types="vitest/config" />
import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig(({ mode }) => {
  const { VITE_AGENT_URL } = loadEnv(mode, process.cwd(), 'VITE_')
  const agentTarget = (VITE_AGENT_URL || 'http://127.0.0.1:8000').replace(/\/+$/, '')

  return {
    plugins: [vue()],
    define: {
      'import.meta.env.VITE_AGENT_URL': JSON.stringify(VITE_AGENT_URL || '/assistant-entry'),
    },
    server: {
      host: '127.0.0.1',
      port: 5173,
      strictPort: true,
      proxy: {
        '^/api/v1(?:/|$)': {
          target: agentTarget,
          changeOrigin: false,
        },
        '^/assistant(?:/|$)': {
          target: agentTarget,
          changeOrigin: false,
        },
        '/api': {
          target: 'http://127.0.0.1:8080',
          changeOrigin: false,
        },
      },
    },
    test: {
      environment: 'jsdom',
      unstubGlobals: true,
    },
  }
})
