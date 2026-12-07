package top.dddpeter.himate.auth;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import top.dddpeter.himate.db.AuthCredentialStore;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Optional;
/**
 * JWT 签发与校验（PLAN-AUTH，HS256）。
 *
 * <p>token 形态：{@code {sub:"himate", ver:<token_version>, exp}}。
 * {@code ver} 必须等于库内当前 token_version——改密码时 version+1，
 * 全部旧 token 立即失效（无状态撤销的唯一必要机制）。
 * 签名密钥 32 字节随机、Base64 后落 SQLite，重启不失效。
 */
@Service
public class JwtService {

    /** token 有效期（秒）：30 天，2026-12-07 师兄拍板。 */
    static final long TTL_SECONDS = 30L * 24 * 3600;
    private static final String SUBJECT = "himate";
    private static final String CLAIM_VER = "ver";

    private final AuthSecretSource secretSource;
    private final SecureRandom random = new SecureRandom();
    private volatile SecretKey cachedKey;

    /** 密钥来源抽象（便于单测注入临时库）。 */
    public interface AuthSecretSource {
        Optional<String> load();

        void save(String base64Secret);
    }

    @Autowired  // 两个构造器并存时 Spring 不会自动选择，必须显式标注装配入口
    public JwtService(AuthCredentialStore store) {
        this.secretSource = new AuthSecretSource() {
            @Override
            public Optional<String> load() {
                return store.loadJwtSecret();
            }

            @Override
            public void save(String base64Secret) {
                store.saveJwtSecret(base64Secret);
            }
        };
    }

    /** 测试专用构造：注入任意密钥来源。 */
    JwtService(AuthSecretSource source) {
        this.secretSource = source;
    }

    /** 签发 token（ver=当前 token_version，exp=30 天）。 */
    public String issue(int tokenVersion) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(SUBJECT)
                .claim(CLAIM_VER, tokenVersion)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(TTL_SECONDS)))
                .signWith(key())
                .compact();
    }

    /**
     * 校验 token：签名、过期、ver 与 expectedVersion 一致。
     * 任一不满足返回 empty。
     */
    public Optional<Integer> verify(String token, int expectedVersion) {
        try {
            Claims claims = Jwts.parser().verifyWith(key()).build()
                    .parseSignedClaims(token).getPayload();
            if (!SUBJECT.equals(claims.getSubject())) {
                return Optional.empty();
            }
            Integer ver = claims.get(CLAIM_VER, Integer.class);
            if (ver == null || ver != expectedVersion) {
                return Optional.empty();
            }
            return Optional.of(ver);
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** 剩余有效期（秒）；解析失败返回 empty。不校验 ver（供展示，鉴权以 verify 为准）。 */
    public Optional<Long> expiresInSeconds(String token) {
        try {
            Claims claims = Jwts.parser().verifyWith(key()).build()
                    .parseSignedClaims(token).getPayload();
            return Optional.of(claims.getExpiration().toInstant().getEpochSecond() - Instant.now().getEpochSecond());
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** 懒加载密钥：首次访问随机生成并落库，之后稳定复用。 */
    private SecretKey key() {
        SecretKey k = cachedKey;
        if (k != null) {
            return k;
        }
        synchronized (this) {
            if (cachedKey != null) {
                return cachedKey;
            }
            byte[] raw = secretSource.load()
                    .map(s -> Base64.getDecoder().decode(s))
                    .orElseGet(() -> {
                        byte[] b = new byte[32];
                        random.nextBytes(b);
                        secretSource.save(Base64.getEncoder().encodeToString(b));
                        return b;
                    });
            if (raw.length < 32) {
                throw new IllegalStateException("JWT 密钥长度不足 32 字节");
            }
            cachedKey = new SecretKeySpec(raw, "HmacSHA256");
            return cachedKey;
        }
    }

    /** 仅测试用：重置缓存密钥（切换临时库后生效）。 */
    void resetKeyCache() {
        cachedKey = null;
    }
}
