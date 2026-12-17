import { create } from 'zustand'
import { fetchPromptTemplates, savePromptTemplates } from '../api/client'
import { mergeTemplates, overriddenIds, type PromptTemplate, type StoredPromptTemplate } from '../templates/builtinTemplates'

/**
 * 提示词模板库状态：服务端只存用户增量（自定义/内置覆盖/隐藏标记），
 * 本 store 持有增量原文并按需派生合并后的完整模板列表。
 *
 * <p>保存为全量 PUT（无合并语义），保存中置 saving 由 UI 禁写入口来串行化，
 * 防止两次并发保存互相覆盖（与 picoclaw persist 同语义）。
 */
interface PromptTemplateState {
  /** 服务端用户增量原文 */
  stored: StoredPromptTemplate[]
  /** 首次加载中（空状态卡片等待合并结果） */
  loading: boolean
  /** 写操作进行中（期间禁用写入口） */
  saving: boolean
  /** 加载失败提示（服务端不可达时按内置默认展示） */
  loadError: string | null
  /** 保存失败提示 */
  saveError: string | null
  /** 模板选择弹窗开合（空状态「查看全部」与输入框工具栏按钮共用） */
  pickerOpen: boolean
  /** 编辑弹窗目标；null=关闭。id 为空串表示新建 */
  editing: PromptTemplate | null
  /** 拉取用户增量并合并（应用启动/组件首次挂载调用一次） */
  load: () => Promise<void>
  /** 全量覆盖保存用户增量；成功后以服务端规范化结果为准 */
  save: (next: StoredPromptTemplate[]) => Promise<boolean>
  /** 新建或覆盖保存一条模板（内置/自定义通用，按 id 匹配） */
  upsert: (tpl: PromptTemplate) => Promise<boolean>
  /** 删除：内置模板写入隐藏标记（移出模板库），自定义直接移除 */
  remove: (tpl: PromptTemplate) => Promise<boolean>
  /** 恢复被覆盖内置模板的默认文案（只移除覆盖条目，隐藏标记保留） */
  restoreOverride: (tpl: PromptTemplate) => Promise<boolean>
  /** 清空全部用户增量，回到内置默认 */
  resetToDefaults: () => Promise<boolean>
  openPicker: () => void
  closePicker: () => void
  /** 打开编辑弹窗；不传参数 = 新建 */
  openEdit: (tpl?: PromptTemplate) => void
  closeEdit: () => void
}

export const usePromptTemplateStore = create<PromptTemplateState>((set, get) => ({
  stored: [],
  loading: true,
  saving: false,
  loadError: null,
  saveError: null,
  pickerOpen: false,
  editing: null,

  load: async () => {
    try {
      const stored = await fetchPromptTemplates()
      set({ stored, loading: false, loadError: null })
    } catch (e) {
      set({
        loading: false,
        loadError: e instanceof Error ? e.message : '模板加载失败，当前展示内置默认',
      })
    }
  },

  save: async (next) => {
    // 写操作串行化：在途时拒绝新写入（UI 同时禁写入口，此处兜底程序化快速双击）
    if (get().saving) {
      set({ saveError: '正在保存，请稍候再试' })
      return false
    }
    const prev = get().stored
    set({ saving: true, saveError: null, stored: next }) // 乐观更新，失败回滚
    const result = await savePromptTemplates(next)
    if (result.ok) {
      set({ saving: false, stored: result.templates ?? next })
      return true
    }
    set({ saving: false, stored: prev, saveError: result.error || '模板保存失败，请重试' })
    return false
  },

  upsert: async (tpl) => {
    const entry: StoredPromptTemplate = { id: tpl.id, icon: tpl.icon, title: tpl.title, desc: tpl.desc, prompt: tpl.prompt }
    const stored = get().stored
    const idx = stored.findIndex((s) => s.id === tpl.id && !s.hidden)
    const next = [...stored]
    if (idx >= 0) {
      next[idx] = entry
    } else {
      next.push(entry)
    }
    return get().save(next)
  },

  remove: async (tpl) => {
    const stored = get().stored
    // 内置模板不能真删（定义在前端代码里），以隐藏标记移出模板库
    const next = tpl.builtin
      ? [...stored.filter((s) => s.id !== tpl.id), { id: tpl.id, hidden: true }]
      : stored.filter((s) => s.id !== tpl.id)
    return get().save(next)
  },

  restoreOverride: async (tpl) => {
    // 只移除覆盖条目本身；hidden 标记保留（被移出的模板不因此回来）
    const next = get().stored.filter((s) => s.id !== tpl.id || s.hidden)
    return get().save(next)
  },

  resetToDefaults: async () => {
    const ok = await get().save([])
    if (ok) set({ pickerOpen: false })
    return ok
  },

  openPicker: () => set({ pickerOpen: true }),
  closePicker: () => set({ pickerOpen: false }),
  openEdit: (tpl) => set({ editing: tpl ?? { id: '', icon: 'pin', title: '', desc: '', prompt: '' } }),
  closeEdit: () => set({ editing: null, saveError: null }),
}))

// ==================== 派生（selector hook，随增量变化重渲染） ====================

/** 派生结果引用稳定缓存：zustand v5 选择器必须返回稳定引用（getSnapshot 缓存要求），
 *  而 merge/override 每次都构造新数组/新 Set，直接放进选择器会无限重渲染。
 *  以 stored 数组引用为缓存键——它只在 load/save 时被 set() 整体替换，天然是失效信号。 */
let mergedCache: { input: StoredPromptTemplate[]; result: PromptTemplate[] } | null = null
let overriddenCache: { input: StoredPromptTemplate[]; result: Set<string> } | null = null

function mergedTemplatesOf(stored: StoredPromptTemplate[]): PromptTemplate[] {
  if (mergedCache?.input !== stored) mergedCache = { input: stored, result: mergeTemplates(stored) }
  return mergedCache.result
}

function overriddenIdsOf(stored: StoredPromptTemplate[]): Set<string> {
  if (overriddenCache?.input !== stored) overriddenCache = { input: stored, result: overriddenIds(stored) }
  return overriddenCache.result
}

/** 当前生效的完整模板列表（自定义在前，内置随后）。 */
export function useTemplates(): PromptTemplate[] {
  return usePromptTemplateStore((s) => mergedTemplatesOf(s.stored))
}

/** 被覆盖过的内置模板 id 集合（编辑弹窗「恢复默认」按钮依据）。 */
export function useOverriddenIds(): Set<string> {
  return usePromptTemplateStore((s) => overriddenIdsOf(s.stored))
}

/** 生成随机模板 id（自定义模板新建用）。 */
export function randomTemplateId(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) {
    return crypto.randomUUID()
  }
  return `tpl-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

/** 应用启动时拉取模板增量（main.tsx 调用；失败静默降级为内置默认）。 */
export function initPromptTemplates(): void {
  void usePromptTemplateStore.getState().load()
}
