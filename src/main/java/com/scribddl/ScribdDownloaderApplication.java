package com.scribddl;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class ScribdDownloaderApplication {

    public static void main(String[] args) {
        SpringApplication.run(ScribdDownloaderApplication.class, args);
    }
}
