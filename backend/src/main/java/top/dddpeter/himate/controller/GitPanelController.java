package top.dddpeter.himate.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.service.GitCommitMessageService;
import top.dddpeter.himate.service.GitPanelService;

import java.util.List;
import java.util.Map;

/**
 * Git 面板 API（PLAN-GIT-PANEL）：聊天侧「Git」页面的数据出口与快捷操作。
 *
 * <p><b>读</b>：
 * <ul>
 *   <li>{@code GET /git/panel?path=&sessionId=&logLimit=}——一次拉齐分支信息、三组文件清单、最近提交；</li>
 *   <li>{@code GET /git/diff?path=&sessionId=&scope=&file=}——单个文件的 unified diff（点开才拉）。</li>
 * </ul>
 *
 * <p><b>写</b>（前端模态窗口里由用户手动触发，窗口本身即人工确认闸）：
 * <ul>
 *   <li>{@code POST /git/stage}——勾选文件加入暂存区（或 {@code unstage} 取消暂存）；</li>
 *   <li>{@code POST /git/commit}——提交暂存区；</li>
 *   <li>{@code POST /git/push}——推送当前分支。</li>
 * </ul>
 *
 * <p><b>面板与 Agent 工具同口径免确认（2026-12-25 定案）</b>：Agent 的 {@code gitCommit} 与面板
 * 的提交按钮都不再弹确认卡——面板的「按钮即确认闸」，工具侧靠提示词纪律与可回退性（本地提交可
 * revert、推送可回退）约束。<b>但硬拒条件一条不少</b>：敏感文件（凭证/密钥）、超大文件、
 * 可执行物、空暂存区，以及路径穿越——全在 {@link GitPanelService} 里拦。
 *
 * <p>文件类型与体积门禁按资产性质分档（2026-12-29，判定在 {@code BinaryGuard}）：
 * 图片/文档/字体等数据资产按 10MB 上限放行，exe/so/class/jar 等可执行物一律硬拒，
 * 未知扩展名回退 NUL 嗅探。口径与 Agent 工具侧完全相同。
 *
 * <p>鉴权由 {@code LocalOnlyFilter}（回环来源）与 JWT 过滤器统一承担，与其它 controller 一致。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class GitPanelController {

    private final GitPanelService service;
    private final GitCommitMessageService commitMessageService;

    public GitPanelController(GitPanelService service, GitCommitMessageService commitMessageService) {
        this.service = service;
        this.commitMessageService = commitMessageService;
    }

    /** 轻量探测：会话当前工作目录是不是 git 仓库（聊天顶栏据此决定是否显示 Git 入口）。 */
    @GetMapping("/git/repo")
    public Map<String, Object> repo(
            @RequestParam(name = "path", required = false) String path,
            @RequestParam(name = "sessionId", required = false) String sessionId) {
        return service.repo(path, sessionId);
    }

    /** 面板主数据：分支/upstream/领先落后 + staged/unstaged/untracked/conflicts + 最近提交。 */
    @GetMapping("/git/panel")
    public Map<String, Object> panel(
            @RequestParam(name = "path", required = false) String path,
            @RequestParam(name = "sessionId", required = false) String sessionId,
            @RequestParam(name = "logLimit", required = false) Integer logLimit) {
        // 失败（不是仓库 / 不在允许目录 / 工具未开启）也返回 200 + ok=false + error 文案：
        // 这是面板的常态分支，界面要显示可操作提示，不是服务端故障。
        return service.panel(path, sessionId, logLimit);
    }

    /** 单文件 diff：scope=staged|unstaged，file 必填。 */
    @GetMapping("/git/diff")
    public Map<String, Object> diff(
            @RequestParam(name = "path", required = false) String path,
            @RequestParam(name = "sessionId", required = false) String sessionId,
            @RequestParam(name = "scope", required = false) String scope,
            @RequestParam(name = "file", required = false) String file) {
        return service.diff(path, sessionId, scope, file);
    }

    /** 自动生成提交信息：读暂存区清单 + staged diff 交给默认模型写一条中文 commit 信息。 */
    @PostMapping("/git/commit-message")
    public Map<String, Object> commitMessage(@RequestBody CommitMessageRequest req) {
        if (req == null) {
            return Map.of("ok", false, "error", "请求体不能为空");
        }
        return commitMessageService.generate(req.path(), req.sessionId());
    }

    /** 暂存 / 取消暂存勾选的文件。 */
    @PostMapping("/git/stage")
    public Map<String, Object> stage(@RequestBody StageRequest req) {
        if (req == null) {
            return Map.of("ok", false, "error", "请求体不能为空");
        }
        return service.stage(req.path(), req.sessionId(), req.files(),
                !"unstage".equalsIgnoreCase(req.mode()));
    }

    /** 提交暂存区。 */
    @PostMapping("/git/commit")
    public Map<String, Object> commit(@RequestBody CommitRequest req) {
        if (req == null) {
            return Map.of("ok", false, "error", "请求体不能为空");
        }
        return service.commit(req.path(), req.sessionId(), req.message());
    }

    /** 推送当前分支。 */
    @PostMapping("/git/push")
    public Map<String, Object> push(@RequestBody PushRequest req) {
        if (req == null) {
            return Map.of("ok", false, "error", "请求体不能为空");
        }
        return service.push(req.path(), req.sessionId(), req.remote());
    }

    /** 生成提交信息请求：sessionId 解析项目目录，path 可显式指定。 */
    public record CommitMessageRequest(String path, String sessionId) {
    }

    /** 暂存请求：mode 缺省为 stage，传 unstage 则取消暂存。 */
    public record StageRequest(String path, String sessionId, List<String> files, String mode) {
    }

    /** 提交请求。 */
    public record CommitRequest(String path, String sessionId, String message) {
    }

    /** 推送请求：remote 缺省 origin。 */
    public record PushRequest(String path, String sessionId, String remote) {
    }
}
