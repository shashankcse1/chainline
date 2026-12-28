package com.chainline;

import com.chainline.config.ChainlineProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(ChainlineProperties.class)
public class ChainlineApplication {
    public static void main(String[] args) {
        SpringApplication.run(ChainlineApplication.class, args);
    }
}
