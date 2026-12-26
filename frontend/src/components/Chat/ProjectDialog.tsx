import { useEffect, useRef, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import { setProjectTrusted, type ProjectDto } from '../../api/client'
import DirectoryPickerDialog from './DirectoryPickerDialog'
import { Icon } from './Sidebar'
import './ProjectDialog.scss';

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
 * 项目创建/编辑对话框：名称 + 工作目录清单（可多个，选择器浏览或手填）+ 环境变量覆盖（高级项）。
 *
 * <p>所有目录自动进入本地命令/文件工具的允许目录；第一个目录为主目录（项目下会话的默认工作目录）；
 * env 为该项目下 shell 执行的环境变量覆盖（显式配置，优先于自动合并的用户环境）。
 */
export default function ProjectDialog({ open, project, onClose }: Props) {
  const createProject = useChatStore((s) => s.createProject)
  const editProject = useChatStore((s) => s.editProject)

  const [name, setName] = useState('')
  const [dirs, setDirs] = useState<string[]>([])
  const [dirInput, setDirInput] = useState('')
  const [pickerOpen, setPickerOpen] = useState(false)
  const [envRows, setEnvRows] = useState<EnvRow[]>([])
  const [advanced, setAdvanced] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  /** 仓库信任门：编辑模式从 project 读初值，保存时与 name/dirs 一起落 */
  const [trusted, setTrusted] = useState(true)

  // 同 DirectoryPickerDialog：onClose/pickerOpen 身份不稳定（内联箭头 + 状态），
  // 进依赖会让父组件每次重渲染都重跑本 effect，把用户正在编辑的表单打回初始值。
  const onCloseRef = useRef(onClose)
  useEffect(() => {
    onCloseRef.current = onClose
  })
  const pickerOpenRef = useRef(pickerOpen)
  useEffect(() => {
    pickerOpenRef.current = pickerOpen
  })

  useEffect(() => {
    if (!open) return
    setName(project?.name ?? '')
    setDirs(project?.dirs ?? [])
    setDirInput('')
    setEnvRows(Object.entries(project?.env ?? {}).map(([key, value]) => ({ key, value })))
    setAdvanced(!!project && Object.keys(project.env ?? {}).length > 0)
    setTrusted(project?.trusted !== false)
    setError(null)
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !pickerOpenRef.current) onCloseRef.current()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, project])

  if (!open) return null

  const addDir = (path: string) => {
    const trimmed = path.trim()
    if (!trimmed) return
    setDirs((prev) => (prev.includes(trimmed) ? prev : [...prev, trimmed]))
    setDirInput('')
  }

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
          dirs: dirs.length ? dirs : null,
          env,
        })
        // 信任门独立端点（不改项目主体结构）；仅在切换时才发请求
        if (trusted !== (project.trusted !== false)) {
          await setProjectTrusted(project.id, trusted)
        }
      } else {
        await createProject(trimmed, dirs.length ? dirs : undefined,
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
    <div className="project-dialog__overlay">
      <div className="project-dialog" role="dialog" aria-modal="true" aria-label={project ? '编辑项目' : '新建项目'}>
        <div className="project-dialog__head">
          <span className="project-dialog__title">{project ? '编辑项目' : '新建项目'}</span>
          <button type="button" className="project-dialog__close" onClick={onClose} aria-label="关闭"><Icon.X /></button>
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

        <div className="project-dialog__field">
          <span>工作目录（可多个，可选）</span>
          {dirs.map((dir) => (
            <div key={dir} className="project-dialog__dir-row">
              <code className="project-dialog__dir-path" data-tip={dir}>{dir}</code>
              {dirs[0] === dir && <em className="project-dialog__dir-primary">主目录</em>}
              <button
                type="button"
                className="project-dialog__dir-del"
                onClick={() => setDirs(dirs.filter((d) => d !== dir))}
                aria-label={`移除 ${dir}`}
              ><Icon.X /></button>
            </div>
          ))}
          <div className="project-dialog__dir-add">
            <input
              value={dirInput}
              placeholder="粘贴绝对路径，或点右侧按钮浏览选择"
              onChange={(e) => setDirInput(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                  e.preventDefault()
                  addDir(dirInput)
                }
              }}
            />
            <button
              type="button"
              className="project-dialog__btn project-dialog__btn--browse"
              onClick={() => setPickerOpen(true)}
            >
              浏览…
            </button>
            <button
              type="button"
              className="project-dialog__btn"
              disabled={!dirInput.trim()}
              onClick={() => addDir(dirInput)}
            >
              添加
            </button>
          </div>
          <em>目录必须已存在；所有目录自动进入本地工具的允许目录，第一个为主目录（默认工作目录）。</em>
        </div>

        {project && (
          <label className="project-dialog__field project-dialog__trust">
            <span>信任此仓库</span>
            <input
              type="checkbox"
              checked={trusted}
              onChange={(e) => setTrusted(e.target.checked)}
            />
            <em>
              {trusted
                ? '已信任：AGENTS.md 等约定文件、项目记忆与教训照常注入对话上下文。'
                : '已收紧：约定文件（README 除外）、项目记忆与教训不再注入，README 仅作参考；下一条消息起生效。'}
            </em>
          </label>
        )}

        <button type="button" className="project-dialog__advanced-toggle" onClick={() => setAdvanced((v) => !v)}>
          {advanced ? <Icon.ChevronDown /> : <Icon.ChevronRight />} 环境变量覆盖（高级）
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
                ><Icon.X /></button>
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

      <DirectoryPickerDialog
        open={pickerOpen}
        onPick={(path) => {
          addDir(path)
          setPickerOpen(false)
        }}
        onClose={() => setPickerOpen(false)}
      />
    </div>
  )
}
