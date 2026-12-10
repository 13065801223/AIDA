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
    // M5-P3：记忆与上下文（记忆 / 压缩记录 / 任务卡）
    { path: '/memory', name: 'memory', component: () => import('@/views/MemoryView.vue') },
    // M5-P3：账号与权限（仅 server 多用户的 ADMIN；普通用户没有 user:read，接口会 403）
    {
      path: '/users',
      name: 'users',
      component: () => import('@/views/UserView.vue'),
      meta: { adminOnly: true },
    },
    { path: '/settings', name: 'settings', component: () => import('@/views/SettingsView.vue') },
    // M5-P6：授权状态与激活（默认关闭时只显示"未启用"，不影响使用）
    { path: '/license', name: 'license', component: () => import('@/views/LicenseView.vue') },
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
  if (to.meta.adminOnly && readRole() !== 'ADMIN') {
    // 菜单已经藏了，这里挡的是"手打 URL"：普通用户没有 user:read，进去也只会看到一串 403
    return { name: 'chat' }
  }
  return true
})

/** 从本地缓存的登录信息读角色：守卫里不引 store，避免 pinia 初始化顺序的耦合。 */
function readRole(): string {
  try {
    const raw = localStorage.getItem('aida.user')
    return raw ? String(JSON.parse(raw).role || '') : ''
  } catch {
    return ''
  }
}
