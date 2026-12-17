import { useEffect, useState } from 'react'
import { fetchRuntimeInfo } from '../../api/client'
import type { RuntimeInfo } from '../../types'
import { Icon } from './Sidebar'
import './AboutDialog.scss';

interface Props {
  open: boolean
  onClose: () => void
}

/** 运行时长：n 天 / n 小时 / n 分 / n 秒 */
function formatUptime(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds <= 0) return '刚刚启动'
  const d = Math.floor(seconds / 86400)
  const h = Math.floor((seconds % 86400) / 3600)
  const m = Math.floor((seconds % 3600) / 60)
  if (d > 0) return `${d} 天 ${h} 小时`
  if (h > 0) return `${h} 小时 ${m} 分`
  if (m > 0) return `${m} 分`
  return `${seconds} 秒`
}

/**
 * 关于 HiMate：版本查看入口（侧边栏底部版本号点开）。
 *
 * <p>版本与构建时间来自后端构建期注入（jar 内 himate-version.properties），
 * 与桌面安装包的 tauri.conf.json 版本同源；源码直跑时为 dev。
 * 打开时才拉 /runtime 完整快照，关闭不占额外请求。
 */
export default function AboutDialog({ open, onClose }: Props) {
  const [info, setInfo] = useState<RuntimeInfo | null>(null)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    if (!open) return
    let alive = true
    setError(null)
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKey)
    void (async () => {
      const data = await fetchRuntimeInfo()
      if (!alive) return
      if (!data) {
        setError('无法连接后端服务，版本信息暂不可用')
        return
      }
      setInfo(data)
    })()
    return () => {
      alive = false
      window.removeEventListener('keydown', onKey)
    }
  }, [open, onClose])

  if (!open) return null

  const app = info?.app
  const version = app?.version ?? '…'

  return (
    <div className="about-dialog__overlay">
      <div className="about-dialog" role="dialog" aria-modal="true" aria-label="关于 HiMate">
        <div className="about-dialog__head">
          <span className="about-dialog__title">关于 {app?.name ?? 'HiMate'}</span>
          <button type="button" className="about-dialog__close" onClick={onClose} aria-label="关闭"><Icon.X /></button>
        </div>

        <div className="about-dialog__hero">
          <img className="about-dialog__logo" src="/logo.svg" alt="HiMate logo" />
          <div className="about-dialog__hero-text">
            <p className="about-dialog__app-name">{app?.name ?? 'HiMate'}</p>
            <p className="about-dialog__version">版本 <strong>v{version}</strong></p>
            {app?.buildTime ? (
              <p className="about-dialog__build">构建于 {app.buildTime}</p>
            ) : (
              <p className="about-dialog__build">源码运行（未打包，版本为占位值）</p>
            )}
          </div>
          <span className="about-dialog__license">MIT License</span>
        </div>

        {error && <p className="about-dialog__error">{error}</p>}

        {info && (
          <div className="about-dialog__grid">
            <span className="about-dialog__k">运行端口</span>
            <span className="about-dialog__v">{info.app.port}</span>
            <span className="about-dialog__k">Profile</span>
            <span className="about-dialog__v">{info.app.profile || 'default'}</span>
            <span className="about-dialog__k">进程号</span>
            <span className="about-dialog__v">{info.app.pid}</span>
            <span className="about-dialog__k">已运行</span>
            <span className="about-dialog__v">{formatUptime(info.app.uptimeSeconds)}</span>
            <span className="about-dialog__k">Java</span>
            <span className="about-dialog__v">{info.java.version}{info.java.vendor ? ` · ${info.java.vendor}` : ''}</span>
            <span className="about-dialog__k">JVM</span>
            <span className="about-dialog__v about-dialog__v--path" data-tip={info.java.vmName}>{info.java.vmName} {info.java.vmVersion}</span>
            <span className="about-dialog__k">内存</span>
            <span className="about-dialog__v">{info.java.usedMemoryMb} / {info.java.maxMemoryMb} MB · {info.java.availableProcessors} 核</span>
            <span className="about-dialog__k">系统</span>
            <span className="about-dialog__v">{info.os.name} {info.os.version} {info.os.arch}</span>
            <span className="about-dialog__k">数据库</span>
            <span className="about-dialog__v about-dialog__v--path" data-tip={info.paths.db.path}>{info.paths.db.path || '—'}</span>
            <span className="about-dialog__k">技能</span>
            <span className="about-dialog__v">{info.paths.skills.active} / {info.paths.skills.total} 启用</span>
          </div>
        )}

        <p className="about-dialog__hint">
          桌面安装包与后端为同一构建号（升级后此处版本应等同安装包文件名中的版本）。
          更详细的运行环境见「设置 → 运行环境」。
        </p>
      </div>
    </div>
  )
}