import AuthGate from './components/Auth/AuthGate'
import ChatWindow from './components/Chat/ChatWindow'

export default function App() {
  return (
    <AuthGate>
      <ChatWindow />
    </AuthGate>
  )
}
