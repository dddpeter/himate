---
name: loomy-skill-import
description: 把本机 agent 技能目录（C:/Users/dddpe/.agents/skills）里的 SKILL.md 技能批量导入 Loomy 技能库。用户说“导入用户目录下 agents/skills 里面的技能”“把我的技能同步到 Loomy”“再把新技能装进来”时使用。含源目录位置、Windows bash 的 HOME 坑、frontmatter 适配和逐个安装做法。
---

# 从本机 agent 技能目录导入技能到 Loomy

## 源目录

`C:/Users/dddpe/.agents/skills`（目录名带点）。用户口中的“用户目录下 agents/skills”指的是它；`C:/Users/dddpe/agents/skills` 和 `~/agents/skills` 都不存在，先按这两个之外的位置找会白跑几轮。

每个技能一个子目录，含 `SKILL.md` 和可选伴生文件：`REFERENCE.md`、`EXAMPLES.md`、`README.md`、`LICENSE.txt`、`references/`、`scripts/`、`themes/`；部分目录还有 `_meta.json`（发布元数据）。

## Windows bash 的 HOME 坑

本机 bash 里 `HOME=/home/dddpe`，并不指向 `C:/Users/dddpe`；`cd "$USERPROFILE/agents/skills"` 这类混用会直接报 No such file or directory。统一用正斜杠绝对路径 `C:/Users/dddpe/.agents/skills`。

## 一次性批量适配

用一段 `python` 脚本把整个目录转换到工作区，不要逐个手改：

- 解析原 frontmatter，取 `name` 和 `description`；缺 `description` 的跳过并在结果里报告
- 丢掉 `argument-hint`、`user-invocable` 等非 Loomy 字段，`_meta.json` 不复制
- 伴生文件和目录原样复制，保持相对路径（`scripts/`、`themes/`、`references/` 都在后续使用时有用）
- 输出到工作区内的一个总目录，如 `loomy-skills/<name>/SKILL.md`，写文件时用 `\n` 换行

## 逐个安装

对每个已转换目录调用 `loomy_config`：

```json
{"action":"skills.create","args":{"directory":"loomy-skills/<name>"}}
```

`directory` 是工作区相对路径，一次装一个；返回 `data.installed: true` 即成功。全部装完用 `{"action":"skills.installed","args":{}}` 核对名称与数量。实测 27 个技能（合计约 800 KB，最大单个 180 KB）逐个创建全部成功，体积不是障碍。

## 结果说明

- 安装后版本统一显示 `1.0.0`，原 SKILL.md 里的 `version` 字段不会保留，不要承诺版本号同步
- 装完告知用户这些技能下一轮可加载，加载和执行仍遵循原有权限