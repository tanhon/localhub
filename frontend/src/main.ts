import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import { useAuth } from './stores/auth'
import './styles/tokens.css'
import './styles/base.css'

void useAuth().bootstrap()
createApp(App).use(router).mount('#app')
