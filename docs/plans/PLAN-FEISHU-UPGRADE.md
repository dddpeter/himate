# PLAN：飞书渠道增强（对齐 Pi Discord 渠道成熟模式）

> 2026-12-08 规划。参考实现 `D:/code/pi` 的 `apps/p2/plugins/discord/`（bot.ts 连接生命周期 / relay.ts 消息中继 / contract.ts 契约）。
> 与 `PLAN-CHANNEL-GATEWAY.md` 的关系：该文档 P1 最小闭环已落地（WS 收发/绑定表/白名单/Typing 回应），本文把差异清单里预留的口子（§三「停止关键词映射 cancelStream」「长回复转文件」等）补齐，并移植 pi 渠道的十条成熟模式。
> 用户决策：十项全做，先出本计划再动手；按批次落地，每批编译+单测过、按主题快拆快提。

## 一、pi 模式提炼（逐条映射飞书）

| pi 模式 | 飞书对应物 | 采纳方式 |
|---|---|---|
| `COMMANDS`（stop/status，命令不打断不排队立即执行） | 飞书文本命令 | 见 §二.1；`cancelStream` 已存在，差异清单 §三 明确预留 |
| 回复作为触发消息的 reply（`messageReference`） | 飞书 reply 接口 `POST /im/v1/messages/{id}/reply` | 见 §二.2 |
| `chunkText` 智能分片（换行→空格→硬切） | 4000 字/片 | 见 §二.3；现状硬截断丢内容 |
| binding cursor + 重连 `catchUp` 补投递 | `channel_bindings` 加 cursor 列 + `ListMessage` 拉历史 | 见 §二.4；pi 用 Discord snowflake 可比大小，**飞书 om_id 是无序 opaque 串，游标必须同时存 create_time** |
| `discordPrompt` 场景注入（告知 agent 回复会整段发到渠道） | pi 把 header 写进 batch 文本——himate 同法，**不动 ChatRequest** | 见 §二.5 |
| bot 状态机（connecting/connected/error + 面向人的错误文案） | start 前凭证预检（REST 拿 tenant_access_token） | 见 §二.6；lark WS SDK 无连接回调，CONNECTED 为预检通过的乐观标记（诚实注明） |
| 入站附件下载进会话（≤25MB，更大列链接） | `GetMessageResource` → `FileStorageService.store` → `ChatRequest.filePath` | 见 §二.7；filePath 与本地上传同口径（存储根目录相对名），图片自动进视觉分支、文档自动进 parseDocument |
| —（himate 自身问题）每次 `new Client()` | Client 按凭证缓存复用 | 见 §二.8 |
| —（himate 自身问题）`extractText` 只认纯 text | post 富文本递归收集 `text` tag | 见 §二.9 |
| —（PLAN §六风险：限流退避） | code=99991400 退避重试一次 | 见 §二.10 |

不采纳/缓做（记录理由）：
- pi 的 `#lanes` 每通道串行投递：himate 靠 `HiMateService` 会话锁 + 有界池已等价（同 chat 天然串行），不重复造。
- pi 的 pending 轮询 + 6h 超时：himate `chat()` 是同步调用（线程内等到终态），无 pending 状态需要轮询；Typing 回应是持久表情不像 Discord typing 10s 过期，无需周期刷新。
- pi 的 wake 三态（anyone/users/roles）：himate 全局 sender×chat 白名单 +「空=全允许」口径（2026-12-08 已定）覆盖 p2p 单主人场景，不另设 per-binding 权限。
- 线程/子代理 fork、多 bot fleet：飞书 p2p 一期无此概念。

## 二、逐项设计

### 1. 频道命令：停止 / 状态
- 命令词：`停止`/`stop`（大小写不敏感，可带 `/` 前缀）→ `cancelStream(sessionId)` 后回执「已叫停」；`状态`/`status` → 查 `activeStreams()` 里本绑定 sessionId，回「生成中（起始消息摘要）/ 空闲 + 会话短 id」。
- 路由纪律（对齐 pi：命令必须能打断进行中的 turn，绝不排队）：命令在 `ChannelInboundDispatcher.onMessage` **WS 回调线程内联执行**，不进 executor 队列——`cancelStream`/`activeStreams` 均为快操作，出站一条 REST 发送可接受；聊天链路阻塞区仍只在有界池内。
- 命令不建绑定、不进会话历史、不加 Typing 回应；未绑定的 chat 发命令回「尚无进行中的会话」。
- 命令不触发 catch-up 补投递（对齐 pi：missed command 视为过期）。

### 2. 引用回复
- 回复改走 reply 接口（`ReplyMessageReq`，msgType=text），引用触发消息；reply 失败（原消息撤回/超期）降级回 `sendText` 保发送成功率。
- `Channel.sendText` 接口不动，新增 `default void sendReply(ChannelTarget target, String replyToMessageId, String text)`——飞书实现之，其他通道未来自行接。

### 3. 智能分片
- 移植 pi `chunkText`：优先换行断点、次选空格、兜底硬切；多片顺序连发，仅首片引用触发消息（对齐 pi）。
- 每片仍过 `truncate` 上限（4000 字/片）；单片内不超限不加分片号，多片在片尾加 `(1/3)` 序号注记。
- **落地修订（评审后）**：`truncate` 兜底已被分段发送取代（删除）；代码块 ``` 收口与 emoji 代理对保护**未做**（已知妥协：满片 + 序号注记可超限 ~8 字符，远低于飞书 ~150KB 硬限；跨片代码块末尾可能渲染泄漏）——观察实际使用再决定是否补。

### 4. cursor + 启动 catch-up（断线/重启不丢消息）
- 表迁移：`channel_bindings` 加列 `last_message_id TEXT`、`last_message_time INTEGER`（SQLite `ALTER TABLE ADD COLUMN`，`CREATE TABLE IF NOT EXISTS` 旧表用 pragma 探列补）。
- 游标语义：飞书 om_id 无序，游标以 `create_time` 为主判据、message_id 兜底同刻去重。
- 补投递时机：`start()` 成功后（进程重启场景）。WS 断连间隙（进程不重启）SDK 无重连回调，**不补**——已知限制写进注释；观察后若痛再议轻量对账轮询。
- 补投递动作（对齐 pi `catchUp`）：`ListMessage`（`container_id_type=chat`，`ByCreateTimeAsc`）拉游标后消息 → 过滤命令 → 取最新合格消息为 trigger，整段作为 trigger 走既有 dispatch（Typing/白名单/绑定全复用），batch 文本 = 头部 `[飞书：距上次处理新增 N 条]` + 逐条消息文本（p2p 单主人不写 sender 前缀，群聊二期再议）。
- 权限前提：飞书应用需开通「获取会话历史消息」（im:message:readonly 类）——README 部署段同步。
- 失败语义：单绑定补投递失败只跳过自身（对齐 pi），日志可见。

### 5. agent 场景感知（不动 ChatRequest）
- pi 的 header 模式：场景说明写进消息文本本身。himate 采用：**新绑定会话的首条渠道消息**前注入固定场景块（约 4 行）：`[本会话经飞书渠道远控：你的整段回复将作为一条消息发到飞书，中间过程/思考不会送达；请控制长度（约 4000 字内）、避免 markdown 表格；危险命令会弹确认卡，可在飞书回复「状态」查询进度、「停止」叫停]`。
- 注入一次落历史（会话有记忆），后续消息裸文本——既稳定又零模型改动；判定依据即 `bindings.resolve` 为 empty（建新会话）那一次。

### 6. bot 状态机
- `FeishuChannel` 维护 `State {DISABLED, ERROR, CONNECTING, CONNECTED}` + `lastError`（面向人的文案：凭证被拒/网络不通/配置缺失）。
- `start()` 前先 REST 凭证预检（auth `tenant_access_token` 类接口，2.5.3 SDK 有 auth 服务；落地时以编译为准）：预检失败不启 WS、state=ERROR；通过则启 WS、state=CONNECTED（乐观，SDK 自动重连兜底）。
- `Channel.running()` 语义不变（启动即 true）；`Channel.status()` default 返回 `Map<String,Object>`（state/lastError），`ChannelManager.status()` 合并输出给设置页（前端展示字段后续联调时接）。

### 7. 入站附件
- `InboundMessage` 加字段 `msgType`、`fileKey`（record 加组件，改 `FeishuChannel.onReceive` 构造点与既有单测）。
- `image`/`file` 类型：`GetMessageResource` 下载（上限 25MB，超限中断并正文提示）→ `FileStorageService.store(bytes, ext)` → `ChatRequest.setFilePath(存储相对名)` + `setFileType`——与本地上传完全同口径，视觉/文档链路零改动复用。
- `audio`/`media`：一期不下载，正文回「语音/视频暂不支持，请发文字或文件」。
- 失败降级：下载失败正文附「附件下载失败：原因」，文本部分照常进聊天链路。
- 安全：附件来自白名单内主人（入站白名单先行），不引入新的暴露面；落盘复用存储根目录，路径穿越面与本地相同。

> 2026-12-11 起本节由 `docs/plans/2026-12-11-DESIGN-FEISHU-ATTACHMENTS.md` 取代：单附件 → 多附件列表（复用 `ChatRequest.attachments`）、落盘保留原始文件名、类型按 MIME 嗅探判定、下载失败原因分级、群聊仅 @机器人 时下载附件。

### 8. API Client 复用
- `FeishuChannel` 缓存 `com.lark.oapi.Client` 单例（volatile + 凭证指纹比对，配置变更重建）；WS Client 生命周期不变。

### 9. post 富文本提取
- `extractText` 先探 `post` 结构（`{"title":...,"post":{"zh-cn":{"content":[[...]]}}}`），递归收集 `text` tag 文本按序拼合（段间换行），title 非空前置；探不到回退既有 text 路径，再回退原文。
- `at`/图片 tag 不展开（p2p 场景 @ 机器人已剥；@ 其他人显示为空即可）。

### 10. 限流退避
- 出站（sendText/sendReply/Typing 回应）对 `resp.code==99991400`（频率受限）sleep 1.5s 重试一次；仍失败 log warn（出站丢消息一期接受，本地重投队列二期再议）。仅重试幂等发送动作。
- **落地修订（评审后）**：命令回执/忙回复走独立 `channel-outbound` 单线程池——退避 sleep 不再发生在 WS 回调线程上（线程纪律 §六）。

## 三、批次与验收

| 批次 | 内容 | 涉及文件 | 验收 |
|---|---|---|---|
| A | §二.1/2/3/8/9/10（纯 channel 包） | FeishuChannel、ChannelInboundDispatcher、Channel、InboundMessage(不加列)、ChannelManager | compile + FeishuChannelTest 扩展（分片/post 提取/命令解析） |
| B | §二.4 cursor+catch-up | ChannelBindingRegistry（迁移）、FeishuChannel、ChannelBindingRegistryTest | 单测：迁移幂等、游标读写；真实拉历史联调放验收 |
| C | §二.6 状态机 | FeishuChannel、Channel、ChannelManager | 预检失败路径单测（凭证空/错文案） |
| D | §二.7 附件 | InboundMessage（加字段）、FeishuChannel、ChannelInboundDispatcher、HiMateService(零改预期) | 下载落盘单测（临时目录）；真实收发联调放验收 |
| E | §二.5 场景注入 | ChannelInboundDispatcher | 注入仅一次的判定单测 |

- 每批独立 commit（中文 conventional，scope=channel）；安全面注释威胁模型（白名单先行、命令不入历史）。
- 全程红线：push 前 `mvn compile` + 全量单测（`-DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`）。
- 真实飞书收发联调（命令/引用/补投递/附件）需真机飞书端验证，本地单测不覆盖 WS/REST——验收清单单列。

## 四、风险

- **SDK 接口形状**：Reply/ListMessage/GetMessageResource 的 Builder 形状按 2.5.3 现查，以编译为准，不臆造。
- **create_time 单位**：~~事件与 List API 的毫秒/微秒口径不一致风险~~ **已确认（评审 P0-1）**：list 接口 `start_time` 为秒级（响应 `create_time` 为毫秒），入参已按 `/1000` 换算；事件侧由 `toEpochMs` 按量级归一。
- **权限缺口**：历史消息与资源下载需飞书后台加权限，缺权限时功能降级（catch-up 关闭、附件提示失败），不炸主链路。已写进 README 渠道段。
- **Busy 语义**：命令内联执行只做内存级快操作，回执走 `channel-outbound` 线程池（评审 P1-6 修正）；若出站加重投队列，命令路径必须保持不阻塞 WS 回调。
