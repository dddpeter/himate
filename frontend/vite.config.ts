import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// 后端地址：开发时通过 Vite 代理转发，避免浏览器跨域与 SSE 拦截。
// 缺省指向 dev 后端 8080（mvn spring-boot:run）；要看桌面版 sidecar 18089 时
// 设 HIMATE_PROXY_TARGET=http://127.0.0.1:18089（注意：后台任务派生进程会丢 env，需前台启动）。
const backendTarget = process.env.HIMATE_PROXY_TARGET ?? 'http://localhost:18089'
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: backendTarget,
        changeOrigin: true,
      },
      // 本地化的媒体资源（图片/音频），由后端 /files/** 静态映射提供
      '/files': {
        target: backendTarget,
        changeOrigin: true,
      },
    },
  },
})
