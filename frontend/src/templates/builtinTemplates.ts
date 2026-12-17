/**
 * 内置提示词模板注册表：聊天空状态卡片网格 + 模板选择弹窗的数据源。
 *
 * <p>模板体系移植自 picoclaw（Matt Pocock skills 工作流汉化版），文案保持原文；
 * 另按 HiMate 自身能力（调研/文档/PPT/图片/语音）补充特色模板。
 * 内置模板编译期固定在前端，服务端只存用户增量（自定义/覆盖/隐藏标记），
 * 合并逻辑见 {@link mergeTemplates}。
 */

/** 服务端持久化的单条用户增量（对应后端 StoredTemplate）。 */
export type StoredPromptTemplate = import('../types').StoredPromptTemplate

/** 合并后的运行时模板（卡片/弹窗渲染用）。 */
export interface PromptTemplate {
  id: string
  icon: string
  title: string
  desc: string
  prompt: string
  builtin?: boolean
}

/** 内置模板：26 个来自 picoclaw（编码工作流）+ 5 个 HiMate 特色。 */
export const BUILTIN_TEMPLATES: PromptTemplate[] = [
  // ==================== HiMate 特色 ====================
  {
    id: 'deep-research',
    icon: 'telescope',
    title: '深度调研',
    desc: '多轮联网检索输出结构化报告',
    prompt: '请深度调研以下主题：\n\n<在这里填写调研主题>\n\n要求：\n1. 多轮联网检索，优先一手来源，交叉验证信息\n2. 输出结构化报告：背景、关键发现（分条，每条附来源链接）、数据支撑、结论与建议\n3. 检索结果不足以支撑的部分如实说明，不要拼凑。'
  },
  {
    id: 'ppt-outline',
    icon: 'presentation',
    title: 'PPT 生成',
    desc: '先出大纲确认，再生成完整内容',
    prompt: '请帮我生成一份 PPT：\n\n主题：<在这里填写主题>\n受众与场景：<如部门汇报 / 客户演示>\n\n要求：\n1. 先输出大纲（章节 + 每页要点），等我确认后再生成完整内容\n2. 每页给出标题、要点与配图建议\n3. 语言风格与受众匹配。'
  },
  {
    id: 'image-gen',
    icon: 'image',
    title: '图片生成',
    desc: '按描述生成图片',
    prompt: '请帮我生成一张图片：<在这里填写画面描述>。\n\n补充要求（可选）：风格（如水彩 / 像素 / 写实）、比例（如 16:9）、色调与氛围。'
  },
  {
    id: 'doc-qa',
    icon: 'file-text',
    title: '文档问答',
    desc: '基于上传文档回答问题',
    prompt: '我上传了一份文档，请帮我：<在这里填写需求，如总结要点 / 提取关键数据 / 回答具体问题>。\n\n要求：\n1. 只基于文档内容回答，文档中未提及的明确说明\n2. 引用原文片段作为依据。'
  },
  {
    id: 'speech-synthesis',
    icon: 'volume-2',
    title: '语音合成',
    desc: '把文字转成语音',
    prompt: '请把下面的文字转成语音：\n\n<在这里粘贴要朗读的文字>'
  },

  // ==================== 来自 picoclaw（编码工作流） ====================
  {
    id: 'project-context',
    icon: 'folder',
    title: '项目上下文',
    desc: '把某个项目目录设为本次工作目标',
    prompt: `接下来请以这个项目目录为本次会话的工作目标：\n\n<在这里替换为项目绝对路径，例如 d:/code/my-project>\n\n要求：\n1. 先读取该目录下的 AGENTS.md / README.md / CLAUDE.md，摘要其中的构建、测试、协作约定\n2. 之后所有命令（exec 的 cwd）与文件读写都以该目录为基准\n3. 报告：项目类型、构建 / 测试 / 运行命令、当前 git 分支与工作区状态\n\n先只报告，不要修改任何文件。`
  },
  {
    id: 'repo-init',
    icon: 'wrench',
    title: '仓库初始化',
    desc: '让仓库了解它的构建与约定',
    prompt: '请先扫描这个仓库，建立「其他工作流都能用」的基础上下文，输出一份简明报告：\n\n1. 项目类型、技术栈与目录结构\n2. 构建 / 测试 / 运行 / 格式化的具体命令\n3. 代码约定与命名规范\n4. 任务 / issue 的存放位置与格式\n5. 目前已知的坑或遗留问题\n\n先只报告，不修改任何文件。'
  },
  {
    id: 'skill-nav',
    icon: 'compass',
    title: '技能导航',
    desc: '告诉我该用哪个流程',
    prompt: '我先描述当前要解决的情况，你先判断最适合的工作流（需求澄清 / 拆解计划 / 测试驱动 / 排错 / 架构 / 审查 / 交接等），说明为什么推荐它、会怎么做，等我确认后按它执行。'
  },
  {
    id: 'grill-docs',
    icon: 'flame',
    title: '需求拷问·落档',
    desc: '边盘问需求边记录决策',
    prompt: '动手前，请用拷问的方式向我盘问这个计划（一次一个问题），直到达成共识。同时把过程中的关键术语和已定决策记录下来（例如写入 CONTEXT.md 或 ADR 文件），让后续所有工作都基于同一套「共享语言」。每个问题先给出你的推荐答案。'
  },
  {
    id: 'to-spec',
    icon: 'file-check',
    title: '转规格说明',
    desc: '把讨论结果整理成规格书',
    prompt: '请把我们在对话中已经达成的共识，整理成一份结构化的规格说明书：\n\n1. 背景与目标\n2. 明确的目标与非目标\n3. 用户与使用场景\n4. 边界条件与失败场景\n5. 验收标准（怎样算完成）\n6. 接口 / 数据结构概要\n\n先输出规格让我评审，确认后再继续。'
  },
  {
    id: 'to-tickets',
    icon: 'ticket',
    title: '拆工单',
    desc: '把规格拆成可构建的小任务',
    prompt: '请把这份规格说明拆成一组小工单，供逐个构建：\n\n1. 每个工单足够小、可独立验收\n2. 标注依赖顺序（哪些必须先做）\n3. 每个工单含：做什么、验收标准、涉及文件\n4. 识别出可并行的工单\n\n先输出工单列表，我确认顺序后再执行。'
  },
  {
    id: 'implement',
    icon: 'code',
    title: '规格落地',
    desc: '按规格测试优先实现',
    prompt: '请按这份规格说明实现，测试优先：\n\n1. 先为每个工单写会失败的测试（覆盖正常、边界、错误分支）\n2. 用最小实现让测试通过\n3. 重构并保持测试通过\n4. 逐工单推进，每完成一个简要汇报\n\n最后对照验收标准逐条确认。'
  },
  {
    id: 'code-review',
    icon: 'search-code',
    title: '代码审查',
    desc: '对照规格与标准审查 diff',
    prompt: '请审查最近改动的 diff：\n\n1. 对照规格说明，实现是否完全覆盖、有无偏差\n2. 正确性：边界、空值、并发与时序\n3. 安全：输入校验、注入、敏感信息\n4. 性能与可读性：是否遵循项目约定\n5. 测试：关键路径是否有覆盖\n\n按严重程度分级列出问题，每条给出具体修改建议。'
  },
  {
    id: 'wayfinder',
    icon: 'map',
    title: '大任务地图',
    desc: '把大工程画成决策地图',
    prompt: '这是一个大型任务。请先把它画成一张「决策地图」：\n\n1. 拆出所有需要做出的决策点及其依赖关系\n2. 为每个决策点列出选项、权衡与你的推荐\n3. 标注哪些可以并行推进、哪些必须串行\n4. 输出一份路径规划，我逐项确认后再动手。'
  },
  {
    id: 'prototype',
    icon: 'zap',
    title: '快速原型',
    desc: '用一次性代码验证设计假设',
    prompt: '请针对这个设计问题写一个最小原型来验证假设：\n\n1. 只验证关键假设，不做完整实现\n2. 用最简单的方式（可硬编码、可牺牲边界情况）\n3. 运行并告诉我结论：假设成立吗？有哪些权衡？\n4. 验证完的原型可以删除，或等确认后再正式实现。'
  },
  {
    id: 'evidence-research',
    icon: 'book-open',
    title: '有据调研',
    desc: '读一手来源给出带引用的答案',
    prompt: '请调研这个问题，优先读一手来源（官方文档 / 源码 / 规范）：\n\n1. 给出带来源链接的答案\n2. 明确区分：事实、合理推断、仍不确定\n3. 列出主要选项及其权衡\n4. 避免用二手内容拼凑，找不到就直接说没找到。'
  },
  {
    id: 'arch-checkup',
    icon: 'landmark',
    title: '架构体检',
    desc: '找出值得重构的模块（报告）',
    prompt: '对整个代码库做一次架构体检：\n\n1. 找出「深模块被破坏」的迹象：过长的函数与类、明显的重复、命名混乱、隐藏的耦合\n2. 按严重程度与影响范围分级，输出一份可视化改进报告\n3. 对每一项给出最小可行的重构方案与理由\n4. 先报告再动手，重构前确认范围。'
  },
  {
    id: 'debug-systematic',
    icon: 'bug',
    title: '系统化排错',
    desc: '从可复现的失败开始诊断',
    prompt: '请系统化诊断这个 bug：\n\n1. 先复现，给出可复现的步骤或输入（没有就先造最小复现）\n2. 二分或排除法缩小范围到具体模块\n3. 提出假设，用日志 / 断言 / 最小样例验证，不凭感觉改\n4. 定位根因后解释，再做最小修复\n5. 补回归测试防止复发。'
  },
  {
    id: 'merge-conflicts',
    icon: 'git-merge',
    title: '解决合并冲突',
    desc: '逐个 hunk 完成合并/变基',
    prompt: '请帮我解决这个合并 / 变基冲突：\n\n1. 逐个冲突 hunk 处理，先读懂双方各自的意图\n2. 选择或合并出保留正确语义的代码，不盲目取一边\n3. 处理完运行测试与构建确认没问题\n4. 最后总结每处冲突的取舍原因。'
  },
  {
    id: 'triage',
    icon: 'filter',
    title: '工单分流',
    desc: '把原始 issue 整理成可领取的工作',
    prompt: '请把这些原始 issue / 反馈整理成可执行的工作项：\n\n1. 去重、合并相关的条目\n2. 分类（bug / 功能 / 改进 / 问题）\n3. 按影响与紧急度标优先级\n4. 每个工作项补上：复现信息或期望、验收标准\n\n输出整理后的清单。'
  },
  {
    id: 'setup-wizard',
    icon: 'wand',
    title: '设置向导',
    desc: '生成引导人类完成设置的脚本',
    prompt: '请为一个需要手动操作的设置流程生成一个引导向导（脚本或文档）：\n\n1. 一步步引导，每步说明为什么\n2. 每步带校验，输错给出可操作的提示\n3. 支持撤销 / 回退到上一步\n4. 结束时做一次自检并给出验证方法。'
  },
  {
    id: 'grill-me',
    icon: 'help-circle',
    title: '需求拷问',
    desc: '动手前盘问对齐想法',
    prompt: '开始之前，请不遗余力地盘问我这个想法的每一个方面，直到我们达成共识（一次只问一个问题，每个问题先给推荐答案）：\n\n1. 目标与非目标\n2. 用户与场景\n3. 边界与失败模式\n4. 约束与依赖\n5. 验收标准\n\n达成共识后再给实现计划，等确认再写代码。'
  },
  {
    id: 'handoff',
    icon: 'arrows-left-right',
    title: '交接',
    desc: '把长会话写成交接文档',
    prompt: '请把当前会话整理成一份交接文档，让另一个 agent / 同事能无缝继续：\n\n1. 背景与目标\n2. 已完成的工作与关键决策（附原因）\n3. 未完成项与下一步\n4. 已知风险与待确认问题\n5. 如何验证当前状态（命令等）\n\n输出为结构化文档。'
  },
  {
    id: 'to-questionnaire',
    icon: 'clipboard-list',
    title: '转问卷',
    desc: '把开放问题变成可填问卷',
    prompt: '请把需要别人提供的信息整理成一份可填写的问卷：\n\n1. 每个问题说明背景和用途\n2. 标注必填 / 选填\n3. 给出示例答案降低理解成本\n4. 分组排序，先简单后复杂\n\n输出一份文档，对方可以照着填。'
  },
  {
    id: 'teach-me',
    icon: 'graduation-cap',
    title: '持续学习',
    desc: '跨多次会话循序渐进学习',
    prompt: '请按循序渐进的方式教我：\n\n1. 先定学习路径和目标\n2. 一次只讲一小节，讲完给个小练习\n3. 基于上一节的内容递进，主动提问确认理解\n4. 每节结束总结要点\n\n适合跨多次会话推进。'
  },
  {
    id: 'plain-words',
    icon: 'message-circle',
    title: '说人话',
    desc: '用大白话重讲刚才的解释',
    prompt: '请把刚才的解释用最简单的语言重新讲一遍：\n\n1. 避免术语，必须用时先给一句话定义\n2. 用类比或具体例子说明\n3. 明确指出哪部分仍是猜测 / 不确定\n4. 用最短的话说完核心意思。'
  },
  {
    id: 'docs-for-agents',
    icon: 'pen-line',
    title: '写给 agent 的文档',
    desc: '按 agent 易读的原则写文档',
    prompt: '请按「写给 agent 阅读」的原则写这份文档 / 说明：\n\n1. 目标与使用场景写在最前\n2. 指令具体、可验证，避免歧义和空话\n3. 给正反例帮助理解\n4. 结构化：标题、步骤、清单\n5. 标注哪些是硬性要求、哪些是可选。'
  },
  {
    id: 'deep-module',
    icon: 'layers',
    title: '深模块设计',
    desc: '用深模块原则审查与设计',
    prompt: '请用「深模块」设计原则审查 / 设计：\n\n1. 识别模块对外暴露的接口是否比内部实现更简单\n2. 找出把复杂度泄漏到外部的模块\n3. 给出每个模块的职责边界与改进方案\n4. 平衡内聚与复用，避免过度抽象\n\n输出审查结论与重构建议。'
  },
  {
    id: 'domain-modeling',
    icon: 'book-text',
    title: '领域建模',
    desc: '打磨项目用词并写下来',
    prompt: '请帮我梳理这个项目的领域语言：\n\n1. 找出核心术语及当前叫法\n2. 识别同词异义 / 异词同义造成的混乱\n3. 统一推荐用词，写进术语表\n4. 说明每个术语的边界（不是什么）\n\n输出一份领域术语表。'
  },
  {
    id: 'grilling',
    icon: 'gauge',
    title: '拷问流程',
    desc: '用拷问压测一个计划',
    prompt: '请对下面这个计划做压力测试（拷问）：\n\n1. 逐项检查假设：如果它是错的会怎样？\n2. 找漏洞：边界、失败模式、依赖、时序\n3. 质疑决策：为什么这样？有没有更简单的路？\n4. 每次只提出一个最尖锐的问题，等我回答\n\n直到这个计划经得起推敲。'
  },
  {
    id: 'tdd',
    icon: 'flask-conical',
    title: '测试驱动',
    desc: '红-绿-重构的规则',
    prompt: '请用 TDD（红-绿-重构）完成：\n\n1. 先写会失败的测试，覆盖正常路径、边界与错误分支\n2. 用最小实现让测试通过\n3. 重构并保持测试通过\n\n避免三种反模式：与实现耦合的测试、空洞断言（永远为真）、横向切片（只测表面）。每步汇报并运行测试。'
  },
]

const BUILTIN_IDS = new Set(BUILTIN_TEMPLATES.map((t) => t.id))

/**
 * 把服务端用户增量合并进内置模板：隐藏标记先剔除内置，再按 id 覆盖字段，
 * 自定义模板排最前（与 picoclaw 同语义）。
 */
export function mergeTemplates(stored: StoredPromptTemplate[]): PromptTemplate[] {
  const hidden = new Set<string>()
  const overrides = new Map<string, StoredPromptTemplate>()
  const extras: PromptTemplate[] = []
  for (const s of stored) {
    if (s.hidden) {
      hidden.add(s.id)
      continue
    }
    if (BUILTIN_IDS.has(s.id)) {
      overrides.set(s.id, s)
      continue
    }
    // 完整条目才算自定义模板（与后端 normalize 呼应）
    if (typeof s.title === 'string' && s.title.trim() !== '') {
      extras.push({
        id: s.id,
        icon: s.icon || 'pin',
        title: s.title,
        desc: s.desc || '',
        prompt: s.prompt || '',
      })
    }
  }
  const builtins = BUILTIN_TEMPLATES
    .filter((t) => !hidden.has(t.id))
    .map((t) => {
      const o = overrides.get(t.id)
      return o
        ? { ...t, icon: o.icon || t.icon, title: o.title || t.title, desc: o.desc || t.desc, prompt: o.prompt || t.prompt }
        : t
    })
  return [...extras, ...builtins]
}

/** 被用户覆盖过的内置模板 id 集合（编辑弹窗据此显示「恢复默认」）。 */
export function overriddenIds(stored: StoredPromptTemplate[]): Set<string> {
  const ids = new Set<string>()
  for (const s of stored) {
    if (!s.hidden && BUILTIN_IDS.has(s.id) && (s.title || s.desc || s.prompt || s.icon)) {
      ids.add(s.id)
    }
  }
  return ids
}
