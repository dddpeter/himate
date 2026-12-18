package top.dddpeter.himate.a2a;

/**
 * A2A 调用方身份（PLAN-A2A-V1 #9）：peer token 命中 → peer 名；仅持登录 JWT → {@code user}。
 *
 * <p>归属键（{@link #ownerKey()}）是任务归属校验（#10）与限流分桶（#11）的唯一依据。
 */
public record A2aIdentity(String kind, String name) {

    public static final String KIND_PEER = "peer";
    public static final String KIND_USER = "user";

    /** 登录 JWT 调用者（本机操作者本人，调试/面板用）。 */
    public static final A2aIdentity USER = new A2aIdentity(KIND_USER, "user");

    /** request attribute 键。 */
    public static final String ATTR = "himate.a2a.identity";

    public static A2aIdentity peer(String name) {
        return new A2aIdentity(KIND_PEER, name);
    }

    /** 任务归属键 + 限流分桶键：peer 用名字，user 统一一个池。 */
    public String ownerKey() {
        return KIND_PEER.equals(kind) ? name : KIND_USER;
    }

    public boolean isPeer() {
        return KIND_PEER.equals(kind);
    }

    @Override
    public String toString() {
        return kind + ":" + name;
    }
}
