/**
 * HiMate Electron 外壳主进程。
 *
 * 职责（壳层全责，无其他桌面壳共存）：
 *   选空闲端口 → 清理历史孤儿 → 拉起 java sidecar → 轮询就绪 → 导航窗口
 *   → 托盘/单实例/退出回收。
 *
 * 历史备注：本壳原为 Tauri 2（WebKitGTK），因 WEBKIT_FORCE_COMPOSITING_MODE=1
 * + Wayland 下合成器空转而迁到 Electron/Chromium。后经实测证实高 CPU 的真因是
 * 前端 .chat-main 的全屏 backdrop-filter（另见 ChatWindow.scss），迁移本身并未
 * 解决该问题；Tauri 壳已彻底移除，如需查阅旧实现走 git 历史。
 */
'use strict'

const { app, BrowserWindow, Tray, Menu, nativeImage, ipcMain, shell, dialog, session } = require('electron')
const { spawn, execFile } = require('node:child_process')
const fs = require('node:fs')
const path = require('node:path')
const http = require('node:http')
const net = require('node:net')
const os = require('node:os')

// ==================== 常量（与 main.rs 对齐） ====================

/** 端口顺延起点与尝试次数：与 Tauri 版/capabilities 的 18089-18098 段一致。 */
const FIXED_PORT = 18089
const PORT_PROBE_ATTEMPTS = 10

/** 后端就绪轮询：400ms 一跳、总预算 90s（JVM 冷启动实测 2-6s，留足磁盘慢的余量）。 */
const READY_POLL_MS = 400
const READY_TIMEOUT_MS = 90_000

/** sidecar 日志超 32MB 翻一代（与 main.rs 同值）。 */
const SIDECAR_LOG_ROTATE_BYTES = 32 * 1024 * 1024

// ==================== 日志 ====================

/** 日志目录：~/.himate/logs ，与后端共用一处，排查问题不用跑两个地方。 */
function himateHome() {
  return path.join(os.homedir(), '.himate')
}

function sidecarLogPath() {
  const dir = path.join(himateHome(), 'logs')
  try {
    fs.mkdirSync(dir, { recursive: true })
  } catch {
    return null
  }
  return path.join(dir, 'desktop-sidecar.log')
}

function logLine(msg) {
  const p = sidecarLogPath()
  if (!p) return
  try {
    fs.appendFileSync(p, `${new Date().toISOString()} [electron] ${msg}\n`)
  } catch {
    /* 日志失败不影响主流程 */
  }
}

/** sidecar 日志轮转：超 32MB 翻成 .log.1（Windows 下 rename 不覆盖已存在目标，先删）。 */
function rotateSidecarLogIfNeeded(p) {
  let st
  try {
    st = fs.statSync(p)
  } catch {
    return // 首次启动文件还不存在
  }
  if (st.size < SIDECAR_LOG_ROTATE_BYTES) return
  const old = `${p}.1`
  try {
    fs.rmSync(old, { force: true })
  } catch {
    /* 忽略 */
  }
  try {
    fs.renameSync(p, old)
    logLine(`sidecar 日志超 32MB，已翻代为 ${old}`)
  } catch {
    /* 忽略 */
  }
}

/** 打开 sidecar 日志句柄（追加），失败回落到临时目录。 */
function openSidecarLog() {
  const p = sidecarLogPath() || path.join(os.tmpdir(), 'himate-desktop-sidecar.log')
  rotateSidecarLogIfNeeded(p)
  return fs.createWriteStream(p, { flags: 'a' })
}

// ==================== 资源定位 ====================

/**
 * 定位内置 JRE 与后端 jar。
 *
 * 优先级：环境变量 HIMATE_DESKTOP_JAVA/HIMATE_DESKTOP_JAR（开发期直指本机 JDK 与 jar）
 * → resources/resources/...（electron-builder 把 desktop/resources 整个目录塞进
 *   resourcesPath，保留目录名，故出现双层 resources）。
 */
function locateBackend() {
  const envJava = process.env.HIMATE_DESKTOP_JAVA
  const envJar = process.env.HIMATE_DESKTOP_JAR
  if (envJava && envJar && fs.existsSync(envJava) && fs.existsSync(envJar)) {
    return { java: envJava, jar: envJar }
  }

  // 打包模式：extraResources 把 desktop/resources 整个目录塞到 resourcesPath/resources，
  // 开发模式：直接用 desktop/resources。两种情况都是 <base>/resources/...
  const base = app.isPackaged ? process.resourcesPath : path.join(__dirname, '..')
  const resDir = path.join(base, 'resources')
  const java = process.platform === 'win32'
    ? path.join(resDir, 'runtime', 'bin', 'java.exe')
    : path.join(resDir, 'runtime', 'bin', 'java')
  const jar = path.join(resDir, 'himate-app.jar')

  if (!fs.existsSync(java)) throw new Error(`缺少内置 JRE: ${java}`)
  if (!fs.existsSync(jar)) throw new Error(`缺少后端 jar: ${jar}`)
  return { java, jar }
}

/** CDS 应用归档：jar 同目录 himate.jsa，存在才启用（不匹配时 JVM 自动回退，不会启动失败）。 */
function locateCdsArchive(jar) {
  const jsa = jar.replace(/\.jar$/i, '.jsa')
  return fs.existsSync(jsa) ? jsa : null
}

// ==================== desktop.env 解析 ====================

/**
 * 解析 resources/desktop.env（与 jar 同目录）：
 * - `KEY=VALUE` 注入环境变量
 * - `JAVA_ARGS=...` 追加 JVM 参数（置于 -jar 之前）
 * - `#` 整行注释；`#` 前有空白视为行内注释剥离（与 bash source 同规则）
 *
 * 行内注释规则不能省：曾因注释混进值导致后端 boolean 属性绑定失败起不来。
 */
function parseDesktopEnv(text) {
  const env = []
  const args = []
  let stripped = 0
  for (let line of text.split(/\r?\n/)) {
    line = line.trim()
    if (!line || line.startsWith('#')) continue
    // 行内注释：# 前一个字符是空白才截断；紧贴的 # 属于值本身（如含 # 的路径）
    const idx = line.search(/\s#/)
    if (idx >= 0) {
      const cut = line.slice(0, idx).trimEnd()
      if (cut) {
        line = cut
        stripped += 1
      }
    }
    if (line.startsWith('JAVA_ARGS=')) {
      args.push(...line.slice('JAVA_ARGS='.length).split(/\s+/).filter(Boolean))
    } else {
      const eq = line.indexOf('=')
      if (eq > 0) {
        const k = line.slice(0, eq).trim()
        const v = line.slice(eq + 1).trim()
        if (k && v) env.push([k, v])
      }
    }
  }
  return { env, args, stripped }
}

function loadDesktopEnv(jarDir) {
  let text
  try {
    text = fs.readFileSync(path.join(jarDir, 'desktop.env'), 'utf8')
  } catch {
    return { env: [], args: [] }
  }
  const parsed = parseDesktopEnv(text)
  if (parsed.stripped > 0) {
    logLine(`desktop.env 剥离 ${parsed.stripped} 处行内注释；env 文件注释请独立成行`)
  }
  return { env: parsed.env, args: parsed.args }
}

// ==================== 端口与就绪探测 ====================

/**
 * 从 18089 起顺延找空闲端口。
 * 探测用 0.0.0.0 绑定：wildcard 绑成功 = 端口完全空闲，后端绑 127.0.0.1 或 0.0.0.0 都起得来。
 * 段内全占则明确报错——随机端口对外部集成不可预期。
 */
async function pickPort() {
  for (let offset = 0; offset < PORT_PROBE_ATTEMPTS; offset += 1) {
    const port = FIXED_PORT + offset
    const free = await new Promise((resolve) => {
      const srv = net.createServer()
      srv.once('error', () => resolve(false))
      srv.once('listening', () => srv.close(() => resolve(true)))
      srv.listen(port, '0.0.0.0')
    })
    if (free) return port
    logLine(`端口 ${port} 被占用，顺延下一个`)
  }
  throw new Error(`端口 ${FIXED_PORT}–${FIXED_PORT + PORT_PROBE_ATTEMPTS - 1} 均被其他程序占用`)
}

/** 探测 /api/v1/himate/runtime/ready，回 200 即就绪。 */
function readyOnce(port) {
  return new Promise((resolve) => {
    const req = http.get(
      { host: '127.0.0.1', port, path: '/api/v1/himate/runtime/ready', timeout: 2000 },
      (res) => {
        res.resume()
        resolve(res.statusCode === 200)
      },
    )
    req.on('error', () => resolve(false))
    req.on('timeout', () => {
      req.destroy()
      resolve(false)
    })
  })
}

/**
 * 轮询就绪，同时盯 sidecar 进程本身：JVM 起不来（坏 jar/端口冲突）时快速失败并带回退出码，
 * 不让用户对着启动画面傻等满超时。
 */
async function waitBackendReady(port, child) {
  const deadline = Date.now() + READY_TIMEOUT_MS
  let exited = null
  child.once('exit', (code, signal) => {
    exited = { code, signal }
  })
  while (Date.now() < deadline) {
    if (exited) return { state: 'died', ...exited }
    if (await readyOnce(port)) return { state: 'ready' }
    await new Promise((r) => setTimeout(r, READY_POLL_MS))
  }
  return { state: 'timeout' }
}

// ==================== 孤儿清理 ====================

/**
 * 清理历史孤儿 sidecar：壳异常退出时退出钩子不触发，留下的 JVM 一直占端口段。
 *
 * 判据三条齐备才算孤儿（与 orphan.rs 同口径）：命令行含 himate-app.jar、
 * 参数在桌面端口段内、父进程已死（ppid=1）。发 SIGTERM 让它走 shutdown hook
 * 正常收尾，不用 SIGKILL——避免丢未落盘状态。
 */
function reapStaleOrphans() {
  if (process.platform !== 'linux') return // /proc 扫描仅 Linux
  let pids
  try {
    pids = fs.readdirSync('/proc').filter((n) => /^\d+$/.test(n))
  } catch {
    return
  }
  const killed = []
  for (const pid of pids) {
    if (pid === String(process.pid)) continue
    let cmdline
    let stat
    try {
      cmdline = fs.readFileSync(`/proc/${pid}/cmdline`, 'utf8')
      stat = fs.readFileSync(`/proc/${pid}/stat`, 'utf8')
    } catch {
      continue
    }
    if (!cmdline.includes('himate-app.jar')) continue
    const portMatch = /--server\.port=(\d+)/.exec(cmdline.replace(/\0/g, ' '))
    if (!portMatch) continue
    const port = Number(portMatch[1])
    if (port < FIXED_PORT || port >= FIXED_PORT + PORT_PROBE_ATTEMPTS) continue
    // stat 第 4 字段是 ppid；注意 comm 可能带空格，从最后一个 ')' 之后切
    const after = stat.slice(stat.lastIndexOf(')') + 2).split(/\s+/)
    const ppid = Number(after[1])
    if (ppid !== 1) continue // 父进程还活着，不是孤儿
    try {
      process.kill(Number(pid), 'SIGTERM')
      killed.push({ pid, port })
    } catch {
      /* 权限或已退出，忽略 */
    }
  }
  if (killed.length) {
    for (const o of killed) logLine(`清理孤儿 sidecar: pid=${o.pid} port=${o.port}`)
    // 给 JVM 收尾时间（shutdown hook 落盘 + 释放端口）；真赖着不走的由 pickPort 顺延兜底
    return new Promise((r) => setTimeout(r, 1500))
  }
  return Promise.resolve()
}

// ==================== 后端进程 ====================

/** 当前 sidecar 子进程句柄（单例）。 */
let backendChild = null

/** 拉起 java sidecar。参数顺序有讲究：JVM 参数必须在 -jar 之前，程序参数在 -jar 之后。 */
function spawnSidecar(java, jar, port) {
  const jarDir = path.dirname(jar)
  const { env, args } = loadDesktopEnv(jarDir)
  const extraArgs = [...args]

  // 减少启动期 /tmp 写入（hsperfdata）；用户已在 desktop.env 显式指定则不重复注入
  if (!extraArgs.some((a) => a.startsWith('-XX:+PerfDisableSharedMem'))) {
    extraArgs.push('-XX:+PerfDisableSharedMem')
  }
  const jsa = locateCdsArchive(jar)
  if (jsa) {
    logLine(`启用 CDS 归档: ${jsa}`)
    extraArgs.push('-XX:SharedArchiveFile', jsa)
  }
  if (env.length || extraArgs.length) {
    logLine(`应用 desktop.env：${env.length} 项环境配置 / ${extraArgs.length} 个 JVM 参数`)
  }

  const logStream = openSidecarLog()
  const childEnv = {
    ...process.env,
    SERVER_ADDRESS: '127.0.0.1',
    ...Object.fromEntries(env),
  }
  // 父进程守卫：把 shell pid 告诉后端，壳被强杀/崩溃/SIGHUP 时后端自查父死而自行收尾。
  // 必须放在 desktop.env 之后设置——env 文件里的同名项不能静默关掉守卫。
  childEnv.HIMATE_PARENT_PID = String(process.pid)
  childEnv.HIMATE_PARENT_WATCH_ENABLED = 'true'

  const argv = [...extraArgs, '-jar', jar, `--server.port=${port}`]
  logLine(`spawn: "${java}" ${extraArgs.join(' ')} -jar "${jar}" --server.port=${port}`)

  const child = spawn(java, argv, {
    cwd: jarDir, // 对齐 jar+bat 版的 cd %~dp0
    env: childEnv,
    stdio: ['ignore', 'pipe', 'pipe'],
    // 独立进程组：退出时用 kill(-pid) 连子进程一起收，避免只杀父留孤儿 JVM
    detached: process.platform !== 'win32',
  })
  child.stdout.pipe(logStream)
  child.stderr.pipe(logStream)
  child.on('exit', (code, signal) => logLine(`sidecar 退出 code=${code} signal=${signal}`))
  return child
}

/**
 * 回收 sidecar：先 SIGTERM 整组，2 秒内不退再 SIGKILL。
 * 必须杀整棵进程树——只杀父进程会留孤儿（JVM 的 GC/编译线程仍在）。
 */
function reapBackend(why) {
  const child = backendChild
  if (!child) return
  backendChild = null
  logLine(`回收 sidecar（${why}）pid=${child.pid}`)
  try {
    if (process.platform === 'win32') {
      execFile('taskkill', ['/pid', String(child.pid), '/T', '/F'], () => {})
    } else {
      // 负 pid = 整个进程组
      process.kill(-child.pid, 'SIGTERM')
      setTimeout(() => {
        try {
          process.kill(-child.pid, 'SIGKILL')
        } catch {
          /* 已退出 */
        }
      }, 2000)
    }
  } catch {
    try {
      child.kill('SIGKILL')
    } catch {
      /* 已退出 */
    }
  }
}

// ==================== 窗口与托盘 ====================

let mainWindow = null
let tray = null
/** 真正退出标记：区分「点 X 隐藏」与「菜单退出」。 */
let quitting = false
/** minimized 启动（开机自启）：窗口不亮、就绪后只驻托盘。必须在 createWindow 之前定值。 */
let minimizedStart = false

const TRAY_HINT_SENTINEL = () => path.join(himateHome(), '.tray-hint-shown')

/** 首次隐藏到托盘时提示一次（sentinel 落 ~/.himate，去重优先，失败也不反复骚扰）。 */
function notifyTrayHintOnce() {
  try {
    if (fs.existsSync(TRAY_HINT_SENTINEL())) return
    fs.writeFileSync(TRAY_HINT_SENTINEL(), '1')
    tray?.displayBalloon?.({
      title: 'HiMate',
      content: '已最小化到系统托盘，后台继续运行；点托盘图标可回到窗口',
    })
    logLine('首次托盘提示已处理')
  } catch {
    /* 通知失败不影响主流程 */
  }
}

/**
 * 解析图标资源路径：打包/开发双分支。
 *
 * 打包后：extraResources 把 build/icons/512x512.png 拷到 resourcesPath/icon.png。
 * 仓库内的源码路径（build/ 等）都不在 asar 的 files 白名单里，
 * 用 __dirname 相对路径取图必然拿空 → 托盘与窗口显示为空白（本次图标失效根因之一）。
 * 开发模式：直接读 desktop/build/icons/ 下的规范图标。
 *
 * @param {number} size 期望边长，用于挑选最接近的尺寸
 */
function iconPath(size = 512) {
  if (app.isPackaged) {
    return path.join(process.resourcesPath, 'icon.png')
  }
  const dir = path.join(__dirname, '..', 'build', 'icons')
  const candidate = path.join(dir, `${size}x${size}.png`)
  if (fs.existsSync(candidate)) return candidate
  // 尺寸不全时回落到目录里最大的一张
  try {
    const pngs = fs.readdirSync(dir).filter((f) => /^\d+x\d+\.png$/.test(f))
    if (pngs.length) {
      pngs.sort((a, b) => parseInt(b, 10) - parseInt(a, 10))
      return path.join(dir, pngs[0])
    }
  } catch {
    /* 目录不存在，交给调用方兜底 */
  }
  return path.join(dir, '512x512.png')
}

/** 读取图标；文件缺失时返回空图并留日志（不抛异常，托盘仍可创建只是无图）。 */
function loadIcon(size) {
  const p = iconPath(size)
  if (!fs.existsSync(p)) {
    logLine(`图标缺失: ${p}（托盘/窗口将无图标）`)
    return nativeImage.createEmpty()
  }
  return nativeImage.createFromPath(p)
}

function showMainWindow() {
  if (!mainWindow) {
    logLine('showMainWindow: main window NOT FOUND')
    return
  }
  if (mainWindow.isMinimized()) mainWindow.restore()
  mainWindow.show()
  mainWindow.focus()
  logLine('showMainWindow: done')
}

function setupTray() {
  // Linux 托盘图标按 22-32px 显示，给大图会被缩但更耐高 DPI
  const icon = loadIcon(32)
  tray = new Tray(icon)

  tray.setToolTip('HiMate')
  tray.setContextMenu(
    Menu.buildFromTemplate([
      { label: '显示 HiMate', click: () => showMainWindow() },
      { type: 'separator' },
      {
        label: '退出 HiMate',
        click: () => {
          quitting = true
          app.quit()
        },
      },
    ]),
  )
  // 左键单击恢复窗口（右键仍弹菜单，由 setContextMenu 决定平台行为）
  tray.on('click', () => showMainWindow())
}

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1280,
    height: 840,
    minWidth: 960,
    minHeight: 640,
    title: 'HiMate',
    // 立即显示：启动过渡页是用户对「点了图标有反应」的唯一反馈。
    // 曾经 show:false + 等后端就绪才 show()，导致「不显示过渡页」（2026-12-29 实机反馈）——
    // 其实创建窗口本身就在就绪之后，过渡页从未有过展示窗口（win32 直接加载主界面也一样）。
    // minimized（开机自启）才保持隐藏，就绪后驻留托盘不扰人。
    show: !minimizedStart,
    icon: loadIcon(512),
    webPreferences: {
      // 走 IPC 桥接层：页面里的 window.__TAURI__.core.invoke 由 preload 提供
      preload: path.join(__dirname, 'preload-web.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false, // preload 需要 require('electron') 才能取到 ipcRenderer
      webviewTag: false,
    },
  })

  // 兜底页：本地 dist/index.html（最小主题令牌集 + 主题化首帧）
  // 注意用 __dirname 定位（打包后在 asar 内），不能依赖 cwd
  const fallback = path.join(__dirname, '..', 'dist', 'index.html')
  if (fs.existsSync(fallback)) {
    mainWindow.loadFile(fallback)
  } else {
    logLine(`警告：启动过渡页缺失 ${fallback}，窗口将短暂空白`)
  }

  // 点 X 不退出：隐藏到托盘，后端继续后台跑；真正退出走托盘菜单
  mainWindow.on('close', (e) => {
    if (quitting) return
    e.preventDefault()
    mainWindow.hide()
    logLine('X close: preventDefault + hide done')
    // 首次提示延迟 3 秒发（真机实测立刻发会拖慢 hide）
    setTimeout(() => notifyTrayHintOnce(), 3000)
  })

  mainWindow.on('closed', () => {
    mainWindow = null
  })
}

/** 亮窗（唯一入口）：minimized 启动时只驻留托盘不亮窗。
 *  各处（就绪/失败/定位失败）统一走这里，避免出现「一处 show 一处不 show」的不一致。 */
function revealWindow() {
  if (!mainWindow || minimizedStart) return
  mainWindow.show()
  mainWindow.focus()
}

// ==================== IPC（对应 Tauri 的两个 #[tauri::command]） ====================

/** 外链打开：协议白名单 http/https/mailto，mailto:// 双斜杠归一化为 mailto:。 */
ipcMain.handle('himate:open_external', async (_e, url) => {
  const trimmed = String(url || '').trim()
  const lower = trimmed.toLowerCase()
  if (!(lower.startsWith('http://') || lower.startsWith('https://') || lower.startsWith('mailto:'))) {
    throw new Error(`不支持的链接协议: ${trimmed}`)
  }
  const normalized = lower.startsWith('mailto://') ? `mailto:${trimmed.slice('mailto://'.length)}` : trimmed
  await shell.openExternal(normalized)
})

/** 另存为：弹系统保存对话框，把页面带来的 base64 字节写盘。返回 null = 用户取消。 */
ipcMain.handle('himate:save_file_as', async (_e, fileBase64, fileName) => {
  const bytes = Buffer.from(String(fileBase64 || ''), 'base64')
  if (!bytes.length) throw new Error('文件内容为空')
  // 文件名只做对话框默认建议：剥掉非法字符，别让怪名字把保存搞挂
  const suggested = String(fileName || 'file')
    .replace(/[/\\:*?"<>|]/g, '_')
    .trim() || 'file'
  const picked = await dialog.showSaveDialog(mainWindow ?? undefined, { defaultPath: suggested })
  if (picked.canceled || !picked.filePath) {
    logLine('另存为：用户取消')
    return null
  }
  fs.writeFileSync(picked.filePath, bytes)
  logLine(`另存为完成: ${picked.filePath}（${bytes.length} 字节）`)
  return picked.filePath
})

// ==================== 启动流程 ====================

async function bootstrap(minimized) {
  minimizedStart = !!minimized
  if (minimized) logLine('minimized start: 后端就绪前窗口保持隐藏，就绪后驻留托盘')

  // 先把窗口和过渡页立起来：用户点图标后立刻有反应（此前窗口要等后端就绪才创建，
  // 过渡页实际从未显示过 —— 2026-12-29 实机反馈「不显示过渡页面」的真因）。
  createWindow()
  setupTray()

  let java
  let jar
  try {
    ;({ java, jar } = locateBackend())
  } catch (e) {
    logLine(`定位后端失败: ${e.message}`)
    dialog.showErrorBox('HiMate 启动失败', String(e.message))
    return
  }

  // 清孤儿必须先于选端口：孤儿还占着 18089 起的端口，先清理才能拿回首选端口
  await reapStaleOrphans()

  let port
  try {
    port = await pickPort()
  } catch (e) {
    logLine(`选端口失败: ${e.message}`)
    dialog.showErrorBox('HiMate 启动失败', String(e.message))
    return
  }

  backendChild = spawnSidecar(java, jar, port)
  const result = await waitBackendReady(port, backendChild)

  if (result.state === 'ready') {
    logLine(`后端就绪 port=${port}，导航主窗口`)
    await mainWindow.loadURL(`http://127.0.0.1:${port}`)
    revealWindow()
  } else {
    const why = result.state === 'died'
      ? `后端进程提前退出（code=${result.code} signal=${result.signal}）`
      : `后端启动超时（${READY_TIMEOUT_MS / 1000}s）`
    logLine(`${why}，亮窗并提示（日志见 ${sidecarLogPath()}）`)
    revealWindow()
    dialog.showErrorBox('HiMate 启动失败', `${why}\n\n日志：${sidecarLogPath()}`)
  }
}

// ==================== 应用生命周期 ====================

/** 中文应用菜单。
 *
 * 不设 setApplicationMenu 时 Electron 会装一份英文默认菜单（File/Edit/View/Window/Help），
 * 系统 locale 为 en-US 时这就是用户看到的英文来源。菜单项走 role 让 Electron 自动接管
 * 行为与快捷键（不手写 accelerator，避开各平台差异）。
 * 桌面端主要靠页面内 UI 操作，菜单只保留基础能力与排查入口。
 */
function buildAppMenu() {
  return Menu.buildFromTemplate([
    {
      label: '文件',
      submenu: [{ role: 'quit', label: '退出 HiMate' }],
    },
    {
      label: '编辑',
      submenu: [
        { role: 'undo', label: '撤销' },
        { role: 'redo', label: '重做' },
        { type: 'separator' },
        { role: 'cut', label: '剪切' },
        { role: 'copy', label: '复制' },
        { role: 'paste', label: '粘贴' },
        { role: 'selectAll', label: '全选' },
      ],
    },
    {
      label: '视图',
      submenu: [
        { role: 'reload', label: '重新加载' },
        { role: 'forceReload', label: '强制重新加载' },
        { type: 'separator' },
        { role: 'resetZoom', label: '实际大小' },
        { role: 'zoomIn', label: '放大' },
        { role: 'zoomOut', label: '缩小' },
        { type: 'separator' },
        { role: 'togglefullscreen', label: '全屏' },
        { role: 'toggleDevTools', label: '开发者工具' },
      ],
    },
    {
      label: '窗口',
      submenu: [
        { role: 'minimize', label: '最小化' },
        { role: 'close', label: '关闭到托盘' },
      ],
    },
    {
      label: '帮助',
      submenu: [
        {
          label: '显示数据目录',
          click: () => {
            shell.openPath(himateHome()).catch((e) => logLine(`打开数据目录失败: ${e.message}`))
          },
        },
        {
          label: '显示运行日志',
          click: () => {
            const log = path.join(himateHome(), 'logs', 'himate.log')
            if (fs.existsSync(log)) shell.showItemInFolder(log)
            else dialog.showMessageBox({ message: '日志文件尚未生成', detail: log, type: 'info' })
          },
        },
      ],
    },
  ])
}

// 单实例：二次启动只亮已有窗口，不起第二套后端（否则端口段白耗一个）
if (!app.requestSingleInstanceLock()) {
  app.quit()
} else {
  // 应用名与桌面文件名必须与 .desktop 里的 StartupWMClass 一致，
  // 否则 GNOME dock 认不出窗口属于哪个启动器 → 显示通用图标而不是 HiMate 图标
  app.setName('HiMate')
  if (process.platform === 'linux') {
    app.setDesktopName('himate.desktop')
  }

  app.on('second-instance', () => showMainWindow())

  // Linux：Wayland 下让 Chromium 自选后端（不强制 X11，也不强制 GPU 合成）
  if (process.platform === 'linux') {
    app.commandLine.appendSwitch('ozone-platform-hint', 'auto')
  }

  // 界面语言固定中文：Chromium 默认按系统 locale 走 en-US，导致菜单等原生控件全英文
  // （2026-12-29 实机反馈）。这里把 locale 钉到 zh-CN，并显式装一份中文菜单——
  // 不依赖系统 locale，跨机行为一致。
  app.commandLine.appendSwitch('lang', 'zh-CN')
  Menu.setApplicationMenu(buildAppMenu())

  app.whenReady().then(() => {
    // 放行麦克风/摄像头这类不需要的权限，其余保持默认拒绝（页面只用 fetch 与 SSE）
    session.defaultSession.setPermissionRequestHandler((_wc, _perm, cb) => cb(false))
    bootstrap(app.commandLine.hasSwitch('minimized'))
  })

  app.on('before-quit', () => {
    quitting = true
    reapBackend('应用退出')
  })

  // 所有窗口关闭时不退出：驻留托盘（退出走菜单）
  app.on('window-all-closed', () => {
    if (quitting) app.quit()
  })

  // 未捕获异常兜底：不让后端变孤儿
  process.on('uncaughtException', (err) => {
    logLine(`uncaughtException: ${err && err.stack ? err.stack : err}`)
    reapBackend('未捕获异常')
    app.exit(1)
  })
  process.on('unhandledRejection', (err) => {
    logLine(`unhandledRejection: ${err && err.stack ? err.stack : err}`)
  })
}
