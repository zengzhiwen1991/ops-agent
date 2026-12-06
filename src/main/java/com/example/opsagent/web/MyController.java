package com.example.opsagent.web;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MyController {

    @Autowired
    private ChatClient chatClient2;

    public MyController(ChatClient.Builder chatClientBuilder) {
        this.chatClient2 = chatClientBuilder.build();
    }

    @GetMapping("/ai")
    String generation(String userInput) {
        return this.chatClient2.prompt()
                .user(userInput)
                .call()
                .content();
    }
}
