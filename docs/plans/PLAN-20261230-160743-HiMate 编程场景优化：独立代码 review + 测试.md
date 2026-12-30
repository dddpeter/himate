# HiMate 编程场景优化：独立代码 review + 测试命令防呆

## 目标与验收标准

1. **独立 review 有工具面支撑**：只读/可写子代理能自己跑 gitStatus/gitDiff/gitLog 看 diff，不依赖主 agent 贴 diff 进 prompt
2. **主动 review 成为纪律**：CODING_GUIDE 写明——改完代码收尾时主动派一路只读子代理独立 review 本次 diff（不共享主上下文、眼睛是新的），review 结论回给用户
3. **测试命令防呆**：CODING_GUIDE 验证闭环补 JDK21 前置，堵「手敲 mvn 踩 JDK25/Lombok 坑」

验收：定向单测全绿（ScoutServiceTest/WorkerTierTest 等改动类）；工具面断言覆盖 git 只读三件套且不含 git 写操作。

## 改动清单（按子系统分组）

### 1. 子代理工具面补 git 只读（backend/…/agent/scout/）

- `ScoutService`：新增 `GIT_READONLY_TOOLS = {"gitStatus","gitDiff","gitLog"}`；`@Autowired(required=false)` 注入 GitTools bean（复刻 shellTools 的可选注入模式，防测试构造点被破坏）；只读档与可写档工具面都挂载——从 GitTools bean 按方法名过滤解析，模式复刻现有 `writableShellTools()` 的做法
- `ScoutAssistant.ROLE`：工具清单补「gitStatus / gitDiff / gitLog（只读 git，看改动用）」
- `WorkerAssistant.ROLE`：同上；并在「改完必须自验」条目里点名「自验含独立 review：改完的 diff 让只读档子代理或自查 gitDiff 过一遍」

### 2. review 纪律 + JDK21 防呆（backend/…/service/HiMateAssistant.java）

- CODING_GUIDE 第 4 条（验证闭环）开头补一行：「所有 mvn 命令必须 JDK21 前置：`JAVA_HOME=<jdk21> mvn ...`（系统默认 JDK25 与 Lombok 不兼容，报错弥漫在无关文件）」
- CODING_GUIDE 第 5 条（收尾自证）扩展：改完代码要收尾时，**主动派一路只读子代理（Task/spawnReadonlyAgent，Explore 档）独立 review 本次 diff**——指令里让它先跑 gitDiff/gitStatus 再 readFile 看上下文，输出「问题清单（严重度+文件:行号）+ 放行/需修结论」；发现的问题要么修掉要么向用户说明为什么不修。单文件小改（≤30 行 diff）可豁免，由模型自判

### 3. 测试（backend/src/test/…/agent/scout/）

- `ScoutServiceTest`：`scout工具面不含写工具` 断言更新——含 git 只读三件套、不含 gitStage/gitCommit/gitPush
- `WorkerTierTest` / `ScoutWritableGateTest`：可写档工具面断言同步更新
- GitTools bean 缺失时的降级路径补一例（不挂 git 工具、不炸构造）

## 接口与数据流变化

- 子代理工具面扩容，无新端点、无新表、无前端改动
- git 只读工具走 GitTools 既有实现（rev-parse 定位仓库、路径限定允许目录、diff 超 400 行自动降级摘要），子代理侧零额外逻辑
- 工具 memoryId 仍是主会话 id（WorkerAssistant 既有解耦设计不变），git 只读无副作用、不触发确认卡

## 边界与失败处理

- GitTools bean 缺失（隔离测试实例）→ 工具面静默不挂 git 三件套，行为退回现状，不炸构造（与 shellTools 可选注入同模式）
- gitDiff 大输出 → GitTools 自带降级摘要，不新增截断层
- review 子代理超时/失败 → 主 agent 收到错误后如实告知用户「review 未完成」，不静默吞掉
- 不动 GitTools 本身、不动审批链路、不动 McpFirstToolProvider 超时覆盖表（git 只读工具沿用全局 120s，够用）

## 测试与验证

- 编码中：`mvn test -Dtest='ScoutServiceTest'` / `-Dtest='WorkerTierTest'`（带 -DargLine 与 JDK21 前置）
- 收尾：`bash backend/devtest.sh`（git diff 推导受影响测试）
- 手动会话验证（发版前）：真实改一处代码，观察模型是否主动派 review 子代理且子代理能跑 gitDiff

## 执行清单

- [ ] ScoutService：GIT_READONLY_TOOLS 集合 + GitTools 可选注入 + 两档工具面挂载
- [ ] ScoutAssistant.ROLE / WorkerAssistant.ROLE 工具清单与自验条目更新
- [ ] HiMateAssistant.CODING_GUIDE：JDK21 防呆 + 主动 review 纪律
- [ ] ScoutServiceTest / WorkerTierTest / ScoutWritableGateTest 断言更新 + 降级路径用例
- [ ] 定向单测 + devtest.sh 验证

---
<!-- HiMate plan 模式自动存档 · session 1798617336752-ui0jc8 · 2026-12-30T16:07:43 -->
