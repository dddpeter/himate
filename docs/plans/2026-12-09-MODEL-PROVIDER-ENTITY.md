# 模型提供商实体化（Provider 分组 + 全局提供商标识）

> 2026-12-09 设计定稿。目标：模型按「提供商」分组管理；添加模型按提供商归组；聊天输入框选择器、聊天气泡、设置页三处展示模型时统一带提供商标识（品牌色圆点 + 短名徽章）。

## 背景

现状：`model_providers` 表一行 = 一个模型档案，自带 protocol/baseUrl/apiKey（hqai 另有 keyId/secretKey），没有提供商概念。同端点批量导入的模型各自冗余一份凭证；UI 全部平铺，只有协议标签（OpenAI 兼容 / Anthropic / HQAI 网关）。

## 数据模型（后端 SQLite）

### 新表 `llm_providers`（提供商实体）

| 列 | 说明 |
|---|---|
| id | UUID 主键 |
| name | 显示名（DeepSeek / OpenAI / HQAI 网关…） |
| protocol | openai / anthropic / hqai / demo |
| base_url | 端点（demo 为 NULL） |
| api_key / key_id / secret_key | 凭证收归提供商（hqai 双凭证） |
| color | 品牌色（徽章圆点，如 #4D6BFE） |
| created_at / updated_at | |

### `model_providers` 加列

- `provider_id TEXT`：档案挂靠的提供商（addColumnIfMissing 幂等）。
- 档案保留模型级字段：name、model、maxTokens、streaming、reasoning、vision、contextWindow、enabled。
- 旧列 base_url/api_key/key_id/secret_key/protocol 保留但不再作为运行时事实源（读时由 JOIN 回填）。

### 厂商注册表（命名 + 品牌色，后端唯一事实源）

按 baseUrl host 识别：api.deepseek.com→DeepSeek #4D6BFE、api.openai.com→OpenAI #10A37F、api.anthropic.com→Anthropic、api.moonshot.cn/.ai→Kimi、dashscope.aliyuncs.com→通义千问、open.bigmodel.cn→智谱、ark.volces.com→豆包、api.siliconflow.cn→硅基流动、api.minimax.chat→MiniMax、openrouter.ai→OpenRouter、api.x.ai→xAI、generativelanguage.googleapis.com→Gemini、api.mistral.ai→Mistral 等；hqai 协议→HQAI 网关；demo→演示端点。识别不出：二级域名 capitalized 兜底，色值按协议调色板取。color 入库，前端只渲染。

### 自动迁移（幂等，启动期）

`provider_id IS NULL` 的档案按指纹 `(protocol, coalesce(base_url,''), coalesce(api_key,''), coalesce(key_id,''), coalesce(secret_key,''))` 分组；每组 find-or-create 一个提供商（命名/配色走注册表），回填 provider_id。同端点同 key = 同一提供商（「从端点导入」批量导入的天然成组）。迁移与运行时 find-or-create 共用同一实现。

## 读取 / 写入链路

- **读**：`ModelProfileCatalog` 查询 LEFT JOIN `llm_providers`，把 protocol/baseUrl/apiKey/keyId/secretKey 回填进 `ModelProfile` 实体 → `ModelFactory` / `HiMateService` / 连通性测试端点**零改动**。
- **写档案**：只写模型级字段 + provider_id；provider_id 为空时按请求里的凭证指纹 find-or-create（向导导入零改动自动挂组）。
- **提供商 CRUD**：新增端点（挂在 `/api/v1/himate/model-providers-groups`）；apiKey/keyId/secretKey null=保留原值（沿用打码回显约定）；color 空=注册表推导。
- **删除提供商**：挂有档案时拒绝（400 + 「先删除该提供商下的 N 个模型」）。
- **usage SSE 事件**：payload 增加 `provider`（提供商名）+ `providerColor`——聊天气泡徽章数据源；从当次回复实际用档案解析，缺省不带。
- 提供商不做独立启停开关（YAGNI）。

## 前端

- **共享组件 `ProviderBadge`**：品牌色圆点 + 短名徽章，三处统一复用；color/name 缺省时优雅降级。
- **ModelPicker（输入框）**：下拉按提供商分组（组头=徽章+名称），选项行内带圆点徽章；触发按钮 = 徽章 + 模型名。
- **聊天气泡 UsageBadge**：`<ProviderBadge>` 拼在模型名前（usage.provider/providerColor）。
- **SettingsModelTab**：①提供商管理区（徽章、协议、baseUrl、key 掩码、模型数、编辑/删除）；②模型列表按提供商分组小节，每行带徽章；③两个添加入口保持（从端点导入 / 手动新建），手动新建表单加提供商下拉（现有提供商 / + 新建内联）。
- types + api/client.ts 同步扩展。

## 测试与验证

- 后端新测：迁移分组幂等、find-or-create、JOIN 回填、提供商删除守卫、usage 带 provider。开发期只跑定向单测；提交前 `bash backend/devtest.sh`；`mvn -q compile` 过 Checkstyle。
- 前端：`npm run build`（tsc + vite）。
- 临时目录参数：`mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`。

## 边界与不做

- 不做提供商级启停、不做厂商 logo 图标资源（品牌色圆点已够识别）。
- 旧列不清空不删（兼容回滚）；下次大版本再清理。
- 工作区他人并行改动（Settings.css/scenes.css/Cargo.toml 已有未提交内容）不碰不提。
