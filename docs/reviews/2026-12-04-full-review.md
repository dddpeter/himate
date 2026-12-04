# 代码评审报告：2026-12-04 全量变更

- **评审范围**：54ac3f0..78e3fef（14 提交，94 文件，+8394 行）
- **评审方式**：逐提交全量 diff 走读 + 关键链路（Shell 执行链 / MCP 热加载 / 日志重定位 / 记忆配置 / 流式广播 / 前端持久化）源码精读
- **总评**：功能完成度与工程质量不俗（工具门禁三层设计、热重载原子替换、日志回滚顺序、前端 keepalive 兜底都是老江湖手笔），但有 2 个阻塞级安全问题必须修完才可发布。

---

## 阻塞（必须修复再合入）

### 1. 管理端点零鉴权 + 0.0.0.0 监听 → 局域网三步 RCE

- **位置**：backend/src/main/resources/application.yml（server.port: 8080，未配置 server.address）；ShellController / McpController / SkillController / RuntimeController / MemoryController 全部端点
- **问题**：所有 /api/v1/himate/** 管理端点无任何认证，且服务监听全部网卡（pom 无 spring-boot-starter-security）
- **原因与影响**：同网段任意设备可依次：PUT /tools/shell/enabled 置 true → PUT /tools/shell/mode 置 auto → 发一条聊天消息让模型调 ShellTools.executeCommand 执行任意命令。黑名单正则拦不住无害化编码的 payload；日志目录接口还能写任意路径。这是把三层门禁的钥匙挂在了大门外。
- **修改示例**（application.yml）：

    server:
      port: 8080
      address: 127.0.0.1   # 本机管理工具，不对外

- **修改示例**（兜底 Filter）：

    // 非本机来源直接 403（HandlerInterceptor 亦可）
    if (!request.getRemoteAddr().equals("127.0.0.1")) {
        response.sendError(403);
        return;
    }

### 2. 目录白名单用 Path.startsWith 裸前缀比较 → 路径约束被绕过

- **位置**：ShellSettings.resolveCwd() / isAllowed()；同根因：HiMateService.safeImagePath()（存量代码，但本次视觉功能放大了暴露面）
- **问题**：对「前缀相同+分隔符差异」的兄弟目录（如 C:\Users 与 C:\Users-x）存在误判面，跨盘/相对路径混用时可穿越
- **原因与影响**：模型指定 cwd 为 C:\Users-x\evil，若白名单含 C:\Users，本应拒绝的目录被放行——白名单是 shell 执行信任链的根，根被击穿则 confirm 模式的语义也被削弱。
- **修改示例**（先归一化再段级比较）：

    private static boolean under(Path real, Path dir) {
        Path r = real.toAbsolutePath().normalize();
        Path d = dir.toAbsolutePath().normalize();
        return r.startsWith(d);  // 两侧都 normalize 后再比较
    }


---

## 建议（强烈建议改）

### 3. ShellGuard 黑名单可被编码绕过，虚假安全感

- **位置**：ShellGuard 内置正则
- **问题**：cmd /c 下变量拼接、引号拆分、forfiles、certutil -urlcache 等手法全部穿透；sudo 规则在 Windows 上无效、shutdown 规则误伤合法用法
- **原因与影响**：给模型和用户的「危险命令会被拒绝」承诺名不副实；auto 模式下被上游诱导的破坏性命令可落地。
- **修改示例**：改 allowlist + 限位（默认仅放行 git/mvn/dir/type 等固定前缀）；至少把 auto 模式切换加二次确认。文档措辞同步降级为「黑名单仅为辅助」。

### 4. ProcessBuilder 未清空环境变量 → 子进程继承完整父环境

- **位置**：ShellTools.run()
- **问题**：父进程 env 里的 OPENVIKING_API_KEY、SENSENOVA_API_KEY 等凭证全部暴露给模型发起的任意子进程
- **原因与影响**：提示词注入或恶意 MCP 返回内容可诱导模型读环境变量，凭证经聊天流泄露。
- **修改示例**：

    ProcessBuilder pb = new ProcessBuilder(shellCommand(command))
            .directory(workDir.toFile());
    var env = pb.environment();
    env.clear();
    env.put("PATH", os.contains("win") ? "C:\\Windows\\System32" : "/usr/bin:/bin");

### 5. ShellConfirmService.done 非线程安全且从不清理

- **位置**：ShellConfirmService（LinkedHashMap done 字段）
- **问题**：await() 的 finally 在工具线程写、request() 在另一线程写，并发写可能数据错乱；done 无读取方，纯粹累积
- **修改示例**：done 若确无消费方 → 直接删除；确要保留回执 → ConcurrentLinkedDeque + 限长。

### 6. 日志目录切换可指向任意本机目录

- **位置**：RuntimeController.setLogDir → LogDirSettings.save
- **问题**：仅校验「是目录且可写」，不限制范围；配合阻塞项 1 的网络暴露，可借此做任意路径可写探测
- **修改示例**：限定在 ~/.himate/** 与用户目录子树内，或至少拒绝系统目录前缀。

### 7. 前端标题升级存在丢回包竞态

- **位置**：frontend/src/stores/chatStore.ts upgradeSessionTitle
- **问题**：PUT /sessions/{id}/meta 与 generateSessionTitle 落库无序竞争，LLM 标题可能被后到的 meta 覆盖
- **原因与影响**：偶发「标题还是首句截断」，刷新后自愈，非致命。
- **修改示例**：服务端 sessions 表加 title_source 列做幂等标记根治；客户端先判断现标题仍为兜底值再回写。


---

## 提示（可选优化）

### 8. DbConfig.initSchema 裸 catch 吞迁移错误

- **位置**：DbConfig 五连 ALTER TABLE
- **问题**：除「列已存在」外，磁盘满、库锁等真实故障也被静默吞掉
- **修改示例**：捕获后检查异常消息含 duplicate column 才忽略，否则 log.warn 留痕。

### 9. 共享记忆 apiKey 明文落 SQLite

- **位置**：SharedMemorySettings.save（mapper.writeValueAsString 含 apiKey）
- **问题**：「不落日志」做到了，但明文入库；库文件随 data/ 目录可被整库拷走
- **修改示例**：至少文档标注；进阶用机器绑定密钥加密后落库。

### 10. stop.bat 按 himate.jar 宽匹配杀进程

- **位置**：scripts/package/stop.bat
- **问题**：-notmatch target 排除了 dev 实例，但其他目录若也部署 himate.jar 会被误杀
- **修改示例**：匹配改为完整安装路径（由 config.bat 注入 CommandLine -like 限定安装目录）。

### 11. StreamHub.ensureParagraphBreak 补换行只入缓冲

- **位置**：StreamHub
- **问题**：已接入观看窗口的 replayBuffer 与实际收到内容有 1 字节偏差，join 重放与实时流衔接处可能排版跳变
- **修改示例**：可接受则加注释说明；否则补分隔时向旧订阅者补发一个 text 事件。

### 12. CORS 白名单含 e-hqins.com 通配且 allowCredentials=true

- **位置**：CorsConfig
- **问题**：与阻塞项 1 叠加，员工浏览器访问被注入子域可触发管理 API（无 CSRF 防护）
- **修改示例**：绑定 127.0.0.1 后自动缓解；未来上服务端鉴权时同步给写操作加 CSRF token。


---

## 需要确认的上下文

1. logback-spring.xml 的 ERROR_FILE appender 重定位兼容性（评审时控制台输出被截断未逐字验证；LogbackRelocatorTest 172 行测试已覆盖，风险低）。
2. stop.bat 是否存在多目录部署场景（影响提示 10 的处理优先级）。

## 合入建议

这轮 14 条提交真正的硬伤只有「管理面零鉴权 + 监听未绑回环」和「startsWith 前缀校验」两个，都是一处小改就能根治的病根，其余并发与资源细节属于锦上添花。修完阻塞项 1、2（建议顺带 3、4）即可合入发布；架构分层、测试覆盖（新增 18 个测试类）、降级路径设计在同类项目里算上乘。
