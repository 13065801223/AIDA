import { fileURLToPath, URL } from 'node:url'
import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'

/**
 * 开发期代理目标来自 frontend/.env.development 的 VITE_DEV_PROXY_TARGET，
 * 源码里不写任何后端地址（SPEC §10 零硬编码）。
 * 生产构建后由 Spring Boot 托管静态资源，同源请求，不需要代理。
 */
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '')
  const proxyTarget = env.VITE_DEV_PROXY_TARGET

  return {
    plugins: [vue()],
    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url)),
      },
    },
    server: {
      host: env.VITE_DEV_HOST || undefined,
      port: env.VITE_DEV_PORT ? Number(env.VITE_DEV_PORT) : 5173,
      strictPort: true,
      proxy: proxyTarget
        ? {
            '/api': {
              target: proxyTarget,
              changeOrigin: true,
              // SSE 必须关掉代理缓冲，否则逐字输出会被攒成一次性返回
              configure: (proxy) => {
                proxy.on('proxyRes', (proxyRes) => {
                  if (proxyRes.headers['content-type']?.includes('text/event-stream')) {
                    proxyRes.headers['cache-control'] = 'no-cache, no-transform'
                  }
                })
              },
            },
          }
        : undefined,
    },
    build: {
      outDir: 'dist',
      sourcemap: mode !== 'production',
    },
  }
})
