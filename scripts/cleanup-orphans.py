#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
一次性孤儿清理脚本（PLAN-DURABLE-IMPROVEMENTS P1-5，治 G2 存量）。

清理对象：sessions 表里已不存在的会话残留下的数据
  1. todos               表行
  2. agent_turns         表行（approvals_json / pending_tools_json 随行一并删除）
  3. memory_checkpoints  表行
  4. {root}/memory/{safeFileName(sessionId)}.json 会话记忆文件

用法：
  python -X utf8 scripts/cleanup-orphans.py --db D:/apps/himate/data/db/himate.db          # dry-run（默认）
  python -X utf8 scripts/cleanup-orphans.py --db <db> --apply                              # 先备份再清
  python -X utf8 scripts/cleanup-orphans.py --db <db> --memory-dir <dir> --apply           # 显式指定记忆目录

安全设计：
  - 默认 dry-run：只打印计数与明细，零改动
  - --apply 前置 sqlite3 backup API 做时间戳整库备份（等价 sqlite3 .backup，WAL 快照一致）
  - 记忆 JSON 不直接删：移入同批次 quarantine 目录，误删可整体搬回
  - 文件对照复刻 FileChatMemoryStore.safeFileName（[^a-zA-Z0-9._-] → _）；*.tmp 与 .corrupt-* 备份天然不在 *.json 之列
  - 兜底护栏：sessions 表为空却存在孤儿行 → 大概率指向错库，直接中止
"""
import argparse
import os
import re
import shutil
import sqlite3
import sys
import time

ORPHAN_TABLES = ("todos", "agent_turns", "memory_checkpoints")


def safe_file_name(session_id: str) -> str:
    """复刻 FileChatMemoryStore.safeFileName 的转义规则。"""
    return re.sub(r"[^a-zA-Z0-9._-]", "_", session_id)


def derive_memory_dir(db_path: str, explicit: str | None):
    if explicit:
        return explicit if os.path.isdir(explicit) else None
    root = os.path.dirname(os.path.dirname(os.path.abspath(db_path)))
    cand = os.path.join(root, "memory")
    return cand if os.path.isdir(cand) else None


def collect_orphans(conn: sqlite3.Connection, memory_dir: str | None):
    session_ids = {row[0] for row in conn.execute("SELECT id FROM sessions")}
    table_orphans = {}
    for table in ORPHAN_TABLES:
        rows = conn.execute(
            f"SELECT session_id, COUNT(*) FROM {table}"
            " WHERE session_id NOT IN (SELECT id FROM sessions)"
            " GROUP BY session_id ORDER BY session_id"
        ).fetchall()
        table_orphans[table] = rows
    orphan_files = []
    if memory_dir:
        expected = {safe_file_name(sid) + ".json" for sid in session_ids}
        for name in sorted(os.listdir(memory_dir)):
            if name.endswith(".json") and name not in expected:
                orphan_files.append(os.path.join(memory_dir, name))
    return session_ids, table_orphans, orphan_files


def main() -> int:
    parser = argparse.ArgumentParser(description="清理会话孤儿数据（todos/agent_turns/memory_checkpoints/记忆 JSON）")
    parser.add_argument("--db", default=os.path.join(os.path.expanduser("~"), ".himate", "db", "himate.db"),
                        help="himate.db 路径（默认 ~/.himate/db/himate.db）")
    parser.add_argument("--memory-dir", default=None,
                        help="会话记忆目录（默认按库路径推导 {root}/memory，不存在则跳过文件扫描）")
    parser.add_argument("--apply", action="store_true", help="实际执行（默认 dry-run）")
    parser.add_argument("--show", type=int, default=10, help="dry-run 明细最多展示的会话数（默认 10）")
    args = parser.parse_args()

    if not os.path.isfile(args.db):
        print(f"[中止] 库文件不存在: {args.db}")
        return 2
    memory_dir = derive_memory_dir(args.db, args.memory_dir)
    if args.memory_dir and memory_dir is None:
        print(f"[中止] 指定的记忆目录不存在: {args.memory_dir}")
        return 2

    conn = sqlite3.connect(args.db)
    try:
        sessions, table_orphans, orphan_files = collect_orphans(conn, memory_dir)
        total_rows = sum(c for rows in table_orphans.values() for _, c in rows)

        print(f"库: {os.path.abspath(args.db)}")
        print(f"sessions 存量会话: {len(sessions)}")
        print(f"记忆目录: {memory_dir or '（未找到，跳过文件扫描）'}")
        for table, rows in table_orphans.items():
            print(f"  {table:<18} 孤儿行: {sum(c for _, c in rows)}（涉及 {len(rows)} 个会话）")
        print(f"  {'记忆JSON文件':<15} 孤儿文件: {len(orphan_files)}")
        print(f"合计孤儿行: {total_rows}，孤儿文件: {len(orphan_files)}")

        # 兜底护栏：sessions 全空却有孤儿行 → 几乎必然指向错库
        if not sessions and (total_rows or orphan_files):
            print("[中止] sessions 表为空却存在孤儿数据——大概率传错了库路径，请人工核查后再跑。")
            return 2

        if total_rows == 0 and not orphan_files:
            print("结论：无孤儿数据，无需清理。")
            return 0

        print("\n—— 孤儿明细（dry-run）——")
        for table, rows in table_orphans.items():
            for sid, cnt in rows[: args.show]:
                print(f"  {table:<18} {sid}  x{cnt}")
            if len(rows) > args.show:
                print(f"  {table:<18} …（其余 {len(rows) - args.show} 个会话略）")
        for path in orphan_files[: args.show]:
            print(f"  记忆JSON           {os.path.basename(path)}")
        if len(orphan_files) > args.show:
            print(f"  记忆JSON           …（其余 {len(orphan_files) - args.show} 个文件略）")

        if not args.apply:
            print("\n本次为 dry-run，未做任何改动。确认无误后加 --apply 执行。")
            return 0

        # 1) 整库备份（先于一切删除）
        stamp = time.strftime("%Y%m%d-%H%M%S")
        db_dir = os.path.dirname(os.path.abspath(args.db))
        backup_path = os.path.join(db_dir, f"himate.db.bak-{stamp}")
        with sqlite3.connect(backup_path) as target:
            conn.backup(target)
        print(f"\n已备份整库 → {backup_path}")

        # 2) 删表行（单事务，三表原子）
        with conn:
            for table in ORPHAN_TABLES:
                cur = conn.execute(
                    f"DELETE FROM {table} WHERE session_id NOT IN (SELECT id FROM sessions)"
                )
                print(f"已删除 {table} 孤儿行 {cur.rowcount} 条")

        # 3) 记忆 JSON 移入隔离目录（可整体搬回回滚）
        if orphan_files and memory_dir:
            quarantine = os.path.join(memory_dir, f"orphan-quarantine-{stamp}")
            os.makedirs(quarantine, exist_ok=True)
            for path in orphan_files:
                shutil.move(path, os.path.join(quarantine, os.path.basename(path)))
            print(f"已隔离 {len(orphan_files)} 个记忆 JSON → {quarantine}")

        # 4) 复跑核验
        _, table_orphans2, orphan_files2 = collect_orphans(conn, memory_dir)
        left = sum(c for rows in table_orphans2.values() for _, c in rows)
        print(f"\n复核：剩余孤儿行 {left}，剩余孤儿文件 {len(orphan_files2)}（应为 0）")
        print(f"回滚：库用备份 {backup_path} 覆盖；记忆文件从隔离目录搬回 {memory_dir}")
        return 0 if left == 0 and not orphan_files2 else 1
    finally:
        conn.close()


if __name__ == "__main__":
    sys.exit(main())
