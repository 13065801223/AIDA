import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'

import App from './App.vue'
import { router } from './router'
import './styles/index.css'
import { useConfigStore } from './stores/config'

async function bootstrap() {
  const app = createApp(App)
  const pinia = createPinia()

  app.use(pinia)
  app.use(ElementPlus, { locale: zhCn })
  app.use(router)

  // 先加载运行期配置再挂载，避免首屏请求打到错误地址
  await useConfigStore(pinia).init()

  app.mount('#app')
}

void bootstrap()
