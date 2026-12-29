# 修复 todoWrite 在 todos 传数组时的类型不匹配报错

## 根因（已实测定位，非推测）

数据库里 16 条失败 vs 35 条成功的 `input` 记录对比给出确定答案：

**失败形态**（16 条）——模型把 `todos` 传成 **JSON 数组**：
```json
{"todos": [{"content":"...","id":"f1","priority":"high","status":"completed"}, ...]}
```

**成功形态**（35 条）——模型把 `todos` 传成 **JSON 字符串**：
```json
{"todos": "[{\"content\":\"...\",...}]"}
```

工具方法的签名是 `todoWrite(@P(name="todos") String todosJson, ...)`，参数类型是 `String`。

当模型传数组、而形参要 `String` 时，LangChain4j 的 JSON→Java 参数映射把数组**转成了 Java 的 `List.toString()`**，实际传进方法的是：

```
[{content=..., id=f1, priority=high, status=completed}]
```

注意这不是 JSON——是 Java 的 `toString()` 格式（键值用 `=` 连接、字符串不带引号）。

`lenientParse` 的 5 层宽容全部失败（已用真实数据 + 构造样本双向验证）：

| 层 | 处理 | 对 `[{content=a, status=b}]` |
|---|---|---|
| 0 | 剥 markdown 围栏 | 不适用 |
| 1 | 标准 JSON | ❌ 不是合法 JSON |
| 2 | `{"todos":[...]}` 对象包装 | ❌ 无外层对象（外层已被框架剥掉） |
| 3 | `quoteBareKeys`：`content:` → `"content":` | ❌ 这里没有冒号，是等号 |
| 4 | 单引号转双引号 | ❌ 没有单引号 |
| 5 | 删尾逗号 | ❌ 无尾逗号 |

**所以这不是「宽容层没实现」，而是漏了「Java toString 格式」这一种形态。**

补充事实：我曾用一个探针测试把**数据库里存的那条 input 原样**喂给 `parse`，结果是**成功 8 条**——这证明 `parse` 逻辑本身正确，问题发生在参数到达方法**之前**的框架映射阶段，`input` 落库记录的是模型原始参数而非方法实参。

## 目标与验收标准

让 `todoWrite` 在模型传数组时也能正常工作，不再出现「todos 必须是 JSON 数组字符串」。

**验收标准**
1. `lenientParse` 能解析 Java `List.toString()` 形态（`[{content=..., status=...}]`）
2. `lenientParse` 能解析 Java `Map.toString()` 形态（`{todos=[{content=...}]}`）
3. 新增单测覆盖这两种形态，且原有 24 项单测全绿
4. 不放松任何硬校验（content 非空、status/priority 取值、条数上限、in_progress 上限）
5. 含中文、含逗号、含 `=`、含方括号的 content 值不被误伤（这是解析 Java toString 最容易踩的坑）

## 改动方案

在 `TodoTools.lenientParse` 增第 6 层：**Java toString 形态识别与还原**。

新方法 `parseJavaToString(String s)`：

1. **判定为 Java toString 形态**：串以 `[` 或 `{` 开头，且**在字符串值的引号之外**含 `=`（JSON 里不会出现裸 `=`），且不含 `":`（JSON 键值分隔符）。三者同时成立才进入该层——避免误伤合法 JSON。
2. **递归下降解析**（不用正则，正则处理不了嵌套和转义）：
   - `[a, b, c]` → List
   - `{k=v, k2=v2}` → Map
   - 值可以是：嵌套 List/Map、裸标识符（无引号的单词）、带引号字符串
   - 按**括号深度 + 是否在引号内**切分顶层逗号（content 里含逗号是常态，必须按深度切）
3. 解析出的结构直接返回 `List<Map<String,Object>>`，跳过 JSON 序列化再反序列化的往返。
4. 该层放在**最后**（第 6 层），只在前面所有 JSON 尝试都失败后才走，零风险。

关键实现约束（防误伤）：
- 切分时必须跟踪引号状态与括号深度，`content` 里出现 `,` `=` `[` `]` `{` `}` 都不能破坏解析
- 裸值（无引号）遇到 `,` 或 `}` 或 `]` 或行尾即结束；其中的 `=` 不参与键值切分（只看第一个 `=`）
- 解析失败返回 `null`，让调用方照旧报参数错误，不改变现有失败行为

## 接口与数据流

- 对外无接口变化（工具签名、参数名、返回文案均不变）
- `lenientParse` 返回类型不变（`List<Map<String,Object>>`）
- 只增加一条降级路径，原有 5 层顺序与前缀行为完全不变

## 边界与失败处理

| 场景 | 行为 |
|---|---|
| 合法 JSON | 第 1 层直接返回，不进第 6 层 |
| `{"todos":[...]}` 包装 | 第 2 层返回（现有行为不变） |
| Java toString 形态 | 新增第 6 层解析 |
| 畸形到无法解析 | 返回 null → 报原有参数错误文案（行为不变） |
| content 含 `,` `=` `[` `]` | 按引号+深度正确切分，内容原样保留 |
| 超长/条数超限 | 解析成功后由现有硬校验拦截（不受影响） |

## 测试

`TodoToolsTest` 新增用例：

1. `Java_List_toString形态宽容解析` —— `[{content=a, id=f1, priority=high, status=completed}]` → 1 条，字段正确
2. `Java_Map_toString形态宽容解析` —— `{todos=[{content=a, status=pending}]}` → 1 条
3. `Java_toString含逗号与等号的内容不误伤` —— content 为 `改 a,b = c，加 [x]`，验证内容完整还原
4. `Java_toString嵌套与多项` —— 3 项含中文与标点
5. `Java_toString形态仍受硬校验约束` —— 缺 content / 非法 status 仍报错
6. `非法JSON仍报参数错误` —— 确认既有失败行为未被破坏

验证命令：
```bash
mvn -q -o test -Dtest='TodoToolsTest' -DargLine=-Djava.io.tmpdir=<backend/target>
```

## 执行清单

- [ ] 在 `TodoTools` 增 `parseJavaToString` 递归下降解析器 + `looksLikeJavaToString` 判定，挂在 `lenientParse` 第 6 层
- [ ] `TodoToolsTest` 补 6 个用例（两种 toString 形态、含逗号等号内容不误伤、多项嵌套、硬校验仍生效、非法 JSON 仍报错）
- [ ] 跑 `TodoToolsTest` 全绿（原 24 项 + 新增 6 项）
- [ ] 用数据库捕获的真实失败 input 做端到端验证（临时测试，验证后删除）
- [ ] 提交（fix 单主题）

---
<!-- HiMate plan 模式自动存档 · session 1798510512652-bmnx9x · 2026-12-29T16:07:51 -->
