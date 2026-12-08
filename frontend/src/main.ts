import '@fontsource-variable/bricolage-grotesque'
import '@fontsource-variable/plus-jakarta-sans'
import '@fontsource-variable/noto-sans-sc'
import '@fontsource-variable/noto-serif-sc'
import '@fontsource-variable/jetbrains-mono'
import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import { useAuth } from './stores/auth'
import './styles/tokens.css'
import './styles/base.css'

void useAuth().bootstrap()

const app = createApp(App).use(router)
void router.isReady().then(() => {
  app.mount('#app')
})
