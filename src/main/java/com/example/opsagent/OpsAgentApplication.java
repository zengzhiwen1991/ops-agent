package com.example.opsagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 运维知识库 RAG 问答 Agent 启动类。
 *
 * <p>版本基线：JDK 21 / Spring Boot 3.5.11 / Spring AI 1.1.2 /
 * Spring AI Alibaba 1.1.2.0 / Ollama 0.40.19。</p>
 */
@SpringBootApplication
public class OpsAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(OpsAgentApplication.class, args);
    }
}
