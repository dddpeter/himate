import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

// 单测专用配置（2026-12-23）：与 vite.config.ts 分离——测试不需要 dev 代理与静态拷贝；
// jsdom 提供组件挂载环境。运行：npm test（vitest run，不进 watch）。
export default defineConfig({
  plugins: [react()],
  test: {
    environment: 'jsdom',
    globals: false,
  },
})
