package top.dddpeter.himate.a2a;

import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A2A 限流（PLAN-A2A-V1 #11）：按 identity 分桶的滑动窗口 + message/send 并发闸。
 *
 * <p>必须在进 DB 之前判——单机 SQLite 被刷一轮就卡死的主因是「高频写 + 长事务」。
 * 额度：peer 用 {@code a2a_peers.rate_limit_per_min}，user 固定 60；配置 0 = 关闭限流。
 */
@Service
public class A2aRateLimiter {

    /** message/send 阻塞线程上限（超出直接拒，不排队等死）。 */
    static final int MAX_CONCURRENT_SEND = 8;

    private static final long WINDOW_MS = 60_000L;

    private final Map<String, Deque<Long>> buckets = new ConcurrentHashMap<>();
    private final A2aAuthenticator auth;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final int defaultPerMin;

    public A2aRateLimiter(A2aAuthenticator auth, @org.springframework.beans.factory.annotation.Value(
            "${himate.a2a.rate-limit-per-min:60}") int defaultPerMin) {
        this.auth = auth;
        this.defaultPerMin = defaultPerMin;
    }

    /** 是否放行（滑动窗口内请求数 < 额度）。 */
    public boolean allow(A2aIdentity identity) {
        int limit = identity.isPeer() ? auth.rateLimitOf(identity) : defaultPerMin;
        if (limit <= 0) {
            return true;
        }
        long now = System.currentTimeMillis();
        Deque<Long> bucket = buckets.computeIfAbsent(identity.ownerKey(), k -> new ArrayDeque<>());
        synchronized (bucket) {
            while (!bucket.isEmpty() && now - bucket.peekFirst() > WINDOW_MS) {
                bucket.pollFirst();
            }
            if (bucket.size() >= limit) {
                return false;
            }
            bucket.addLast(now);
        }
        return true;
    }

    /** 占一个同步 send 槽；满则 false（调用方回 -32051）。 */
    public boolean tryAcquireSendSlot() {
        while (true) {
            int cur = inFlight.get();
            if (cur >= MAX_CONCURRENT_SEND) {
                return false;
            }
            if (inFlight.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    public void releaseSendSlot() {
        inFlight.decrementAndGet();
    }
}
