# HiMate 桌面壳：Tauri 与 Electron 并存

本目录同时存在两套桌面壳。**Electron 是当前主线**，Tauri 保留作为回滚路径。

## 壳迁移与高 CPU 问题：实测结论

迁移起因是高 CPU。**但换壳并没有解决问题**，如实记录如下，避免后来者重复踩坑。

| 阶段 | 渲染进程 CPU（静置） | 结论 |
|---|---|---|
| Tauri (WebKitGTK) | 62% | 恒定不降 |
| Electron (Chromium) | 53~56% | 恒定不降，只降约 9 点 |

两个完全不同的渲染引擎烧掉几乎相同的 CPU，说明病灶不在壳层。真正根因是前端一行 CSS：

```scss
/* frontend/src/components/Chat/ChatWindow.scss */
.chat-main {
  background-color: color-mix(in oklab, var(--color-bg) 80%, transparent);
  backdrop-filter: blur(16px);   /* ← 元凶 */
}
```

`.chat-main` 是**全屏主聊天区**，它的背景是 `body` 上 `background-attachment: fixed`
的整屏极光渐变。给一个全屏元素加 `backdrop-filter` 意味着：**每一帧都要对整屏做一次
16px 高斯模糊**，且极光是 fixed 定位，滚动/重绘时模糊结果无法复用。WebKit 与 Chromium
在这条路径上的开销都是灾难级的，静置时也不例外。

**排除过的假设**（都不是主因）：
- `WEBKIT_FORCE_COMPOSITING_MODE` 在 Wayland 下的合成器行为 —— 改 Electron 后依旧 53%
- CSS 无限动画（17 处）—— 关掉全部动画后仅从 62% 降到 51%
- Java 后端 —— 全程仅 3%
- 消息体积 / React 重渲染 —— 静默期无 SSE 推送，CPU 仍恒定
- Tauri Rust 侧常驻循环 —— 就绪检查后立即退出

**修法**：移除 `.chat-main` 的 `backdrop-filter`，玻璃感由半透明底色 + 极光自身色彩承担。
弹层类的小面积 blur（`FilePreview` / `Lightbox` / `ShortcutsHelp`，都是打开时才渲染）
可以保留；侧栏遮罩的 `blur(2px)` 只在侧栏展开时存在，也可保留。

**教训**：给全屏或大面积元素加 `backdrop-filter`，等于给每一帧加一次全屏高斯模糊。
要玻璃质感就在小面积浮层上用，主内容区一律不用。

## 目录结构

```
desktop/
├── electron/                 # Electron 主进程（当前主线）
│   ├── main.js               # 选端口/拉后端/窗口/托盘/单实例/退出回收
│   └── preload-web.js        # 桥接层：暴露 window.__TAURI__.core.invoke
├── build/icons/              # 规范图标集 16~512px（Electron 用）
├── resources/                # jar + himate.jsa + jlink runtime（构建产物）
├── dist/                     # 兜底页 index.html（就绪前的启动画面）
├── package.json              # Electron 打包配置（build 段）
├── build-deb-electron.sh     # ← 当前构建入口
│
└── src-tauri/                # Tauri 壳（保留回滚，不参与 Electron 构建）
    ├── src/main.rs           # 原壳源码：端口/后端/托盘/孤儿清理
    ├── Cargo.toml
    ├── tauri.conf.json
    ├── icons/                # 原始图标集（含 Windows/macOS 格式）
    └── capabilities/         # Tauri ACL（Electron 无此概念）

desktop/build-deb.sh          # Tauri 构建脚本（回滚用，勿用于 Electron）
desktop/release.sh            # Tauri 发版脚本
desktop/deploy-local.ps1      # Windows MSI 部署（Tauri）
```

## 构建命令

### Electron（当前主线）

```bash
# 打 deb
bash desktop/build-deb-electron.sh

# 打 deb 并安装
bash desktop/build-deb-electron.sh --install

# 开发模式直接跑（需 desktop/resources 已就绪）
cd desktop && npm run electron
```

产物：`desktop/release/hi-mate_<版本>_amd64.deb`

### Tauri（回滚路径）

```bash
bash desktop/build-deb.sh --install
```

## 版本号同步

改版本时以下五处要一起改，否则探活校验会失败：

| 文件 | 字段 |
|---|---|
| `desktop/package.json` | `version` |
| `backend/pom.xml` | `<version>`（`/runtime/ready` 返回此值） |
| `desktop/src-tauri/tauri.conf.json` | `version` |
| `desktop/src-tauri/Cargo.toml` | `version` |
| `ARCHITECTURE.md` | 文档里的版本引用 |

核验：`curl -s http://localhost:18089/api/v1/himate/runtime/ready`

## 图标（踩过的坑）

图标必须满足三个条件，缺一个就出现「托盘/dock/应用墙空白」：

1. **多尺寸齐全**：`build/icons/` 下要有 16/32/48/64/128/256/512 七种。
   只给 512 一张时，dock 在 48px 槽位取不到合适尺寸会回落通用图标。
2. **权限是 644**：electron-builder 原样继承源文件权限。源图曾是 `600`，
   装进 `/usr/share/icons` 后普通用户（桌面环境）读不到 → 全空白。
3. **`.desktop` 里的 `Icon=` 与 `StartupWMClass` 对得上**：
   - `Icon=himate` → 必须有 `/usr/share/icons/hicolor/*/apps/himate.png`
   - `StartupWMClass` 要与 `app.setName('HiMate')` 一致，否则 dock 认不出窗口归属

重新生成图标集（源图 512×512）：

```bash
cd desktop
mkdir -p build/icons
for s in 16 32 48 64 128 256 512; do
  convert src-tauri/icons/icon.png -resize ${s}x${s} -strip build/icons/${s}x${s}.png
done
chmod 644 build/icons/*.png
```

`build-deb-electron.sh` 已内置产物自检：会列出 deb 内的图标文件与权限，
权限不对会告警。

## 包名与安装路径

- deb 包名：`hi-mate`（与 Tauri 版一致，避免两包并存时 `/usr/bin/himate` 文件冲突）
- 安装路径：`/opt/HiMate/`
- 可执行入口：`/usr/bin/himate`
- 桌面入口：`/usr/share/applications/himate.desktop`

**从 Tauri 版切到 Electron 版时，先卸掉旧包**，否则 dpkg 会因文件冲突拒绝安装：

```bash
sudo dpkg -r hi-mate        # 或旧名 himate-desktop
```

## 前端为什么不用改

前端只有两处调用桌面壳能力，都用 `window.__TAURI__.core.invoke`：

- `frontend/src/components/Chat/MarkdownContent.tsx` — 打开外链
- `frontend/src/components/Chat/FilePreview.tsx` — 另存为

`electron/preload-web.js` 在 `contextIsolation` 下用 `contextBridge` 注入同签名的
`window.__TAURI__.core.invoke`，把命令名映射到 `ipcMain.handle`。白名单只放这两个命令，
未登记的一律拒绝。所以迁移壳层不动业务代码。

## 回滚到 Tauri

```bash
git checkout backup/tauri-main-20261229 -- desktop/src-tauri
bash desktop/build-deb.sh --install
```
