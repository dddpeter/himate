# 前端测试基建补齐计划（评审 P3-3 待办）

> **状态：** 待排期。本文档记录 2026-12-11 代码评审提出的「前端零测试覆盖」缺口与补齐路径。
> **背景：** 后端有 888 例 JUnit 单测（`devtest.sh` 按 diff 推导），前端 `frontend/src` 下 42 个组件 + 5 个 store + 6 个 utils 全部无自动化测试，`package.json` 只有 `dev/build/preview` 三个脚本。

## 为什么这条缺口优先级低于 P0/P1

前端交互的兜底是**桌面端真机安装实测**（AGENTS.md 已列为桌面壳改动的唯一验收方式），加上 CI 跑 `npm run build` 能挡住类型与构建层面的破坏。但纯逻辑层（SVG 消毒、思考块切分、工具摘要、压缩裁剪、侧栏会话分组）没有这种兜底——改坏了要等用户碰到才发现。属于「迟早要补」，不是「现在会炸」。

## 选型

| 项 | 选择 | 理由 |
|---|---|---|
| 测试运行器 | vitest | 与 vite 共用配置，零额外 transform；jest 需要 babel/ts-jest 二次配置 |
| DOM 环境 | jsdom + @testing-library/react | React 组件交互测试的事实标准 |
| 用户交互 | @testing-library/user-event | 模拟真实事件序列（focus/blur/keydown），比 fireEvent 更贴近真实 |
| 断言 | vitest 内置 expect | 不引 jest 的 expect 包 |
| 脚本 | `npm run test` / `npm run test:watch` | 与后端 `mvn test` 命名对齐 |

依赖清单（新增 4 个 devDependencies）：`vitest` `jsdom` `@testing-library/react` `@testing-library/user-event`。
另需在 `vite.config.ts` 增加 `test: { environment: 'jsdom', setupFiles: './src/test/setup.ts' }`，并在 `tsconfig` 里把 `src/test/**` 纳入类型检查。

**前置约束：** `frontend/package.json` 与 `vite.config.ts` 是并行开发热点文件，动手前先 `git status` 确认没有别人的在途改动；本仓库常有多个 AI 会话并行开发，不要覆盖他人未提交的配置。

## 批次安排（按「价值 ÷ 成本」排序）

### 批 1：纯函数模块（成本最低，安全收益最高）

无需 DOM、无需 mock，直接 import 断言。目标文件：

- `frontend/src/utils/svgSanitize.ts` — **安全关键**：SVG 消毒，绕过了就是 XSS。必须覆盖 script/onload/外链 href 等注入向量
- `frontend/src/utils/splitThink.ts` — 思考块切分，边界错位会让前端把思考内容当正文显示
- `frontend/src/utils/compaction.ts` — 上下文裁剪，预算算错会丢关键信息
- `frontend/src/utils/toolSummary.ts` — 工具调用摘要文案，影响前端展示正确性
- `frontend/src/utils/tooltip.ts` — tooltip 文案拼装

### 批 2：store 纯逻辑（需先抽纯函数）

`frontend/src/stores/chatStore.ts` 里混着状态与持久化（localStorage），直接测需要大量 mock。**先抽纯函数再测**，不要为了测试去 mock 整条 store：

- 会话排序规则（置顶/最近活跃/按时间）
- 「更早会话」折叠分组（`RECENT_VISIBLE = 5` 的分组逻辑，当前在 `Sidebar.tsx` 里）
- 搜索过滤（`matchesQuery`）
- 归档/未归档的集合划分

### 批 3：组件交互（成本最高，收益最低）

`frontend/src/components/Chat/Sidebar.tsx` 是交互密度最高的文件，覆盖点：

- 归档去两段式：点 ⋯ → 点「归档会话」→ 会话立即进归档区；生成中/流式会话的菜单项为 disabled
- 菜单锚点：滚动列表时菜单关闭（P2 修复引入的行为，防菜单悬空）
- 行内重命名：Enter 提交 / Esc 取消 / 失焦提交
- 项目归档：点一次直接归档，其下会话入口隐藏，可恢复

组件测试需 mock `useChatStore` / `useUiStore` 与 `api/client`，成本明显高于前两批，建议在前两批跑顺、CI 绿灯后再启动。

## 验收标准

1. `cd frontend && npm run test` 全绿，可离线重复运行（不依赖真实后端）
2. `npm run build` 仍通过（tsc 类型检查须包含测试文件）
3. CI 增加一步 `npm run test`（与现有 `npm run build` 并列）
4. 批 1 的 `svgSanitize` 用例必须包含至少一个真实 XSS payload 回归样本

## 风险

| 风险 | 应对 |
|---|---|
| CI 时长增加 | 批 1/2 单测耗时应在秒级；组件测试（批 3）若拖慢 CI，拆到独立 job |
| 测试与实现耦合过紧 | 批 1/2 只测纯函数契约，不测内部实现；组件测试避免断言 DOM 结构细节 |
| 并行开发覆盖 package.json | 动手前 `git status` 确认归属，按主题单独提交 |

## 相关记录

- 评审原文：`docs/reviews/` 下 2026-12-11 侧栏归档改动评审（结论：整体质量良好，无 P0/P1，1 个 P2 + 3 个 P3）
- P2（菜单滚动悬空）与 P3-1/P3-2 已于 2026-12-11 当场修复，本文档只承接 P3-3
