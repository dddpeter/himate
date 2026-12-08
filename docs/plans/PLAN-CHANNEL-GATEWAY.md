# PLAN：渠道网关（飞书先行，预留多通道）

> 2026-12-07 规划。参考 `D:/code/Octop` 的 `infra/gateway/`（BaseChannel/InboundMessage/session_key 抽象）与 `adapters/feishu_cli.py`（飞书事件托管）。
> 2026-12-08 口径对齐：确认链路已改版——HITL 会话档位（ask/allow_all）已删除，运行模式收缩为 off/auto；危险命令（黑名单命中）与敏感文件写入统一走确认卡（60s 超时自动拒绝，回执后立即收卡）。本文相关段落已同步，见 §一安全面与 §二审批卡。
> 目标：让 HiMate 助手在飞书里可聊——人在外面用手机 @机器人，指挥家里电脑上的 HiMate 干活（含断点续跑、危险命令人工拍板、定时任务投递）。
> 能力增强部分见 `PLAN-CAPABILITY-UPGRADES.md`，两文档互有交叉引用。

## 一、总体抽象（一次设计，多通道复用）

Octop 的通道抽象在外部包 `octop_gateway`，HiMate 自建轻量版（单接口 + 信封），钉钉/企微/QQ 后续只加子类：

```java
// channel/Channel.java
public interface Channel {
    String type();                        // "feishu" | "dingtalk" | ...
    void start(ChannelListener listener); // 建立长连接/订阅
    void stop();
    void sendText(ChannelTarget target, String text);    // 文本（长文本自动转卡片/文件）
    void sendCard(ChannelTarget target, CardPayload card); // 结构化卡（审批卡/进度卡）
}
// channel/InboundMessage.java
// { channelType, chatId(会话标识), chatType(p2p|group), senderId, text, mentionMe, ts }
// channel/ChannelTarget.java
// { channelType, chatId } —— 与 HiMate sessionId 的映射落在绑定表，通道自身不知会话
```

- **会话键与绑定**：Octop 用 `session_key="{agent}:{channel}:{subject}:{chat_type}"`；HiMate 改为**显式绑定表** `channel_bindings(channel_type, chat_id, session_id, created_at)`——飞书聊天映射到 HiMate 既有会话（远控场景）或自动新建会话（`SessionMetaStore` 加 `source` 列标 `feishu`，标题取飞书首条消息）。
- **并发纪律**：同一绑定串行（复用 `HiMateService` 现有会话锁，StreamFinale 已保证）；通道层不做消息合并防抖（Octop 的 debounce 是群聊场景优化，一期不做）。
- **配置**：`~/.himate/channels/{type}.json`（凭证+开关+白名单），文件权限收紧；UI 走设置页新分区（仿本地工具设置的表单+连通性测试按钮，先例 `ShellSettings`/`SearxngSettings`）。
- **安全面（写进威胁模型）**：
  - **入站白名单**：p2p 只响应配置的 `allowedSenderIds`；群聊只响应 `allowedChatIds` 内且 `mentionMe=true` 的消息——桌面助手能执行 Shell，绝不能对任意加好友的人开放。
  - 渠道会话与本地会话**同一套工具面、同一套确认面**：危险命令（黑名单命中）照常弹确认卡，敏感文件写入照常弹卡——不因来自手机就放宽，也不另设档位。渠道侧的价值恰在确认卡的**远端回执**（§二审批卡：手机上批准/拒绝）。
  - 渠道会话默认对话模式（chatMode）跟随绑定会话现有值，不强制只读——已在白名单里的发送者就是主人。
  - 出站内容截断（单条消息上限 ~4000 字，长内容转文件+链接或分段）。

## 二、飞书通道设计（一期唯一实现）

### 接入方式（关键决策）

用**飞书官方 Java SDK `oapi-sdk-java`（lark-oapi）的 WebSocket 长连接模式**接收事件：
- 无需公网 IP/回调域名——桌面/家用电脑场景的决定性优势（webhook 回调要求公网可达，直接排除）。
- SDK 内置断线重连与事件去重；凭证用自建应用（app_id + app_secret），需开通「接收消息」「发送消息」「群聊」权限并订阅 `im.message.receive_v1` 事件。
- Octop 走的是外部 `feishu-cli` 二进制托管事件（`adapters/feishu_cli.py` 只消费 InboundMessage），HiMate 直接用官方 SDK 省掉这层间接——少一个外部进程依赖。

### 入站流

```
飞书 WS 事件 → FeishuChannel.start() 派发
  → 过滤：chat_type=p2p 且 sender 在白名单；或 group 且 mentionMe
  → ChannelBindingRegistry.resolve(chatId) → sessionId（无则建会话并落绑定）
  → 构造 ChatRequest（message=text, sessionId, source=feishu）
  → 调 HiMateService.chatStream（异步，不占 WS 回调线程——线程纪律！）
  → 过程不逐字回发（一期），收尾把最终文本 sendText/sendCard 回飞书
```

- **@机器人判定**：p2p 恒真；群聊由消息 mention 列表含机器人 open_id 判定。
- **队列与忙态**：目标会话正在生成时回「忙，稍后再说」卡片并丢弃（不做排队——断点续跑/插话是本地 UI 能力，渠道侧一期不做 interject）。

### 出站流

- 文本回复：≤4000 字直接发文本；超长转「文件上传（飞书 im 文件接口）+ 卡片链接」。
- 结构化卡（`sendCard`）：开场用简单卡片（标题=会话名/正文=回复文本/按钮「打开 HiMate」`http://127.0.0.1:18089`——仅本机可达，卡片按钮对外网用户是装饰，文案注明）。
- **危险命令审批卡（二期，亮点功能）**：`confirm_required` 时把确认卡发成飞书交互卡片（允许/拒绝按钮），按钮回执走飞书卡片回调动作 → `POST /tools/shell/{confirmId}` 同一入口 settle（复用 `ShellConfirmService` 与 `approvals_json` 审计，零后端新协议）。**卡片回调需要公网回调地址或长连接事件**——用 SDK 长连接模式的 card action 事件承接，避免公网依赖。审批超时 60s 语义不变（超时自动拒绝，卡片更新为「已超时拒绝」）；本地窗口已回执的项，飞书卡片需要能感知并置灰（对账：settle 前先查 pending 状态，或卡片回执失败即提示「已在本地处理」）。同一 confirmId 双端竞态以先到者为准（`ShellConfirmService.settle` 已有一次性语义，天然幂等）。
- **cron/关怀投递（二期）**：`CronDelivery`/`ProactiveCareService` 的投递接缝加 `delivery_channel` 分支——按绑定表把产出发到对应飞书会话（这是能力规划里预留的接缝）。

### 多账号/多机器人

一期单应用单机器人（配置文件就一份）；`ChannelManager`（`channel/ChannelManager.java`）从一期就是按 type 管理的注册表，天然支持后续多实例。

## 三、渠道场景与本地口径的差异清单（设计约束，开发前逐条过）

| 差异点 | 本地行为 | 渠道侧处置 |
|---|---|---|
| 确认超时 | 默认 60s，人就在电脑前 | 60s 不够人掏手机点开飞书。确认登记时若来源为渠道会话，超时放宽为可配值（建议 300s，`channels/{type}.json` 加 `confirmTimeoutSeconds`）；仍保持超时自动拒绝兜底 |
| 确认卡呈现 | 聊天窗卡片，回执即收 | 飞书交互卡 + 本地窗双端同显；任一端回执另一端置灰（一次性语义天然幂等） |
| 停止/插话 | UI 停止按钮 + interject | 一期不做：渠道会话生成中回「忙」卡丢弃；后续可加「停止」关键词映射 cancelStream |
| 流式输出 | SSE 逐字 | 一期只发收尾全文（§二入站流已定）；长回复转文件 |
| 断点续跑 | INTERRUPTED 横幅一键重发 | 渠道侧下轮消息直接发「继续上次任务」由既有 resume 语义承接，无 UI 依赖 |
| 历史窗口 | 本地 SQLite | 同一套（绑定表指向既有会话，无副本） |

## 四、后续通道（只列差异，不展开）

| 通道 | 接入方式 | 与飞书的差异点 |
|---|---|---|
| 钉钉 | Stream 模式（官方 SDK 长连接） | 卡片协议不同；@判定类似 |
| 企业微信 | 需回调 URL 配可信域名 | **无法纯长连接**，需公网或内网穿透——排期靠后 |
| Telegram | Bot API long polling | 最简单，适合做第二个实现验证抽象 |
| QQ / 微信个人 | 无官方个人机器人接口 | 依赖非官方协议，风险自负，不建议官方渠道排期 |

## 五、分期

- **P1（飞书最小闭环）**：Channel 抽象 + FeishuChannel（WS 长连接收发文本）+ 绑定表 + 入站白名单 + 会话锁接入 + 设置页配置/测试；发文本卡片。
- **P2（交互闭环）**：危险命令审批卡片（含超时与双端竞态联动）；cron/关怀投递接缝；群聊 @（一期只做 p2p）。
- **P3（多通道）**：Telegram（验证抽象）→ 钉钉 → 企微；消息合并防抖；渠道侧 interject。

## 六、依赖与风险

- 新依赖：`oapi-sdk-java`（飞书官方，Maven 中央仓库有 `com.larksuite.oapi:oapi-sdk`）；不加其他框架。
- **风控**：飞书自建应用需企业/组织身份注册，个人开发者可用个人版测试组织；消息频率限额（SDK 限流错误要退避重试，注释里写清）。
- **线程纪律**：WS 回调线程绝不能进聊天链路阻塞区——入站事件一律投 `sseExecutor` 风格的有界池（复用 `HiMateController.sseExecutor` 模式另建 `channelExecutor`），沿用「ThreadLocal 不可靠」的项目铁律。
- **测试**：FeishuChannel 的事件解析/白名单/绑定解析做纯单测（WS 层 mock）；真实收发联调放 P1 验收，桌面版必须本机真实安装实测（仓库惯例）。
