import { useEffect } from 'react'
import AuthGate from './components/Auth/AuthGate'
import ChatWindow from './components/Chat/ChatWindow'
import { fontFamilyStack, useUiStore } from './stores/uiStore'

export default function App() {
  // 界面字号/字体族（设置 → 界面）：写根节点 CSS 变量，index.css body 消费，全局即时生效
  const uiFontSize = useUiStore((s) => s.uiFontSize)
  const uiFontFamily = useUiStore((s) => s.uiFontFamily)
  useEffect(() => {
    const root = document.documentElement
    root.style.setProperty('--ui-font-size', `${uiFontSize}px`)
    root.style.setProperty('--ui-font-family', fontFamilyStack(uiFontFamily))
  }, [uiFontSize, uiFontFamily])

  return (
    <AuthGate>
      <ChatWindow />
    </AuthGate>
  )
}
