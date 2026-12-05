import { useEffect, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import type { ProjectDto } from '../../api/client'

interface Props {
  open: boolean
  /** 编辑目标；null = 创建模式 */
  project: ProjectDto | null
  onClose: () => void
}

interface EnvRow {
  key: string
  value: string
}

/**
 * 项目创建/编辑对话框：名称 + 工作目录（文本输入，后端校验存在性）+ 环境变量覆盖（高级项）。
 *
 * <p>目录填写后该项目下会话默认以它为工作目录，且目录自动进入本地命令/文件工具的允许目录；
 * env 为该项目下 shell 执行的环境变量覆盖（显式配置，优先于自动合并的用户环境）。
 */
export default function ProjectDialog({ open, project, onClose }: Props) {
  const createProject = useChatStore((s) => s.createProject)
  const editProject = useChatStore((s) => s.editProject)

  const [name, setName] = useState('')
  const [dir, setDir] = useState('')
  const [envRows, setEnvRows] = useState<EnvRow[]>([])
  const [advanced, setAdvanced] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    if (!open) return
    setName(project?.name ?? '')
    setDir(project?.dir ?? '')
    setEnvRows(Object.entries(project?.env ?? {}).map(([key, value]) => ({ key, value })))
    setAdvanced(!!project && Object.keys(project.env ?? {}).length > 0)
    setError(null)
  }, [open, project])

  if (!open) return null

  const save = async () => {
    if (busy) return
    const trimmed = name.trim()
    if (!trimmed) {
      setError('项目名称不能为空')
      return
    }
    const env: Record<string, string> = {}
    for (const row of envRows) {
      const key = row.key.trim()
      if (key) env[key] = row.value
    }
    setBusy(true)
    setError(null)
    try {
      if (project) {
        await editProject(project.id, {
          name: trimmed,
          // 空串 = 清除目录（回纯分组）；非空 = 更新（后端校验存在性）
          dir: dir.trim() === '' ? null : dir.trim(),
          env,
        })
      } else {
        await createProject(trimmed, dir.trim() === '' ? undefined : dir.trim(),
          Object.keys(env).length ? env : undefined)
      }
      onClose()
    } catch (e) {
      setError(e instanceof Error ? e.message : '保存失败')
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="project-dialog__overlay" onMouseDown={(e) => { if (e.target === e.currentTarget) onClose() }}>
      <div className="project-dialog" role="dialog" aria-modal="true" aria-label={project ? '编辑项目' : '新建项目'}>
        <div className="project-dialog__head">
          <span className="project-dialog__title">{project ? '编辑项目' : '新建项目'}</span>
          <button type="button" className="project-dialog__close" onClick={onClose} aria-label="关闭">✕</button>
        </div>

        <label className="project-dialog__field">
          <span>名称</span>
          <input
            autoFocus
            value={name}
            placeholder="例如：himate 后端"
            onChange={(e) => setName(e.target.value)}
            onKeyDown={(e) => { if (e.key === 'Enter' && !e.nativeEvent.isComposing) void save() }}
          />
        </label>

        <label className="project-dialog__field">
          <span>工作目录（可选）</span>
          <input
            value={dir}
            placeholder="绝对路径，例如 D:\work\demo（必须已存在）"
            onChange={(e) => setDir(e.target.value)}
          />
          <em>项目下会话默认以该目录工作，目录自动进入本地工具的允许目录。</em>
        </label>

        <button type="button" className="project-dialog__advanced-toggle" onClick={() => setAdvanced((v) => !v)}>
          {advanced ? '▾' : '▸'} 环境变量覆盖（高级）
        </button>
        {advanced && (
          <div className="project-dialog__env">
            {envRows.map((row, i) => (
              <div key={i} className="project-dialog__env-row">
                <input
                  className="project-dialog__env-key"
                  placeholder="变量名"
                  value={row.key}
                  onChange={(e) => setEnvRows(envRows.map((r, j) => (j === i ? { ...r, key: e.target.value } : r)))}
                />
                <input
                  className="project-dialog__env-value"
                  placeholder="值"
                  value={row.value}
                  onChange={(e) => setEnvRows(envRows.map((r, j) => (j === i ? { ...r, value: e.target.value } : r)))}
                />
                <button
                  type="button"
                  className="project-dialog__env-del"
                  onClick={() => setEnvRows(envRows.filter((_, j) => j !== i))}
                  aria-label="删除变量"
                >✕</button>
              </div>
            ))}
            <button
              type="button"
              className="project-dialog__env-add"
              onClick={() => setEnvRows([...envRows, { key: '', value: '' }])}
            >+ 添加变量</button>
            <em>仅对项目下的会话生效，优先于自动合并的用户环境。</em>
          </div>
        )}

        {error && <p className="project-dialog__error">{error}</p>}

        <div className="project-dialog__actions">
          <button type="button" className="project-dialog__btn" onClick={onClose}>取消</button>
          <button
            type="button"
            className="project-dialog__btn project-dialog__btn--primary"
            disabled={busy}
            onClick={() => void save()}
          >
            {busy ? '保存中…' : '保存'}
          </button>
        </div>
      </div>
    </div>
  )
}
