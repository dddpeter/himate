package top.dddpeter.himate.media;

import static org.mockito.Mockito.mock;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.tools.StoragePathService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import top.dddpeter.himate.tools.FileStorageService;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MediaStorageService 的 Spring 装配回归：公共构造器 + 包私有测试构造器各一，
 * 无 {@code @Autowired} 标注时 Spring 回退默认构造器、启动直接失败
 * （2026-12-05 部署 8090 实例实际踩中，与 WebFetchToolsWiringTest 同因同防）。
 */
class MediaStorageServiceWiringTest {

    @Test
    void spring容器可实例化mediaStorageService() {
        new ApplicationContextRunner()
                .withBean(FileStorageService.class, () -> new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), 
                        System.getProperty("java.io.tmpdir") + "/media-wiring-test")))
                .withBean(MediaStorageService.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(MediaStorageService.class);
                    assertThat(context).hasNotFailed();
                });
    }
}
