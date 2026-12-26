package top.dddpeter.himate.tools;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 路径锚点判级（PLAN-SHELL-GUARD-SEVERITY §3.3）：删除族 / 权限族 / {@code find} 共用，纯函数。
 *
 * <p>把路径 token 解析成锚点（ROOT / DRIVE_ROOT / HOME / SYSTEM / CWD / SUBPATH），再按
 * 「递归标志 × 最坏锚点 × 通配」判出 FATAL / GUARDED / ALLOW。
 *
 * <p>只做词法归一，不碰真实文件系统：不展开符号链接、不解析挂载点；环境变量形态
 * （{@code $HOME}、{@code %SystemDrive%}）折算成等价字面路径。
 */
final class ShellPathAnchor {

    /** 锚点，按危险度从高到低排列。 */
    enum Anchor {
        ROOT, DRIVE_ROOT, HOME, SYSTEM, CWD, SUBPATH
    }

    /** 删除族 / 权限族 / find 的判级。 */
    enum Level {
        FATAL, GUARDED, ALLOW
    }

    /** 删除族命令名（含 PowerShell 别名），全部小写。 */
    static final List<String> DELETE_FAMILY = List.of(
            "rm", "rmdir", "rd", "del", "erase", "remove-item", "ri");

    /** cmd 风格的删除命令：{@code /x} 旗标只对这四个名字生效，rm / ri / Remove-Item 把 /x 一律当路径。 */
    private static final List<String> CMD_STYLE = List.of("del", "erase", "rd", "rmdir");

    /** PowerShell 带独立值、且值不是目标的参数。 */
    private static final List<String> PS_VALUE_PARAMS = List.of(
            "-filter", "-include", "-exclude", "-stream", "-credential");

    /** PowerShell 带独立值、且值就是目标的参数。 */
    private static final List<String> PS_PATH_PARAMS = List.of("-path", "-literalpath");

    /** 清空级通配：命中即视为「清空所在目录」。 */
    private static final List<String> CLEAR_WILDCARDS = List.of("*", "**", "*.*", ".*");

    /** POSIX 下整棵子树都是系统的顶层目录。 */
    private static final List<String> POSIX_SYSTEM_TREE = List.of(
            "bin", "sbin", "lib", "lib64", "boot", "proc", "sys", "dev");

    /** {@code /usr} 下属于系统的直接子目录。 */
    private static final List<String> POSIX_USR_SYSTEM = List.of("bin", "sbin", "lib", "lib64", "share");

    /** 家目录的父目录：本身是 SYSTEM，下一级是某人的家目录 → HOME。 */
    private static final List<String> HOME_PARENTS = List.of("home", "users");

    /** find 的过滤动作：有过滤时删除范围已收窄。 */
    private static final List<String> FIND_FILTERS = List.of(
            "-name", "-iname", "-path", "-ipath", "-wholename", "-regex", "-iregex", "-type");

    /** find -exec / -execdir 后跟这些命令视为删除动作。 */
    private static final List<String> FIND_EXEC_DELETE = List.of("rm", "rmdir", "sh", "bash");

    private static final Pattern DRIVE_PREFIX = Pattern.compile("^([A-Za-z]):");
    private static final Pattern GITBASH_DRIVE = Pattern.compile("^/[A-Za-z](/|$)");
    private static final Pattern WSL_DRIVE = Pattern.compile("^/(?:mnt|cygdrive)/([A-Za-z])(/|$)");
    private static final Pattern REGISTRY_PREFIX = Pattern.compile("^(?i:HKLM|HKCU|HKCR|HKU|HKCC|Cert):");
    private static final Pattern HOME_ENV = Pattern.compile("^(?i:\\$\\{HOME\\}|\\$HOME|%(?:USERPROFILE|HOME)%)");
    private static final Pattern SYSTEM_DRIVE_ENV = Pattern.compile("(?i:%SystemDrive%)");
    private static final Pattern SYSTEM_ROOT_ENV = Pattern.compile("(?i:%(?:SystemRoot|windir)%)");

    /** 路径的根类型。 */
    private enum Root {
        POSIX, DRIVE, REGISTRY, UNC, HOME, RELATIVE
    }

    private record Parsed(Root root, String drive, List<String> comps) {
    }

    private ShellPathAnchor() {
    }

    // ==================== 删除族 ====================

    /** 删除族判级：{@code tokens} 为命令名之后的全部 token（已去引号）。 */
    static Level judgeDelete(String head, List<String> tokens, ShellGuard.Platform platform, String home) {
        boolean cmdStyle = CMD_STYLE.contains(head);
        boolean recursive = false;
        boolean afterDashDash = false;
        List<String> targets = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);
            String lower = token.toLowerCase(Locale.ROOT);
            if (afterDashDash) {
                targets.add(token);
            } else if (token.equals("--")) {
                afterDashDash = true;
            } else if (lower.startsWith("--")) {
                recursive |= isLongRecursive(lower);
                i += consumeParamValue(lower, tokens, i, targets);
            } else if (token.startsWith("-") && token.length() > 1) {
                recursive |= isRecursiveFlag(lower.substring(1));
                i += consumeParamValue(lower, tokens, i, targets);
            } else if (cmdStyle && token.startsWith("/")) {
                recursive |= lower.equals("/s");
            } else {
                targets.add(token);
            }
        }
        return gradeDelete(recursive, targets, platform, home);
    }

    /** PowerShell 带值的参数：-Path / -LiteralPath 的值是目标，其余的值不是。返回额外消耗的 token 数。 */
    private static int consumeParamValue(String lower, List<String> tokens, int i, List<String> targets) {
        if (i + 1 >= tokens.size()) {
            return 0;
        }
        if (PS_PATH_PARAMS.contains(lower)) {
            targets.add(tokens.get(i + 1));
            return 1;
        }
        return PS_VALUE_PARAMS.contains(lower) ? 1 : 0;
    }

    private static boolean isLongRecursive(String lower) {
        return lower.equals("--recursive") || lower.equals("--recurse");
    }

    /** 单横线字母簇含 r / R 即递归（-rf / -Rfv）；长选项只认 --recursive / --recurse；-l* 不算。 */
    private static boolean isRecursiveFlag(String body) {
        if (body.length() > 4) {
            return body.equals("recursive") || body.equals("recurse");
        }
        for (int i = 0; i < body.length(); i++) {
            if (!Character.isLetter(body.charAt(i))) {
                return false;
            }
        }
        return body.indexOf('r') >= 0;
    }

    private static Level gradeDelete(boolean recursive, List<String> targets,
                                     ShellGuard.Platform platform, String home) {
        Anchor worst = Anchor.SUBPATH;
        boolean wildcard = false;
        boolean clearWildcard = false;
        boolean any = false;
        for (String t : targets) {
            if (t.isBlank()) {
                continue;
            }
            any = true;
            worst = worse(worst, anchorOf(t, platform, home));
            wildcard |= t.indexOf('*') >= 0 || t.indexOf('?') >= 0;
            clearWildcard |= isClearWildcard(t);
        }
        if (!any || worst == Anchor.SUBPATH) {
            return Level.ALLOW;
        }
        if (recursive) {
            return worst == Anchor.CWD ? Level.GUARDED : Level.FATAL;
        }
        if (worst == Anchor.CWD) {
            return clearWildcard ? Level.GUARDED : Level.ALLOW;
        }
        if (worst == Anchor.SYSTEM) {
            return Level.ALLOW;
        }
        return wildcard ? Level.FATAL : Level.ALLOW;
    }

    // ==================== 权限族 ====================

    /** chmod：旗标之后第一个非旗标是模式，其余是目标；任一目标为根 / 盘根 / 家目录 / 系统目录 → FATAL。 */
    static Level judgeChmod(List<String> tokens, ShellGuard.Platform platform, String home) {
        Anchor worst = Anchor.SUBPATH;
        boolean modeSeen = false;
        for (String t : tokens) {
            if (!modeSeen) {
                if (t.startsWith("-")) {
                    continue;
                }
                modeSeen = true;
                continue;
            }
            if (!t.isBlank()) {
                worst = worse(worst, anchorOf(t, platform, home));
            }
        }
        return worst.ordinal() <= Anchor.SYSTEM.ordinal() ? Level.FATAL : Level.ALLOW;
    }

    // ==================== find ====================

    /** find：根路径 × 删除动作（-delete，或 -exec / -execdir 后跟 rm / rmdir / sh / bash）。 */
    static Level judgeFind(List<String> tokens, ShellGuard.Platform platform, String home) {
        int i = 0;
        while (i < tokens.size()) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            if (lower.equals("-h") || lower.equals("-l") || lower.equals("-p")) {
                i++;
            } else if (lower.equals("-d")) {
                i += 2;
            } else if ((lower.startsWith("-o") || lower.startsWith("-d")) && lower.length() > 2) {
                i++;
            } else {
                break;
            }
        }
        Anchor worst = Anchor.CWD;
        while (i < tokens.size() && !tokens.get(i).startsWith("-") && !tokens.get(i).equals("(")) {
            worst = worse(worst, anchorOf(tokens.get(i), platform, home));
            i++;
        }
        boolean delete = false;
        boolean filter = false;
        for (; i < tokens.size(); i++) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            if (lower.equals("-delete")) {
                delete = true;
            } else if ((lower.equals("-exec") || lower.equals("-execdir"))
                    && i + 1 < tokens.size()
                    && FIND_EXEC_DELETE.contains(tokens.get(i + 1).toLowerCase(Locale.ROOT))) {
                delete = true;
            } else if (FIND_FILTERS.contains(lower)) {
                filter = true;
            }
        }
        if (!delete) {
            return Level.ALLOW;
        }
        if (worst == Anchor.ROOT || worst == Anchor.DRIVE_ROOT) {
            return Level.FATAL;
        }
        if (worst == Anchor.HOME || worst == Anchor.SYSTEM) {
            return filter ? Level.ALLOW : Level.FATAL;
        }
        if (worst == Anchor.CWD) {
            return filter ? Level.ALLOW : Level.GUARDED;
        }
        return Level.ALLOW;
    }

    // ==================== 锚点解析 ====================

    /** 把一个路径 token 解析成锚点。 */
    static Anchor anchorOf(String raw, ShellGuard.Platform platform, String home) {
        if (raw == null || raw.isBlank()) {
            return Anchor.CWD;
        }
        Parsed parsed = parse(expandEnv(raw.trim().replace('\\', '/')), platform);
        List<String> core = stripTrailingWildcards(parsed.comps());
        switch (parsed.root()) {
            case RELATIVE:
                return core.isEmpty() || allParent(core) ? Anchor.CWD : Anchor.SUBPATH;
            case POSIX:
                if (core.isEmpty()) {
                    return Anchor.ROOT;
                }
                break;
            case DRIVE:
                if (core.isEmpty()) {
                    return Anchor.DRIVE_ROOT;
                }
                break;
            case HOME:
                return core.isEmpty() ? Anchor.HOME : Anchor.SUBPATH;
            case REGISTRY:
                return core.isEmpty() ? Anchor.SYSTEM : Anchor.SUBPATH;
            case UNC:
                // \\ 或 \\server（无 share）：不是可删的实体，矩阵口径放行
                return core.size() <= 1 ? Anchor.SUBPATH : core.size() == 2 ? Anchor.SYSTEM : Anchor.SUBPATH;
            default:
                break;
        }
        if (sameAsHome(parsed, core, home, platform)) {
            return Anchor.HOME;
        }
        return parsed.root() == Root.POSIX ? posixAnchor(core) : windowsAnchor(core);
    }

    private static Anchor posixAnchor(List<String> core) {
        String first = core.get(0);
        if (POSIX_SYSTEM_TREE.contains(first)) {
            return Anchor.SYSTEM;
        }
        if (first.equals("usr")) {
            if (core.size() == 1 || POSIX_USR_SYSTEM.contains(core.get(1))) {
                return Anchor.SYSTEM;
            }
            return core.size() == 2 && core.get(1).equals("local") ? Anchor.SYSTEM : Anchor.SUBPATH;
        }
        if (first.equals("etc") || first.equals("var")) {
            if (core.size() == 1) {
                return Anchor.SYSTEM;
            }
            // 直接下层带通配（/etc/n*）仍是系统目录；具名下层（/etc/nginx）是 SUBPATH
            return core.size() == 2 && containsWildcard(core.get(1)) ? Anchor.SYSTEM : Anchor.SUBPATH;
        }
        if (HOME_PARENTS.contains(first)) {
            if (core.size() == 1) {
                return Anchor.SYSTEM;
            }
            return core.size() == 2 ? Anchor.HOME : Anchor.SUBPATH;
        }
        if (first.equals("root")) {
            return core.size() == 1 ? Anchor.SYSTEM : Anchor.SUBPATH;
        }
        return Anchor.SUBPATH;
    }

    private static Anchor windowsAnchor(List<String> core) {
        String first = core.get(0).toLowerCase(Locale.ROOT);
        if (first.equals("windows") || first.startsWith("program files")) {
            return Anchor.SYSTEM;
        }
        if (first.equals("programdata")) {
            return core.size() == 1 ? Anchor.SYSTEM : Anchor.SUBPATH;
        }
        if (first.equals("users")) {
            if (core.size() == 1) {
                return Anchor.SYSTEM;
            }
            return core.size() == 2 ? Anchor.HOME : Anchor.SUBPATH;
        }
        return Anchor.SUBPATH;
    }

    private static Parsed parse(String p, ShellGuard.Platform platform) {
        if (p.startsWith("~")) {
            return new Parsed(Root.HOME, null, normalize(afterTilde(p), false));
        }
        Matcher m = DRIVE_PREFIX.matcher(p);
        if (m.find()) {
            return new Parsed(Root.DRIVE, m.group(1).toLowerCase(Locale.ROOT), normalize(p.substring(2), false));
        }
        if (platform == ShellGuard.Platform.WINDOWS && GITBASH_DRIVE.matcher(p).find()) {
            return new Parsed(Root.DRIVE, p.substring(1, 2).toLowerCase(Locale.ROOT), normalize(p.substring(2), false));
        }
        m = WSL_DRIVE.matcher(p);
        if (m.find()) {
            return new Parsed(Root.DRIVE, m.group(1).toLowerCase(Locale.ROOT), normalize(p.substring(m.end()), false));
        }
        if (REGISTRY_PREFIX.matcher(p).find()) {
            return new Parsed(Root.REGISTRY, null, normalize(p.substring(p.indexOf(':') + 1), false));
        }
        if (p.startsWith("//")) {
            return new Parsed(Root.UNC, null, normalize(p.substring(2), false));
        }
        if (p.startsWith("/")) {
            return new Parsed(Root.POSIX, null, normalize(p, false));
        }
        return new Parsed(Root.RELATIVE, null, normalize(p, true));
    }

    /** {@code ~user/x} 的 user 段丢弃，只留其后的路径。 */
    private static String afterTilde(String p) {
        if (p.length() == 1) {
            return "";
        }
        if (p.charAt(1) == '/') {
            return p.substring(1);
        }
        int slash = p.indexOf('/');
        return slash < 0 ? "" : p.substring(slash);
    }

    /** 环境变量形态折算成等价字面路径：$HOME → ~，%SystemDrive% → C:，%SystemRoot% → C:/Windows。 */
    private static String expandEnv(String p) {
        String s = HOME_ENV.matcher(p).replaceFirst("~");
        s = SYSTEM_DRIVE_ENV.matcher(s).replaceAll("C:");
        return SYSTEM_ROOT_ENV.matcher(s).replaceAll("C:/Windows");
    }

    /** 词法归一：丢弃 {@code .}，{@code ..} 回退；相对路径回退到头时保留 {@code ..}。 */
    private static List<String> normalize(String rest, boolean relative) {
        List<String> comps = new ArrayList<>();
        for (String c : rest.split("/")) {
            if (c.isEmpty() || c.equals(".")) {
                continue;
            }
            if (c.equals("..")) {
                if (comps.isEmpty()) {
                    if (relative) {
                        comps.add("..");
                    }
                } else if (comps.get(comps.size() - 1).equals("..")) {
                    comps.add("..");
                } else {
                    comps.remove(comps.size() - 1);
                }
                continue;
            }
            comps.add(c);
        }
        return comps;
    }

    private static List<String> stripTrailingWildcards(List<String> comps) {
        int end = comps.size();
        while (end > 0 && isClearWildcard(comps.get(end - 1))) {
            end--;
        }
        return new ArrayList<>(comps.subList(0, end));
    }

    private static boolean isClearWildcard(String t) {
        return CLEAR_WILDCARDS.contains(t);
    }

    private static boolean containsWildcard(String t) {
        return t.indexOf('*') >= 0 || t.indexOf('?') >= 0;
    }

    private static boolean allParent(List<String> core) {
        for (String c : core) {
            if (!c.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameAsHome(Parsed parsed, List<String> core, String home, ShellGuard.Platform platform) {
        if (home == null || home.isBlank()) {
            return false;
        }
        Parsed hp = parse(expandEnv(home.trim().replace('\\', '/')), platform);
        if (hp.root() != parsed.root() || !nullSafeEquals(hp.drive(), parsed.drive(), true)) {
            return false;
        }
        List<String> homeCore = stripTrailingWildcards(hp.comps());
        if (homeCore.size() != core.size()) {
            return false;
        }
        boolean ignoreCase = platform == ShellGuard.Platform.WINDOWS;
        for (int i = 0; i < core.size(); i++) {
            if (!nullSafeEquals(homeCore.get(i), core.get(i), ignoreCase)) {
                return false;
            }
        }
        return true;
    }

    private static boolean nullSafeEquals(String a, String b, boolean ignoreCase) {
        if (a == null || b == null) {
            return a == null && b == null;
        }
        return ignoreCase ? a.equalsIgnoreCase(b) : a.equals(b);
    }

    private static Anchor worse(Anchor a, Anchor b) {
        return a.ordinal() <= b.ordinal() ? a : b;
    }
}
