# 移除会话自动切换逻辑

## 问题描述

桌面端软件刷新后，前端会强制跳转到服务端记录的 `activeSessionId` 对应的会话，导致用户刷新页面时无法保持当前会话状态。

**触发代码**：`frontend/src/stores/chatStore.ts` 初始化逻辑（行 592-596）

```typescript
const serverActive = await getConfig('activeSessionId')
if (serverActive && serverActive !== get().sessionId && merged.some((s) => s.id === serverActive)) {
  // 跨浏览器定位到上次活跃会话；若当前停在未发送的草稿上则一并丢弃
  set({ sessionId: serverActive, messages: loadMessages(serverActive), draft: null })
  lsSet(SESSIONS_KEY, { list: merged, activeId: serverActive })
  void hydrateFromServer(serverActive)
}
```

## 影响分析

### 优点（移除后）
- 刷新页面保持当前会话，用户体验一致
- 代码更简洁，逻辑清晰
- 减少不必要的状态变更

### 缺点（移除后）
- 失去跨浏览器/标签页同步活跃会话功能
- 多设备协作场景需手动切换会话

## 解决方案

**方案1：完全移除自动切换逻辑（推荐）**
- 直接删除上述代码块
- 改动最小，效果最直接

**方案2：仅当无会话时切换**
- 保留首次启动引导体验
- 对已有会话用户无效

**方案3：增加配置开关**
- 保留灵活性但增加复杂度
- 需要额外开发工作

## 执行步骤

### 1. 代码修改
使用 PowerShell 脚本直接修改文件：

```powershell
# 读取文件内容
$content = Get-Content "D:\code\himate\frontend\src\stores\chatStore.ts" -Raw -Encoding UTF8

# 移除自动切换代码块
$pattern = '(?s)const\s+serverActive\s*=\s*await\s+getConfig\(\'activeSessionId\'\)\s*if\s*\([^)]+\)\s*\{[^}]+\}'
$newContent = [regex]::Replace($content, $pattern, '')

# 写回文件
$newContent | Set-Content "D:\code\himate\frontend\src\stores\chatStore.ts" -NoNewline -Encoding UTF8
```

### 2. 验证修改
```bash
git diff frontend/src/stores/chatStore.ts
```
确认无 `serverActive` 相关逻辑。

### 3. 前端测试
```bash
cd frontend
npm run dev
```
刷新页面，确认会话不自动跳转。

## 验收标准

- [ ] 代码修改完成，无 `serverActive` 相关逻辑
- [ ] 前端启动正常，无编译错误
- [ ] 刷新页面后保持当前会话不变
- [ ] 会话列表和消息加载正常

## 风险与回滚

### 风险
- 跨浏览器同步功能失效
- 多标签页活跃会话状态不同步

### 回滚方法
```bash
git checkout frontend/src/stores/chatStore.ts
```

## 相关文档

- [AGENTS.md](../AGENTS.md) - 项目约定
- [README.md](../README.md) - 项目说明

## 记录人
小嗨

## 日期
2026-12-09
