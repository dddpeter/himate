package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地命令的确认交互（PLAN-V3 R5 第二层）。
 *
 * <p>工作方式：工具线程发起 {@link #await(String, long)} 并阻塞；管理界面「本地工具」标签页
 * 轮询 {@link #pending()} 看到指令后用 {@link #settle(String, boolean)} 放行或拒绝。
 * 超时（默认 120s）自动拒绝，避免永久挂住对话线程。
 *
 * <p>状态机：pending → approved / rejected / expired。每次确认只对一条命令生效（一次性）。
 */
@Component
public class ShellConfirmService {

    private static final Logger log = LoggerFactory.getLogger(ShellConfirmService.class);

    /** 一次待确认请求。 */
    public static final class Pending {
        private final String id;
        private final String command;
        /** 给人看的操作说明（如「写入文件 xxx」）；命令类确认与 command 相同。 */
        private final String description;
        /** 操作类别：shell / write_file / edit_file（界面据此选择图标与文案）。 */
        private final String kind;
        private final long createdAt;
        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile Boolean approved; // true=放行 false=拒绝 null=待定
        private volatile boolean expired;

        Pending(String id, String command, String description, String kind) {
            this.id = id;
            this.command = command;
            this.description = description == null || description.isBlank() ? command : description;
            this.kind = kind == null || kind.isBlank() ? "shell" : kind;
            this.createdAt = System.currentTimeMillis();
        }

        public String id() {
            return id;
        }

        public String command() {
            return command;
        }

        public String description() {
            return description;
        }

        public String kind() {
            return kind;
        }

        public long createdAt() {
            return createdAt;
        }

        public String state() {
            if (approved == null) {
                return expired ? "expired" : "pending";
            }
            return approved ? "approved" : "rejected";
        }
    }

    private final AtomicInteger seq = new AtomicInteger();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    /** 登记一条待确认命令，返回确认 id。 */
    public String request(String command) {
        return request(command, null, "shell");
    }

    /**
     * 登记一条待确认操作（文件写入等非命令类操作也走这里）。
     * 返回的 id 用于 {@link #await} 阻塞等待，以及界面回执 {@link #settle}。
     */
    public String request(String command, String description, String kind) {
        String id = "sh-" + System.currentTimeMillis() + "-" + seq.incrementAndGet();
        Pending p = new Pending(id, command, description, kind);
        // 先入表再通知：界面拿到 id 时一定能查到，不会出现「确认项不存在」
        pending.put(id, p);
        log.info("本地操作待确认: id={} kind={} description={}", id, p.kind(), p.description());
        return id;
    }

    /** 按 id 查待确认项（流式链路推确认卡时取描述用）；不存在返回 null。 */
    public Pending get(String id) {
        return pending.get(id);
    }

    /** 等待确认；true=放行，false=拒绝/超时/不存在。 */
    public boolean await(String id, long timeoutSeconds) {
        Pending p = pending.get(id);
        if (p == null) {
            return false;
        }
        try {
            boolean ok = p.latch.await(Math.max(1, timeoutSeconds), TimeUnit.SECONDS);
            if (!ok) {
                p.expired = true;
                log.info("本地命令确认超时自动拒绝: id={}", id);
            }
            return ok && Boolean.TRUE.equals(p.approved);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pending.remove(id);
        }
    }

    /** 界面回执：放行或拒绝某条待确认命令。 */
    public boolean settle(String id, boolean approve) {
        Pending p = pending.get(id);
        if (p == null) {
            return false;
        }
        p.approved = approve;
        p.latch.countDown();
        log.info("本地命令确认回执: id={} approve={}", id, approve);
        return true;
    }

    /** 当前待确认列表（界面轮询用）。 */
    public List<Map<String, Object>> pending() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Pending p : pending.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("command", p.command());
            m.put("description", p.description());
            m.put("kind", p.kind());
            m.put("createdAt", p.createdAt());
            m.put("state", p.state());
            out.add(m);
        }
        return out;
    }

    /** 测试/停止时清理所有待确认项（拒绝放行，避免线程悬挂）。 */
    public void cancelAll() {
        pending.values().forEach(p -> {
            p.approved = false;
            p.latch.countDown();
        });
        pending.clear();
    }
}
