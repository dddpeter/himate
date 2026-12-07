# PLAN-AUTH · 登录授权体系（密码 + Token）

> 版本：v1.0（2026-12-07） · 关联：PLAN-DESKTOP（LocalOnlyFilter 动态化已上线）
>
> 背景与目标：桌面端已支持「仅本机 / 局域网」监听切换（0.2.7），但服务端无鉴权——切局域网后任何设备可调用全部接口（含本地命令 / 文件 / 模型配置），LocalOnlyFilter 注释里明确挂着这颗雷。本计划补上**单用户密码登录 + Token 接口鉴权**，让局域网模式可以安全放开。

## 0. 身份模型：密码即身份（无用户名）

单管理员、单凭据。SQLite 新表 `auth_credential`（沿用 db/SessionMetaStore 的访问模式）：

```sql
CREATE TABLE IF NOT EXISTS auth_credential (
    id            INTEGER PRIMARY KEY CHECK (id = 1),   -- 永远只有一行
    password_hash TEXT NOT NULL,                         -- BCrypt(strength 10)
    token_version INTEGER NOT NULL DEFAULT 1,            -- 改密码 +1，旧 token 全失效
    created_at    TEXT NOT NULL,
    updated_at    TEXT NOT NULL
);
```

- 哈希算法 **BCrypt**：只引 `spring-security-crypto` 单依赖（不引 Spring Security 全家桶，延续 LocalOnlyFilter 手写 Filter 的轻量风格）
- 首次启动无凭据 = **未初始化态**，走一次性设置密码流程；已初始化后 setup 接口永久关闭
- 密码复杂度：后端强制最短 8 位（仅此一条，不做花哨规则——单用户内网场景，长度是第一杠杆）

## 1. 接口设计

| 接口 | 方法 | 说明 |
|---|---|---|
| `/api/v1/himate/auth/status` | GET | 返回 `{initialized, authenticated}`——登录页据此判断显示「设置密码」还是「输入密码」 |
| `/api/v1/himate/auth/setup` | POST | `{password}`；仅未初始化时可用，已初始化返回 409 |
| `/api/v1/himate/auth/login` | POST | `{password}` → `{token, expiresAt}`；校验失败恒定时间响应（BCrypt 本身恒时），失败计数做限速 |
| `/api/v1/himate/auth/password` | PUT | `{oldPassword, newPassword}`；成功后 `token_version+1`，**所有旧 token 立即失效**（含局域网内其他已登录设备） |
| `/api/v1/himate/auth/logout` | POST | v1.5 可选（JWT 无状态，客户端删除即可；服务端拉黑需查库，单用户收益低） |

**限速**：同一来源 IP 连续登录失败 5 次 → 指数退避（30s 起步翻倍，内存计数，重启清零）。单用户场景防的是弱密码扫描，不追求复杂防爆破体系。

## 2. Token：JWT HS256 + 版本号撤销

- **签名密钥**：首次需要时随机生成 32 字节存 SQLite（`auth_credential` 同库独立表或 app_config 键），**重启不失效**（token 不因后端重启全体掉线）；删除数据目录重建 = 全端登出
- **payload**：`{sub: "himate", ver: <token_version>, exp: <now+30d>}`——校验时 `ver` 必须等于当前 `token_version`，改密码即全体下线，这是 JWT 无状态方案里唯一必要的撤销机制
- **有效期 30 天**（待拍板项 ②）：局域网场景重登频率与泄露窗口的权衡，30 天配改密码强制下线足够
- **传递**：`Authorization: Bearer <token>`
- 为什么不用不透明 token + 会话表：每次请求查 SQLite 会把高频聊天流式的路径拖进存储 I/O；JWT 本地验签零查库，`ver` 机制已覆盖单用户的全部撤销需求

## 3. 鉴权过滤器：全来源强制 token（2026-12-07 师兄拍板：本机不豁免）

新增 `AuthFilter`（`@Order(2)`，排在 LocalOnlyFilter 之后），**单层强制模型**：

| 来源 | localOnly=仅本机 | localOnly=局域网 |
|---|---|---|
| loopback（本机） | LocalOnlyFilter 放行 → **AuthFilter 强制 token** | **必须持有效 token**，否则 401 |
| 局域网 | LocalOnlyFilter 已拒（403） | **必须持有效 token**，否则 401 |

- 桌面版体验：Tauri WebView 请求同样要带 token——首次（token 未生成/过期）见登录页，登录后 token 存 WebView localStorage，**30 天内免登**；`token_version` 撤销同样覆盖本机会话
- **豁免路径白名单**（所有模式放行）：`/runtime/ready`（壳轮询端点）、`/api/v1/himate/auth/**`（不豁免就死锁）、静态资源 `/`、`/assets/**`（SPA 要先加载出来才能显示登录页）
- 失败响应：401 + `{"error":"unauthorized"}` JSON（前端据此跳登录场景）

## 4. 安全联动：堵死「无密码开局域网」

`NetworkSettings` 切换到局域网模式时校验：`auth_credential` 无记录 → **拒绝切换**，返回「请先在安全设置中设置访问密码」。这条把 LocalOnlyFilter 注释里「无鉴权开放」的状态从流程上消灭——局域网模式存在的前提就是密码已设置。

登录页（局域网设备）在未初始化态只显示引导文案「请先在桌面端完成密码设置」，不提供 setup 入口——**密码设置动作只发生在本机**。

## 5. 前端（React）

- `api/client.ts`：请求拦截统一注入 `Authorization: Bearer`；响应 401 → 清 token、跳 `#/auth`
- 新增 `stores/authStore.ts`（zustand，与既有六店同构）：`{token, initialized}`，token 持久化 localStorage
- 新增 `scenes/auth/`：status 接口分流——未初始化显示设置密码表单（输两次），已初始化显示密码登录表单；局域网未初始化态显示引导文案（见 §4）
- 既有场景页不动：登录一次 30 天有效（localStorage 持久化），token 过期或改密码后回登录页

## 6. 桌面壳（Tauri）

v1 壳零改动：ready 轮询在豁免名单内；WebView 首次见登录页（设置密码或登录），token 入 localStorage 后 30 天免登。回归项：桌面拉起 → 登录 → 全功能可用；改密码后旧会话 401 回登录页。壳内「设置 → 服务监听」切局域网时，走 §4 的联动校验（后端拒绝时弹提示）。

## 7. 已知风险与边界

| 风险 | 口径 |
|---|---|
| 局域网明文传输（无 TLS） | token 与密码在内网明文跑，同网段被动嗅探可截获。v1 接受（内网可信度高于公网，且 30 天过期 + 改密码撤销兜底）；如需 HTTPS 走自签证书，留 v2 |
| 本机豁免被滥用 | （2026-12-07 拍板）本机不豁免，全来源强制 token，此风险消除 |
| `/files/**` 静态豁免面（评审 P2-1） | WebMvcConfig 把本地存储目录映射到 `/files/**`，落在「非 /api/ 即豁免」内——局域网无 token 可 GET（文件名为 UUID 不可枚举，需先经带 token 的消息接口拿文件名，风险有限）。follow-up：需配套解决 `<img src="/files/...">` 不带 Authorization 的问题（blob fetch 或短时签名 URL），不宜本次草率收窄 |
| verifyToken 每请求查库 | 已修（评审 P3-2）：token_version 内存缓存，setup/changePassword 写路径同步刷新 |
| JWT 密钥落库 | 与密码哈希同库（`~/.himate`），本机盘上安全性 = LocalOnlyFilter 数据安全性，同一信任域，不引入额外暴露面 |
| 忘记密码 | 删除 `~/.himate` 下凭据记录（或整库）重新初始化——文档写明操作，不做「找回密码」体系（单用户无邮箱可找回） |

## 8. 里程碑与工作量

| 里程碑 | 内容 | 估算 |
|---|---|---|
| M1 后端 | auth_credential 表 + 4 个 auth 接口 + AuthFilter + 限速 + NetworkSettings 联动 + 单测（含本机豁免/局域网 401/改密全下线三用例） | 1 天 |
| M2 前端 | authStore + client.ts 拦截 + 登录/设置密码场景页 | 0.5 天 |
| M3 联调回归 | 桌面壳拉起回归（本机豁免无感）+ 局域网双端实测（手机连 WiFi 登录）+ deb 重构建 | 0.5 天 |
| 合计 | | **2 天** |

## 9. 验收清单

1. ~~桌面版本机使用：全程无登录页，行为与升级前一致~~ → **（拍板改）首次使用需设置密码，之后 30 天免登；token 失效回登录页**
2. 未设密码时切局域网：被拒，提示先设密码
3. 设密码后局域网设备访问：无 token 见登录页；登录后全接口可用
4. token 过期 / 改密码：局域网端 401 回登录页，本机不受影响
5. 无 token 直接 curl 局域网接口（绕过前端）：401，无旁路
6. 登录连错 5 次：进入退避，正确密码也需等待
7. 测试：后端新增用例全绿，既有 501 项不回归

## 10. 拍板记录（2026-12-07）

1. **本机不豁免**——所有来源（含 loopback）强制 token，桌面版首次使用设置密码、30 天免登（已改 §3/§6/§9）
2. **token 有效期 30 天**——确认
3. **不执行独立评审会**——本设计即评审稿，直接进实施

## 11. 实施记录（2026-12-07）

- 分支 `feat-auth-password-token-lijinde-20261207`：`874d5c2`（主实现，18 文件）+ `7611a6c`（评审修复，5 文件），已推 origin，未合 main
- 测试：新增 AuthServiceTest(5)/AuthFilterTest(2) 全绿；全量 704 项 5 失败经干净 worktree 实证为 origin/main 基线（Windows 语义 + 环境性），与本改动无关
- 独立评审结论：可合入，无 BLOCKING；P2-2/P3-2/P3-3/P3-6 已修复
- **follow-up 清单**：① `/files/**` 豁免面收窄（需配套 `<img>` 鉴权：blob fetch 或短时签名 URL，评审 P2-1）；② 改密码 UI（后端 `PUT /auth/password` 已就绪，前端设置页缺位）；③ 登录失败计数条目上限/过期（IPv6 轮换防慢速内存增长，P3-4）；④ env 强制 `local-only=false` 首启窗口的启动日志告警（P3-5）；⑤ 局域网明文 HTTP 的 HTTPS v2（自签证书）
- 待回归：桌面 deb 重建 + 双端实测（本机登录/局域网手机登录/改密码全下线）
