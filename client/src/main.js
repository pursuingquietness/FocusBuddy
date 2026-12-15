import { createApp } from 'vue'
import '@fontsource-variable/inter'
import './styles/base.css'
import './styles/focusbuddy.css'
import './styles/focusbuddy-pages.css'
import './styles/focusbuddy-auth.css'
import './styles/home.css'
import App from './App.vue'
import router from './router'

createApp(App).use(router).mount('#app')
