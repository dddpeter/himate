package com.example.digitalemployee;

import com.example.digitalemployee.config.MediaProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(MediaProperties.class)
public class DigitalEmployeeApplication {

    public static void main(String[] args) {
        SpringApplication.run(DigitalEmployeeApplication.class, args);
    }
}
