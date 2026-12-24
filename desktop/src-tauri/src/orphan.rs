//! 孤儿 sidecar 清理（Linux）：壳异常退出（SIGHUP / 崩溃 / 双开竞态）时，
//! `RunEvent::Exit` 不触发，`reap_backend` 没机会执行，先前拉起的 JVM 就成了孤儿——
//! 它继续占着 18089 起的端口段，下次启动只能一路顺延，攒几个之后端口段耗尽。
//!
//! 判据：仅当「桌面后端 jar + 桌面端口段 + 父进程已被收养」三条同时成立才杀。
//!
//! 第三条必须**正向确认父进程是 init/systemd**，而不是「父进程不是壳」——
//! 反着判会误杀：安装版由启动脚本 `sh -c ...` 拉起 JVM，父进程既不是壳也不是 init，
//! 按「不是壳就杀」会把用户正在用的另一个正常实例一起端掉（2026-12-24 实测命中）。
//!
//! 也不能按「父进程已死」判：本机实测 `/usr/lib/systemd/systemd --user` 是 subreaper，
//! 壳死后 JVM 被它收养，ppid 既不是 1、父进程也活得好好的（2026-12-24 实测 ppid=2129）。
//! 只认 init/systemd 作父，subreaper 这条路径才覆盖得到。

/// 桌面壳固定端口段（与 main.rs 的 FIXED_PORT / PORT_PROBE_ATTEMPTS 对齐）。
const PORT_LO: u16 = 18089;
const PORT_HI: u16 = 18098;
/// 桌面壳后端 jar 的特征：含 `himate` 且以 `.jar` 结尾。
///
/// 不写死 `himate-app.jar`：打包期 finalName 可能被改名，误杀会漏掉真孤儿（残留端口）。
/// 用「himate + .jar + 桌面端口段」三条同限后，「开发机上手起 himate jar」的场景由
/// 端口段挡掉（dev 常跑 8080），不会误杀。
const JAR_STEM: &str = "himate";
const JAR_SUFFIX: &str = ".jar";

/// 命令行里是否带桌面后端 jar 特征。
fn has_backend_jar(cmdline: &str) -> bool {
    if !cmdline.contains(JAR_SUFFIX) {
        return false;
    }
    cmdline
        .to_ascii_lowercase()
        .split_whitespace()
        .any(|arg| arg.contains(JAR_STEM) && arg.contains(JAR_SUFFIX))
}

/// 一条孤儿 JVM 的摘要（pid + 端口），供日志与测试使用。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Orphan {
    pub pid: u32,
    pub port: u16,
}

/// 从命令行解析端口：仅认 `--server.port=<n>` 且落在桌面端口段内。
pub fn parse_port(cmdline: &str) -> Option<u16> {
    let marker = "--server.port=";
    let start = cmdline.find(marker)? + marker.len();
    let digits: String = cmdline[start..]
        .chars()
        .take_while(|c| c.is_ascii_digit())
        .collect();
    let port: u16 = digits.parse().ok()?;
    (PORT_LO..=PORT_HI).contains(&port).then_some(port)
}

/// 父进程是否「已收养者」——init / systemd / 已消失。
///
/// 这是孤儿判定的**唯一放行条件**：壳死后 JVM 只会被 init 或 systemd（subreaper）收养，
/// 所以父进程是这两类时，说明启动它的东西已经不在了。
/// 反例（不能杀）：父是 himate 壳（正在用）、父是 sh 包装脚本或交互 shell（手动起的实例）。
pub fn parent_is_adopted(parent_cmdline: Option<&str>) -> bool {
    let Some(cmd) = parent_cmdline else {
        return true; // 父进程已不存在 = 被收养的极端形态
    };
    const ADOPTERS: [&str; 6] = ["init", "systemd", "systemd-shim", "tini", "dumb-init", "s6-svscan"];
    let Some(program) = cmd.split_whitespace().next() else {
        return false;
    };
    // comm 可能是 "tmux: server" 这类带冒号的，也兼容 /sbin/init 路径形式
    let name = program.rsplit('/').next().unwrap_or(program).trim_end_matches(':');
    ADOPTERS.contains(&name)
}

/// 判定一条 sidecar 是否属于「桌面壳孤儿后端」。
///
/// `parent_cmdline`: 父进程的 cmdline（None = 父进程已不存在），外置出来让判定不依赖
/// 真实 /proc，可单测。
pub fn is_orphan_sidecar(cmdline: &str, parent_cmdline: Option<&str>) -> Option<u16> {
    if !has_backend_jar(cmdline) {
        return None;
    }
    if !parent_is_adopted(parent_cmdline) {
        return None; // 父是壳/脚本/shell：这个 JVM 还有人管，不碰
    }
    parse_port(cmdline)
}

/// 读 `/proc/<pid>/cmdline`（\0 转空格，便于 contains 判定）。读不到返回 None。
fn read_cmdline(pid: u32) -> Option<String> {
    #[cfg(target_os = "linux")]
    {
        let raw = std::fs::read(format!("/proc/{pid}/cmdline")).ok()?;
        if raw.is_empty() {
            return None; // 内核线程/已退出：cmdline 为空
        }
        Some(String::from_utf8_lossy(&raw).replace('\0', " "))
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = pid;
        None
    }
}

/// 读 `/proc/<pid>/stat` 的 ppid。comm 可能含空格/括号，故从最后一个 ')' 之后切。
#[cfg(target_os = "linux")]
fn read_ppid(pid: u32) -> Option<u32> {
    let stat = std::fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    let after = stat.rfind(')')?;
    let rest = stat.get(after + 1..)?;
    // 该字段布局: state ppid pgrp ...
    rest.split_whitespace().nth(1)?.parse().ok()
}

#[cfg(not(target_os = "linux"))]
fn read_ppid(_pid: u32) -> Option<u32> {
    None
}

/// 扫描当前系统里的孤儿后端（按 /proc 实测；非 Linux 直接返回空）。
#[cfg(target_os = "linux")]
pub fn scan_orphans(self_pid: u32) -> Vec<Orphan> {
    let mut found = Vec::new();
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return found;
    };
    for entry in entries.flatten() {
        let Some(pid) = entry.file_name().to_str().and_then(|s| s.parse::<u32>().ok()) else {
            continue;
        };
        if pid == self_pid {
            continue;
        }
        let Some(cmdline) = read_cmdline(pid) else {
            continue;
        };
        if !has_backend_jar(&cmdline) {
            continue; // 早退：绝大多数进程走这条，避免多读一次 proc
        }
        let parent_cmdline = read_ppid(pid).and_then(read_cmdline);
        if let Some(port) = is_orphan_sidecar(&cmdline, parent_cmdline.as_deref()) {
            found.push(Orphan { pid, port });
        }
    }
    found
}

#[cfg(not(target_os = "linux"))]
pub fn scan_orphans(_self_pid: u32) -> Vec<Orphan> {
    Vec::new()
}

/// 给孤儿发 SIGTERM（让它走 JVM shutdown hook 正常收尾，能落盘会话与索引）。
/// 不直接 SIGKILL：SIGTERM 已足够，JVM 无响应时由系统兜底。
#[cfg(target_os = "linux")]
pub fn terminate(pid: u32) -> bool {
    // 不引 libc 依赖：调系统 kill(1)，失败按 false 返回
    std::process::Command::new("kill")
        .arg("-TERM")
        .arg(pid.to_string())
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}

#[cfg(not(target_os = "linux"))]
pub fn terminate(_pid: u32) -> bool {
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    const GOOD: &str = "/usr/lib/HiMate/resources/runtime/bin/java -XX:+PerfDisableSharedMem \
-jar /usr/lib/HiMate/resources/himate-app.jar --server.port=18089";
    /// 真实桌面壳的父进程命令行
    const SHELL: &str = "/usr/bin/himate";
    /// 本机实测：壳死后 JVM 被 systemd --user 收养，ppid 存活但不是壳
    const SUBREAPER: &str = "/usr/lib/systemd/systemd --user";
    /// 安装版由启动脚本拉起时的真实父进程（2026-12-24 实测命中）
    const LAUNCH_SCRIPT: &str = "sh -c cd /usr/lib/HiMate/resources && exec ./runtime/bin/java ...";

    #[test]
    fn only_adopted_parent_counts_as_orphan() {
        assert_eq!(is_orphan_sidecar(GOOD, None), Some(18089), "父进程已消失 = 孤儿");
        assert_eq!(is_orphan_sidecar(GOOD, Some(SUBREAPER)), Some(18089), "systemd 收养 = 孤儿");
        assert_eq!(is_orphan_sidecar(GOOD, Some("/sbin/init")), Some(18089), "init 收养 = 孤儿");
        assert_eq!(is_orphan_sidecar(GOOD, Some("systemd --user")), Some(18089));
        // 不杀的三种：壳还活着、启动脚本包装、手动 shell
        assert_eq!(is_orphan_sidecar(GOOD, Some(SHELL)), None, "壳还活着 = 正在用");
        assert_eq!(
            is_orphan_sidecar(GOOD, Some(LAUNCH_SCRIPT)),
            None,
            "安装版启动脚本拉起的正常实例绝不得误杀（真实踩到过）"
        );
        assert_eq!(is_orphan_sidecar(GOOD, Some("/bin/bash")), None, "手动起的不得误杀");
        assert_eq!(is_orphan_sidecar(GOOD, Some("/usr/bin/zsh -i")), None);
        assert_eq!(is_orphan_sidecar(GOOD, Some("tmux: server")), None, "tmux 会话内不碰");
    }

    #[test]
    fn parse_port_accepts_only_desktop_range() {
        assert_eq!(parse_port(GOOD), Some(18089));
        assert_eq!(parse_port("--server.port=18098"), Some(18098), "端口段上界包含");
        assert_eq!(parse_port("--server.port=18088"), None, "段外低端不算桌面端口");
        assert_eq!(parse_port("--server.port=18099"), None, "段外高端不算桌面端口");
        assert_eq!(parse_port("--server.port=8080"), None, "dev 常跑 8080，不得误判");
        assert_eq!(parse_port("java -jar x.jar"), None, "无端口参数");
        assert_eq!(parse_port("--server.port=abc"), None, "非数字端口");
    }

    #[test]
    fn orphan_requires_jar_marker_and_desktop_port() {
        assert_eq!(
            is_orphan_sidecar(GOOD, None),
            Some(18089),
            "父进程已消失 + 桌面 jar + 桌面端口 = 孤儿"
        );
        // 壳还活着：正在用的后端，绝不碰
        assert_eq!(
            is_orphan_sidecar(GOOD, Some(SHELL)),
            None,
            "父进程是 himate 壳 = 正在使用，不得误杀"
        );
        // 不是桌面壳 jar（dev 后端）
        let dev = "/data/devsoft/jdk-21/bin/java -jar target/himate-0.4.0.jar --server.port=8080";
        assert_eq!(is_orphan_sidecar(dev, None), None, "dev 后端不得误杀");
        // 端口段外的 himate-app.jar（用户手动指定端口）
        let other = "java -jar /opt/x/himate-app.jar --server.port=9000";
        assert_eq!(is_orphan_sidecar(other, None), None);
    }

    #[test]
    fn subreaped_orphan_is_detected() {
        // 回归定点：壳死后被 systemd --user 收养，ppid 既非 1 也存活——
        // 按「父进程存活」判会漏掉这类孤儿（2026-12-24 本机实测 ppid=2129）。
        assert_eq!(
            is_orphan_sidecar(GOOD, Some(SUBREAPER)),
            Some(18089),
            "被 subreaper 收养的孤儿必须识别出来"
        );
        assert!(parent_is_adopted(Some(SUBREAPER)));
    }

    #[test]
    fn renamed_backend_jar_is_still_detected() {
        // 防回归：判据若写死 himate-app.jar，打包改名后真孤儿就漏掉（端口永久残留）。
        let renamed = "/usr/bin/java -jar /usr/lib/HiMate/resources/himate-1.2.3.jar --server.port=18090";
        assert_eq!(
            is_orphan_sidecar(renamed, None),
            Some(18090),
            "改名后的桌面后端 jar 仍须识别"
        );
        let appimage = "/tmp/.mount_HiMateXX/resources/himate-app.jar --server.port=18091";
        assert_eq!(is_orphan_sidecar(appimage, None), Some(18091), "AppImage 挂载路径");
        // 非 himate 的 jar（别的 Spring Boot 应用）不碰
        assert_eq!(
            is_orphan_sidecar("/usr/bin/java -jar /opt/other-app.jar --server.port=18092", None),
            None,
            "别的应用即使占了桌面端口段也不杀"
        );
        // 命令行里没有 .jar（直接 -cp 起的）不算桌面 sidecar
        assert_eq!(
            is_orphan_sidecar("java -cp himate-classes top.Main --server.port=18093", None),
            None
        );
    }

    #[test]
    fn manually_launched_backend_is_not_killed() {
        // 防误杀：开发机上手动 `java -jar ... --server.port=18089` 测桌面后端，
        // 父进程是 shell——jar + 端口两条全命中，若不看父进程就会杀掉别人的调试实例。
        assert_eq!(
            is_orphan_sidecar(GOOD, Some("/bin/bash")),
            None,
            "bash 手动起的后端不得误杀"
        );
        assert_eq!(is_orphan_sidecar(GOOD, Some("/usr/bin/zsh -i")), None, "zsh 同样放过");
    }

    #[test]
    fn adopted_parent_detection() {
        assert!(parent_is_adopted(None), "父进程读不到 = 已被收养");
        assert!(parent_is_adopted(Some("/sbin/init")));
        assert!(parent_is_adopted(Some("/usr/lib/systemd/systemd --user")));
        assert!(!parent_is_adopted(Some(SHELL)), "himate 壳不是收养者");
        assert!(!parent_is_adopted(Some("/bin/bash")));
        assert!(!parent_is_adopted(Some(LAUNCH_SCRIPT)), "启动脚本不是收养者");
        assert!(!parent_is_adopted(Some("java -jar himate-app.jar")), "同 batch sidecar 不是收养者");
    }

    #[test]
    fn parent_shell_detection() {
        assert!(!parent_is_adopted(Some(SHELL)), "himate 壳不收养、也不该被杀");
        assert!(!parent_is_adopted(Some("/usr/lib/HiMate/himate")));
        assert!(parent_is_adopted(None), "父进程读不到 = 已消失 = 孤儿路径");
        assert!(
            !parent_is_adopted(Some("java -jar himate-app.jar")),
            "java 进程不是收养者（同批 sidecar）"
        );
        assert!(parent_is_adopted(Some("/usr/lib/systemd/systemd --user")));
        assert!(!parent_is_adopted(Some("bash")));
    }
}
