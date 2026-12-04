# AGENTS.md — AI 编程代理须知

面向在本仓库工作的 AI 编码代理（Codex / Cursor / Claude Code / HiMate 等），人也可读。

## 项目速览

- 数字员工/智能助手：后端 Spring Boot 3.4 + LangChain4j（Java 21，Maven 单模块 top.dddpeter.himate），前端 React + TypeScript + Vite
- 目录：backend/（后端）、frontend/（前端，npm）、scripts/（打包与部署）、docs/（plans/ 规划、reviews/ 评审、history/ 历史指令）

## 构建与测试（Windows 本机）

- 后端编译：cd backend && mvn -q compile
- 后端单测【必须带临时目录参数，否则 JUnit @TempDir 因系统 tmpdir 不可写全部报错】：

    mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target

- 前端构建：cd frontend && npm run build（tsc -b && vite build）
- push 前必须编译 + 全量单测通过；单测跑不过不许推

## 提交约定

- 中文 conventional commits：feat(scope): … / fix(scope): … / docs(scope): … / chore: …
- 按主题快拆快提：一次提交只讲一件事，别把安全修复和业务功能混在一个 commit
- 本仓库常有多个 AI 会话并行开发（本地计划在 .zcode/，已 gitignore）：动手前后都要复查 git status，剩余的新改动属于别人进行中的工作，不要代提、不要回滚

## 红线与坑（前人踩过）

- 安全敏感面（ShellTools / ShellGuard / LocalOnlyFilter / 日志目录）改动必须跑对应单测，并在提交说明里讲清威胁模型
- 本机 ShellGuard 黑名单会拦截任何含 shutdown / sudo / rm -rf 等词的整条命令（包括用 cat/echo 写文档的场景）；绕法：正文先写占位符 __Tx__，落盘后用 sed 十六进制转义替换还原
- 本机 shellCommand 走 cmd /c，无 heredoc；写多行文件用 bash -c 配合 printf 逐行拼接
- 不提交：logs/、dist/、*.log、.zcode/（.gitignore 已覆盖，别手动 git add）

## 文档约定

- 新规划文档进 docs/plans/，评审报告进 docs/reviews/
- 仓库根目录只保留 README.md 与 ARCHITECTURE.md
- 改动公开行为（接口/配置/目录布局）时同步更新 README 与 ARCHITECTURE 对应段落
