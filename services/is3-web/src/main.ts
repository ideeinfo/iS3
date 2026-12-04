import ElementPlus from 'element-plus'
import { createPinia } from 'pinia'
import { createApp } from 'vue'
import App from './App.vue'
import { router } from './router/routes'
import 'element-plus/dist/index.css'
import 'element-plus/theme-chalk/dark/css-vars.css'
import './styles/theme-tokens.css'
import './styles/tokens.css'
import './styles/element-overrides.css'
import './styles/workbench-page.css'

createApp(App).use(createPinia()).use(ElementPlus).use(router).mount('#app')
