package com.myzhgjb.quote;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 供应商报价解析 服务入口。 */
@EnableScheduling
@SpringBootApplication
public class QuoteParserApplication {
    public static void main(String[] args) {
        SpringApplication.run(QuoteParserApplication.class, args);
    }
}
