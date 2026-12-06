package top.dddpeter.himate;

import top.dddpeter.himate.config.MediaProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(MediaProperties.class)
public class HiMateApplication {

    private HiMateApplication() {
    }

    public static void main(String[] args) {
        SpringApplication.run(HiMateApplication.class, args);
    }
}
