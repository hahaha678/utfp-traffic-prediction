import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import App from './App.vue'
import router from './router'
import { registerUnauthorizedHandler } from './api/http'
import { useAuthStore } from './stores/auth'
import './style.css'

const app = createApp(App)
const pinia = createPinia()

app.use(pinia)
app.use(router)
app.use(ElementPlus)

const authStore = useAuthStore(pinia)
registerUnauthorizedHandler(async () => {
  authStore.clearAuth()
  if (router.currentRoute.value.path !== '/login') {
    await router.replace('/login')
  }
})

app.mount('#app')
