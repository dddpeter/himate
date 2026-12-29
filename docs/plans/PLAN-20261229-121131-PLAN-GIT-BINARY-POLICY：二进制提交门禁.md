# PLAN-GIT-BINARY-POLICY：二进制提交门禁按资产分类，统一三个入口口径

## 目标与验收标准

### 已实证的五个问题

1. **数据资产被一刀切硬拒，无放行通道**。`GitTools.looksBinary` / `GitPanelService.looksBinary` 判据是「前 8KB 出现 NUL」。本机实测 `frontend/public/favicon-192.png`（10KB）前 8KB 含 35 个 NUL → 必然命中。PNG / JPG / ICO / PDF / DOCX / WOFF2 与 `.exe` / `.so` / `.class` 同罪。`frontend/src/assets/fonts` 内嵌字体（77KB WOFF2）同样被拒——这是项目自身的硬需求。
2. **三个入口口径不一致，通道 B 是漏检**：
   - `GitTools.gitCommit` 通道 A（传 paths）→ `previewByPaths` → `isolatedIndex(verify=true)` → **查**大文件/二进制；
   - `GitTools.gitCommit` 通道 B（不传 paths）→ `previewStaged` 只查空暂存区 → `commitStaged` **完全不查**；
   - `GitPanelService.commit` → `vetStaged` **查**。
   同一份含 PNG 的暂存区：Agent 走通道 B 能提交成功，用户点面板提交被拒。反向也一样——别人 staged 进暂存区的二进制会把面板按钮卡死，而报错只写「请手动 git add/commit」，没说先 `git restore --staged` 清出来。
3. **`@Tool` 文案与实现相反**：`GitTools.java:129-130` 写「会自动**排除**敏感文件与超过 5MB 的文件」，实际是任一路径命中即**整次拒绝**，不跳过该文件继续提其余的。模型按描述会反复重试同一个调用。
4. **三份嗅探实现已漂移**：`GitTools.looksBinary`、`GitPanelService.looksBinary`、`FileTools.isBinary`。`gitStage` 一项都没接（只看敏感名）→ 能 add 不能 commit，制造卡死暂存区。
5. **体检对象错位**：按 `repo.toplevel().resolve(file)` 判**工作区文件**大小与类型，而实际提交的是索引 blob。工作区版本与暂存版本不同时误判；文件被 `git rm` 后 `isRegularFile=false` 直接跳过（漏检）。

### 验收标准

- **A** 数据资产类（`png jpg jpeg gif webp ico bmp svg tif tiff avif pdf docx xlsx pptx doc odt ods odp ttf otf woff woff2`）≤ 10MB 可通过 `gitCommit` 通道 A、通道 B 与面板提交，单测覆盖。
- **B** 可执行/中间产物（`exe dll so dylib class jar bin o a lib obj ko node pyc pdb wasm msix dmg`）不受大小限制约束，一律硬拒，单测覆盖。
- **C** 未知扩展名回退 NUL 嗅探，命中仍拒，单测覆盖。
- **D** 三个入口判定走**同一个**方法，同一文件在三条路径上结论一致（参数化单测钉住）。
- **E** 拒绝文案给出可执行的出路（`git restore --staged <file>` / 改用通道 A 指定 paths / 用户手工提交），不只说「请手动」。
- **F** 现有 `GitToolsTest.commitRejectsBinaryFile`（`blob.bin`）、`GitPanelServiceTest.commitRejectsBinaryFile`（`blob.bin`，含 NUL）不改也应继续通过——`.bin` 落在 OPAQUE 名单，兼容存量行为。

## 改动分组

### 组 1 · 新增 `BinaryGuard`（唯一判定源）

新文件 `backend/src/main/java/top/dddpeter/himate/tools/BinaryGuard.java`（`final` 类，私有构造，纯静态）。选新类而非塞进 `FileTools`：`FileTools` 已 1233 行，且 `isSensitiveName` 被跨类复用的先例证明「独立判定类 + 静态方法」是本项目已有形态。

```java
public final class BinaryGuard {
    public enum Kind { TEXT, DATA_ASSET, OPAQUE }
    public static final long MAX_DATA_ASSET_BYTES = 10L * 1024 * 1024; // 图片/文档/字体
    public static final long MAX_OTHER_BYTES      =  5L * 1024 * 1024; // 未知类型维持原值
    static Kind classify(Path file);        // 扩展名优先，未知回退 NUL 嗅探
    public static String review(Path file); // null=放行；否则中文拒绝原因（含出路）
}
```

- `classify`：先按小写扩展名查两张静态 `Set`；都不在则读前 8KB 判 NUL（沿用现口径，常量 `SNIFF_BYTES=8192`，挪进来）。
- `review`：`!isRegularFile` → 返回 null（无法判定不拦）；`DATA_ASSET` 超 10MB 拒、其余超 5MB 拒；`OPAQUE` 直接拒；`TEXT` 放行。
- 注释里写明分档依据：数据资产进历史只影响体积，可回退；可执行物是供应链风险面，本机也不该由 agent 提。

### 组 2 · `GitTools`（补通道 B 漏检 + 修文案）

文件 `backend/src/main/java/top/dddpeter/himate/tools/GitTools.java`：

1. `checkBigOrBinary`（534–565）改为循环调 `BinaryGuard.review(target)`，删除私有 `looksBinary`（568–580）。
2. `previewStaged`（458–472）**新增**体检：把 `git diff --cached --name-status` 输出按 tab 取**最后一列**为路径（兼容 `R100\told\tnew`），逐个 `BinaryGuard.review(repo.toplevel().resolve(p))`，命中则返回 `REJECT_PREFIX + 原因`。这是本次核心修复（通道 B 此前零检查）。
3. 通道 B 拒绝文案追加出路：`git restore --staged <file>` 移出暂存区，或改用 `gitCommit` 传 paths 只提其余文件。
4. `gitStage`（80–122）**不新增拦截**（stage 可撤、改行为风险大），只在返回串追加预告：若 paths 中有 `BinaryGuard.review` 会命中的文件，附一行「X 提交时会被拦：<原因>」。避免静默卡死暂存区。
5. `@Tool` 文案（124–130）把「会自动排除敏感文件与超过 5MB 的文件」改为「任一路径命中敏感文件/超限/二进制即**整次拒绝**，不会跳过该文件继续提交其余内容」。
6. 类注释（38–41）同步新口径。

### 组 3 · `GitPanelService`（同源 + 出路文案）

文件 `backend/src/main/java/top/dddpeter/himate/service/GitPanelService.java`：

1. `vetStaged`（449–474）的 size / `looksBinary` 两段换成 `BinaryGuard.review(target)`；删除私有 `looksBinary`（477 起）；删除本地 `MAX_FILE_BYTES`（56），文案从 `BinaryGuard` 常量取。
2. 二进制与超限的拒绝文案补出路（`git restore --staged` / 通道 A / 手工提交）。
3. 类注释（27–30）与 `GitPanelController` 类注释（31–34）同步「数据资产可通过、可执行物硬拒」。

### 组 4 · 文档

- `README.md:27`（Git 工程行）：「敏感文件（`.env*`、密钥、证书）与二进制拒绝提交」→ 改为按资产分类的准确表述 + 两个大小阈值。
- `README.md` 已知限制段 Git 工具边界：补一条「二进制门禁按扩展名分类，未知扩展名回退 NUL 嗅探；数据资产上限 10MB，其余 5MB」。
- 前端**不改**：`frontend/src/components/Git/GitPanelPage.tsx:19-20` 已明确「后端拦、前端原样显示拒绝原因，不自己判一遍」，本次正好落实该设计。

## 接口与数据流

- **对外接口零变化**：六个 Git 工具的参数面、`/git/commit` 等 HTTP 接口签名全不动；只变判定结果与文案。
- **判定数据流统一为**：
  `gitCommit 通道A → isolatedIndex(verify) → checkBigOrBinary → BinaryGuard.review`
  `gitCommit 通道B → previewStaged(新增体检) → BinaryGuard.review`
  `面板 commit → vetStaged → BinaryGuard.review`
- `gitStage → 预告（只读调用 review，不拦）`。
- 现有调用方（`GitPanelController`）无需改动。

## 边界与失败处理

- **未知扩展名 + 工作区文件不存在**（被 `git rm`）：`review` 返回 null 放行。删除不增加仓库体积，不嗅探是合理的。
- **工作区版本与暂存版本不一致**：本次仍按工作区文件判大小（保持现状）。改判索引 blob 大小需 `git cat-file --batch-check`，列为 P2 不做——避免为边角场景把 diff 解析复杂度翻倍。
- **符号链接 / 目录**：`!isRegularFile` → 放行（原行为）。
- **`BinaryGuard` 读文件 IO 异常**：返回 null 放行（原 `looksBinary` 也是 `catch → false`，保持降级不炸）。
- **别人 staged 的二进制阻塞面板提交**：这是设计内的硬拒，靠文案给出 `git restore --staged` 出路解决，不放开。

## 测试

用 `mvn test -Dtest='...' -DargLine=-Djava.io.tmpdir=backend/target`，定向单类（实测单类 ≈14s），**不跑 devtest.sh、不跑全量**。

1. 新建 `BinaryGuardTest`：
   - 参数化分类表：`png/jpg/woff2/pdf/docx` → `DATA_ASSET`；`exe/so/dll/class/jar/bin/ko/pyc` → `OPAQUE`；`java/md/pom.xml` → `TEXT`；`blob`（无扩展名含 NUL）→ `OPAQUE`。
   - 大小分档：10MB+1 的 png 拒、10MB-1 的 png 放行；5MB+1 的未知类型拒。
   - `review` 对不存在路径返回 null。
2. `GitToolsTest` 新增 3 例：png（≤10MB）通道 A 提交成功；png 通道 B（先 `gitStage`）提交成功；`blob.bin` 通道 B 被拒且文案含 `restore --staged`。
3. `GitPanelServiceTest` 新增 1 例：png 面板提交成功（对照现有 `commitRejectsBinaryFile`）。
4. 存量两例 `commitRejectsBinaryFile` 不动，作为回归钉住 OPAQUE 名单。

## 风险与回滚

- 风险：`previewStaged` 新增体检后，暂存区里存在别人 staged 的二进制时会拦住原本能过的提交。缓解 = 文案给出两条出路；且这正是要修的口径不一致。
- 回滚：改动集中在 `BinaryGuard`（新文件）+ 两个服务的判定调用点，`git revert` 单个 commit 即可完全回退；无数据/无 schema 变更。

## 工作量估算

约 45–70 分钟。依据：4 个主文件改动（1 新增 + 3 修改）+ 3 个测试类；后端 `mvn -q compile`（含 Checkstyle）约 20–30s，三个定向测试类各 ≈14s。

## 执行清单

- [ ] 新建 `BinaryGuard.java`：Kind 分类 + 两张扩展名表 + NUL 兜底嗅探 + review 分档判定
- [ ] 改 `GitTools`：checkBigOrBinary 走 BinaryGuard、删除私有 looksBinary、previewStaged 补体检、修 @Tool 文案与类注释
- [ ] 改 `GitTools.gitStage`：追加「提交时会被拦」预告，不新增拦截
- [ ] 改 `GitPanelService`：vetStaged 走 BinaryGuard、删除私有 looksBinary 与本地 MAX_FILE_BYTES、文案补出路
- [ ] 同步 `GitPanelController` 与两处类注释口径
- [ ] 新建 `BinaryGuardTest`（参数化分类 + 大小分档 + 不存在路径）
- [ ] 补 `GitToolsTest` 3 例（png 通道 A / png 通道 B / bin 通道 B 被拒含出路）
- [ ] 补 `GitPanelServiceTest` 1 例（png 面板提交成功）
- [ ] 跑定向单测：BinaryGuardTest + GitToolsTest + GitPanelServiceTest，三个全绿
- [ ] 更新 README 第 27 行与已知限制段

---
<!-- HiMate plan 模式自动存档 · session 1798517115038-qnhbq1 · 2026-12-29T12:11:31 -->
