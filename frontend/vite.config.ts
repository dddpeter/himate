import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { viteStaticCopy } from 'vite-plugin-static-copy'

// 后端地址：开发时通过 Vite 代理转发，避免浏览器跨域与 SSE 拦截。
// 缺省指向 dev 后端 18089（mvn spring-boot:run）；要看桌面版 sidecar 18089 时
// 设 HIMATE_PROXY_TARGET=http://127.0.0.1:18089（注意：后台任务派生进程会丢 env，需前台启动）。
const backendTarget = process.env.HIMATE_PROXY_TARGET ?? 'http://localhost:18089'
export default defineConfig({
  plugins: [
    react(),
    // pdf.js worker 与 cmaps/standard_fonts 需以独立文件伺服（worker 从模块 URL 加载、
    // cmaps/标准字体按需 fetch），静态拷贝进产物根 /pdf-js/**，桌面壳内嵌 jar 静态路由同样直接伺服
    viteStaticCopy({
      targets: [
        { src: 'node_modules/pdfjs-dist/build/pdf.worker.min.mjs', dest: 'pdf-js' },
        { src: 'node_modules/pdfjs-dist/cmaps/*', dest: 'pdf-js/cmaps' },
        { src: 'node_modules/pdfjs-dist/standard_fonts/*', dest: 'pdf-js/standard_fonts' },
      ],
      flat: false,
    }),
  ],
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
