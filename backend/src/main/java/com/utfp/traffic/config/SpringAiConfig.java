package com.utfp.traffic.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring AI 1.0 显式配置：
 * 安全读取环境变量 DEEPSEEK_API_KEY（允许留空走本地规则引擎降级），
 * 以 OpenAI 兼容协议接入 DeepSeek 并构造全局 ChatClient。
 */
@Configuration
public class SpringAiConfig {

    @Bean
    public ChatClient utfpChatClient(
            @Value("${utfp.deepseek.api-key:}") String apiKey,
            @Value("${utfp.deepseek.base-url:https://api.deepseek.com}") String baseUrl,
            @Value("${utfp.deepseek.model:deepseek-chat}") String model) {
        String effectiveKey = (apiKey == null || apiKey.isBlank()) ? "demo-local-fallback" : apiKey.trim();
        OpenAiApi openAiApi = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey(effectiveKey)
                .build();
        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .openAiApi(openAiApi)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(model)
                        .temperature(0.4)
                        .build())
                .build();
        return ChatClient.builder(chatModel).build();
    }
}
