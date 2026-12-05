package top.dddpeter.himate.web;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import top.dddpeter.himate.db.SessionMetaStore;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WebFetchTools 的 Spring 装配回归：本类含公共构造器与包私有测试构造器各一，
 * 无 {@code @Autowired} 标注时 Spring 回退默认构造器、启动直接失败
 * （2026-12-05 部署 8090 实例时实际踩中）。直构单测覆盖不到该路径，
 * 用轻量 ApplicationContextRunner 锁住装配行为。
 */
class WebFetchToolsWiringTest {

    @Test
    void spring容器可实例化webFetchTools() {
        new ApplicationContextRunner()
                .withBean(SessionMetaStore.class, () -> new SessionMetaStore(null) {
                    private final java.util.Map<String, String> kv = new java.util.HashMap<>();

                    @Override
                    public String getConfig(String key) {
                        return kv.get(key);
                    }

                    @Override
                    public void putConfig(String key, String value) {
                        kv.put(key, value);
                    }
                })
                .withBean(WebFetchProperties.class)
                .withBean(WebFetchSettings.class)
                .withBean(WebFetchTools.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(WebFetchTools.class);
                    assertThat(context).hasNotFailed();
                });
    }
}
