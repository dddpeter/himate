package top.dddpeter.himate.a2a;

import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * A2A peer token 校验与生成（PLAN-A2A-V1 #9）：与登录 JWT 完全解耦——机器用自己的凭证，
 * 泄露只影响那一个 peer，不再持人的会话凭证。
 *
 * <p>库中只存 SHA-256(token)；校验按 hash 查行（{@link A2aPeerStore#findEnabledByHash}），
 * 天然常量时间（不逐个比对明文）。空 token 一律拒（fail closed）。
 */
@Service
public class A2aAuthenticator {

    private final A2aPeerStore peerStore;

    public A2aAuthenticator(A2aPeerStore peerStore) {
        this.peerStore = peerStore;
    }

    /** 校验 Bearer：命中启用的 peer 返回身份，否则 null。 */
    public A2aIdentity authenticate(String bearer) {
        if (bearer == null || bearer.isBlank()) {
            return null;
        }
        String hash = sha256(bearer.trim());
        var row = peerStore.findEnabledByHash(hash);
        if (row == null) {
            return null;
        }
        String name = String.valueOf(row.get("name"));
        peerStore.touch(name);
        return A2aIdentity.peer(name);
    }

    /** 生成新 peer：返回明文 token（只此一次），库中落 hash。 */
    public String createPeer(String name, int rateLimitPerMin) {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        String token = HexFormat.of().formatHex(raw);
        peerStore.createPeer(name, sha256(token), rateLimitPerMin);
        return token;
    }

    /** peer 的限流额度（不存在返回默认 60）。 */
    public int rateLimitOf(A2aIdentity identity) {
        if (!identity.isPeer()) {
            return 60;
        }
        var row = peerStore.findPeer(identity.name());
        Object v = row == null ? null : row.get("rate_limit_per_min");
        return v instanceof Number n ? n.intValue() : 60;
    }

    public static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
