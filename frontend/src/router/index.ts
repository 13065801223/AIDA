import { createRouter, createWebHashHistory } from 'vue-router'
import { hasToken } from '@/auth/token'

/**
 * 用 hash 模式：桌面版由 Spring Boot 托管静态资源，hash 路由不需要服务端 fallback 配置；
 * server 版即使换了 Nginx 也不会因为刷新 404。
 */
export const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/', redirect: '/chat' },
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { public: true },
    },
    { path: '/chat', name: 'chat', component: () => import('@/views/ChatView.vue') },
    { path: '/knowledge', name: 'knowledge', component: () => import('@/views/KnowledgeView.vue') },
    { path: '/schedules', name: 'schedules', component: () => import('@/views/ScheduleView.vue') },
    { path: '/channels', name: 'channels', component: () => import('@/views/ChannelView.vue') },
    { path: '/permissions', name: 'permissions', component: () => import('@/views/PermissionView.vue') },
    { path: '/mcp', name: 'mcp', component: () => import('@/views/McpView.vue') },
    { path: '/skills', name: 'skills', component: () => import('@/views/SkillView.vue') },
    { path: '/settings', name: 'settings', component: () => import('@/views/SettingsView.vue') },
    // M0 的回显页保留：链路自检时还能用，不删已验收的能力
    { path: '/echo', name: 'echo', component: () => import('@/views/EchoView.vue') },
  ],
})

router.beforeEach((to) => {
  if (to.meta.public) {
    return true
  }
  if (!hasToken()) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  return true
})
