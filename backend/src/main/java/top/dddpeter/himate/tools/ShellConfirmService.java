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
        private final long createdAt;
        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile Boolean approved; // true=放行 false=拒绝 null=待定
        private volatile boolean expired;

        Pending(String id, String command) {
            this.id = id;
            this.command = command;
            this.createdAt = System.currentTimeMillis();
        }

        public String id() {
            return id;
        }

        public String command() {
            return command;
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

    /** 已完成但需要展示的最近记录（供界面显示拒绝/过期回执）。 */
    private static final int KEEP_DONE = 20;

    private final AtomicInteger seq = new AtomicInteger();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Long> done = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > KEEP_DONE;
        }
    };

    /** 登记一条待确认命令，返回确认 id。 */
    public String request(String command) {
        String id = "sh-" + System.currentTimeMillis() + "-" + seq.incrementAndGet();
        pending.put(id, new Pending(id, command));
        log.info("本地命令待确认: id={} command={}", id, command);
        return id;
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
            done.put(id, System.currentTimeMillis());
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
