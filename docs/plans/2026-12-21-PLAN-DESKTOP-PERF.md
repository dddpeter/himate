# PLAN: 桌面版性能加速（Tauri/WebKit/JVM/前端 2026-12）

日期：2026-12-21 ｜ 状态：待评审 ｜ 前置：GPU 合成开关已切换（同日 commit，cargo check 绿、实机 GPU 验证未做）

## 背景与目标

桌面版「打开到可聊天」链路 = Tauri 壳 → JVM sidecar 冷启动（Spring Boot 8~15s）→ WebView 加载前端 → 首屏渲染。目标是在不改架构、不引新依赖的前提下压缩该链路，并降低会话内滚动/渲染卡顿。

收益排序依据：JVM 启动占等待大头（官方口径 CDS -20~40%）；react-syntax-highlighter 默认全量打包 190+ 语言（首包砍 0.5MB+ 是单点最大浪费）；lazy-init 再砍启动 20~30% 但有代价故靠后。

## 已查证事实（2026-12-21）

- main.rs main() 开头 linux cfg 块：`WEBKIT_FORCE_COMPOSITING_MODE=1` + `WEBKIT_DISABLE_DMABUF_RENDERER=1`（后者为 mesa kisak 26.3.2 黑屏兜底，实测无异常后可删）
- `desktop.env` 解析器支持 `JAVA_ARGS=...` 注入 JVM 参数（置 -jar 之前），当前示例默认 `-Xms256m -Xmx1024m`
- react-syntax-highlighter 全量 import 三处：`frontend/src/components/Chat/FilePreview.tsx`、`DiagramBlock.tsx`、`MarkdownContent.tsx`（均 import 主入口 + atelierForest 样式）
- MarkdownContent 已有 memo（2026-12-21 切会话卡顿修复），text 引用稳定时跳过全量重解析
- **待查证**：build-deb.sh 是否已用 jlink `--generate-cds-archive`；后端静态资源 Cache-Control 现状

## 分阶段任务

### P0：hljs 按需加载（约 1 小时，收益立现）

1. 三文件改用 `PrismLight`（或 Light 入口）+ `registerLanguage` 按需注册实际用到的语言子集（java/ts/tsx/json/sql/xml/yaml/bash/markdown 起步，后续按需补）
2. 样式 import 不动（atelierForest/vs2015 本就按需）
3. 验证：`npx tsc -b --noEmit` → `npm run build` 对比产物体积（记录前后 main chunk 尺寸）；实机发一段含代码块的消息，确认高亮不丢、FilePreview/DiagramBlock 正常
4. 回滚：单 commit revert 即可

### P1：JVM CDS（约 1 小时，启动 -20~40%）

1. 先读 build-deb.sh 确认 jlink 现状：若 JDK 21 插件链路可控，加 `--generate-cds-archive`；否则兜底方案 = 首次装机后用 `-XX:ArchiveClassesAtExit=app.jsa` 生成、启动参数 `-XX:SharedArchiveFile` 指向（jsa 随 deb 分发）
2. `-XX:+PerfDisableSharedMem` 一并进 JAVA_ARGS 默认值（小收益零风险）
3. 验证：同机连续 3 次冷启动秒表（前后对比，口径=双击图标到聊天输入框可用）；确认无 `Unable to use shared archive` 告警（版本不匹配时 jsa 静默失效，必须看日志）
4. 回滚：删启动参数即回退，无数据风险

### P2：Spring lazy-initialization（半天，有代价需回归）

1. `spring.main.lazy-initialization=true` + 白名单放行核心链路（SSE 会话、静态资源、健康检查、鉴权过滤器——具体清单动手前从启动日志的 bean 列表反推）
2. 验证：全功能手测清单（对话/文档问答/图片生成/设置保存/MCP）；重点盯「首请求延迟后移」「配置错误晚暴露」两个代价是否可接受
3. 回滚：删一行配置
4. **风险**：横切面大，放行不全表现为偶发首请求 500——此项独立成 commit，发现问题立即整体回退不恋战

### P3：渲染层收尾（依赖实机 GPU 验证）

1. 实机 `cargo run` + `intel_gpu_top` 确认 WebKitWebProcess GPU 占用（前置项）
2. 无渲染异常 → 删 `WEBKIT_DISABLE_DMABUF_RENDERER` 走完整 DMABUF GPU 路径；出现黑屏/闪烁 → 恢复并记录（kisak mesa 环境下保持现状）
3. 审计消息列表 `backdrop-filter`/多层阴影密度（WebKitGTK 慢于 Chromium 的高频区），仅在滚动实测仍卡时做

## 明确不做

- `-XX:TieredStopAtLevel=1`：砍流式吞吐峰值，聊天场景亏
- 换壳/重构渲染进程：工作量与收益不成比例
- Vite manualChunks 分 vendor：产物已带 hash 且桌面版本地加载，收益仅在升级后的首次加载，暂缓（列为观察项）

## 执行顺序与节奏

P0 → P1 → P3.1（实机验证顺手做）→ P2 → P3.2/3.3。每步独立 commit（fix(desktop): / feat(desktop): / chore(desktop):），P2 必须独立 commit。全程不动 backend 业务代码（P2 的 yml 除外）。
