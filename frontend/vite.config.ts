import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// 后端地址：开发时通过 Vite 代理转发，避免浏览器跨域与 SSE 拦截。
// HIMATE_PROXY_TARGET 可临时指向其他实例（如桌面版 sidecar 的 18089），缺省仍是 dev 后端 8080。
const backendTarget = process.env.HIMATE_PROXY_TARGET ?? 'http://localhost:8080'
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
