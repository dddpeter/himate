import { useCallback, useEffect, useState } from 'react'
import './auth.scss';

const TOKEN_KEY = 'himate.auth.token'

export function loadToken(): string | null {
  try {
    return localStorage.getItem(TOKEN_KEY)
  } catch {
    return null
  }
}

export function saveToken(token: string): void {
  try {
    localStorage.setItem(TOKEN_KEY, token)
  } catch { /* 隐私模式等场景静默 */ }
}

export function clearToken(): void {
  try {
    localStorage.removeItem(TOKEN_KEY)
  } catch { /* ignore */ }
}

type AuthPhase =
  | { kind: 'checking' }
  | { kind: 'setup' }
  | { kind: 'login' }
  | { kind: 'ready' }

/**
 * 认证门卫（PLAN-AUTH）：App 最外层守卫。
 *
 * <p>挂载时查 /auth/status 分流：未初始化 → 设置密码；未认证 → 登录；
 * 通过后渲染子组件。client.ts 收到 401 时派发 `himate:unauthorized`
 * 事件（EventSource 式全局通知），此处监听并回到登录态。
 */
export default function AuthGate({ children }: { children: React.ReactNode }) {
  const [phase, setPhase] = useState<AuthPhase>({ kind: 'checking' })
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    let alive = true
    ;(async () => {
      const token = loadToken()
      try {
        const headers: Record<string, string> = {}
        if (token) headers['Authorization'] = `Bearer ${token}`
        const resp = await fetch('/api/v1/himate/auth/status', { headers })
        if (!alive) return
        if (resp.ok) {
          const data = await resp.json()
          setPhase(data.authenticated ? { kind: 'ready' } : data.initialized ? { kind: 'login' } : { kind: 'setup' })
          if (data.authenticated && !token) {
            // 后端判定已认证但本地无 token（异常态），回登录
            setPhase({ kind: 'login' })
          }
        } else if (resp.status === 401) {
          clearToken()
          if (alive) setPhase({ kind: 'login' })
        } else {
          if (alive) setError(`服务状态异常 (${resp.status})`)
        }
      } catch {
        if (alive) setError('无法连接服务')
      }
    })()
    const onUnauthorized = () => {
      clearToken()
      setPhase((p) => (p.kind === 'ready' ? { kind: 'login' } : p))
    }
    window.addEventListener('himate:unauthorized', onUnauthorized)
    return () => {
      alive = false
      window.removeEventListener('himate:unauthorized', onUnauthorized)
    }
  }, [])

  const handleAuthed = useCallback((token: string) => {
    saveToken(token)
    setPhase({ kind: 'ready' })
    setError(null)
  }, [])

  if (phase.kind === 'ready') return <>{children}</>

  // 服务异常/连不上：给出错误与重试入口，不卡死在「连接服务中」（评审 P3-3）
  if (phase.kind === 'checking' && !error) {
    return (
      <div className="auth-screen">
        <div className="auth-card">
          <div className="auth-title">HiMate</div>
          <div className="auth-hint">连接服务中…</div>
        </div>
      </div>
    )
  }

  if (phase.kind === 'checking') {
    return (
      <div className="auth-screen">
        <div className="auth-card">
          <div className="auth-title">HiMate</div>
          <div className="auth-error">{error}</div>
          <button className="auth-button" type="button" onClick={() => window.location.reload()}>
            重试
          </button>
        </div>
      </div>
    )
  }

  return (
    <div className="auth-screen">
      <AuthCard
        mode={phase.kind}
        initialError={error}
        onAuthed={handleAuthed}
      />
    </div>
  )
}

function AuthCard({ mode, initialError, onAuthed }: {
  mode: 'setup' | 'login'
  initialError: string | null
  onAuthed: (token: string) => void
}) {
  const [password, setPassword] = useState('')
  const [confirm, setConfirm] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(initialError)
  // 易用性：非本机访问时 setup 必被后端拒（仅 loopback）——提交前就告知下一步动作
  const remoteSetup = mode === 'setup'
    && !/^(localhost|127\.|::1|\[::1\])/.test(window.location.hostname)

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (busy) return
    if (mode === 'setup' && password !== confirm) {
      setError('两次输入的密码不一致')
      return
    }
    setBusy(true)
    setError(null)
    try {
      const path = mode === 'setup' ? '/auth/setup' : '/auth/login'
      const resp = await fetch(`/api/v1/himate${path}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ password }),
      })
      const data = await resp.json()
      if (data.ok && data.token) {
        onAuthed(data.token)
      } else {
        setError(data.error || '操作失败')
      }
    } catch {
      setError('无法连接服务')
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="auth-card" onSubmit={submit}>
      <div className="auth-title">HiMate</div>
      <div className="auth-hint">
        {remoteSetup
          ? '初始密码设置仅限本机操作，请在服务所在电脑的浏览器打开同一地址（http://localhost:端口）完成设置'
          : mode === 'setup' ? '首次使用，请设置访问密码（至少 8 位）' : '请输入访问密码'}
      </div>
      <input
        className="auth-input"
        type="password"
        placeholder="访问密码"
        value={password}
        autoFocus
        onChange={(e) => setPassword(e.target.value)}
      />
      {mode === 'setup' && (
        <input
          className="auth-input"
          type="password"
          placeholder="再输一次确认"
          value={confirm}
          onChange={(e) => setConfirm(e.target.value)}
        />
      )}
      {error && <div className="auth-error">{error}</div>}
      <button className="auth-button" type="submit" disabled={busy || !password}>
        {busy ? '提交中…' : mode === 'setup' ? '设置密码并进入' : '登录'}
      </button>
    </form>
  )
}
