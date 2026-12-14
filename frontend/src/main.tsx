import React from 'react'
import ReactDOM from 'react-dom/client'
import App from './App'
import { initTheme } from './stores/themeStore'
import { initPromptTemplates } from './stores/promptTemplateStore'
import 'normalize.css';
import './index.scss';
import { initGlobalTooltip } from './utils/tooltip'

// render 前同步应用主题（读 localStorage / 系统深浅色 → <html data-theme>），防首帧闪烁
initTheme()
// 提示词模板用户增量预取（异步，失败降级内置默认，不阻塞渲染）
initPromptTemplates()
// 全局快速 tooltip（data-tip 属性驱动，替代原生 title 的约 1s 延迟）
initGlobalTooltip()

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <App />
  </React.StrictMode>,
)
