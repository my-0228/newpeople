package com.freshman.service;

import com.freshman.agent.llm.OpenAiCompatibleDeepSeekClient;
import com.freshman.mapper.AiChatHistoryMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class DeepSeekIntegrationConfigTest {
    @Test
    void documentedKeyWorksInBothProfilesAndLegacyKeyStillWorks() throws Exception {
        for (String file : new String[]{"application.yml", "application-prod.yml"}) {
            MockEnvironment env = new MockEnvironment();
            env.getPropertySources().addLast(new YamlPropertySourceLoader()
                    .load(file, new ClassPathResource(file)).get(0));
            env.setProperty("APP_AI_DEEPSEEK_APIKEY", "legacy");
            assertEquals("legacy", env.getProperty("app.ai.deepseek.apiKey"));
            env.setProperty("DEEPSEEK_API_KEY", "official");
            assertEquals("official", env.getProperty("app.ai.deepseek.apiKey"));
        }
    }

    @Test
    void nullAnswerIsUnknownEvenWhenReasoningIsPresent() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var reply = new AtomicReference<>("""
                {"choices":[{"message":{"content":null,"reasoning_content":"internal"}}]}
                """);
        server.createContext("/chat/completions", exchange -> {
            byte[] response = reply.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
        try {
            var service = new DeepSeekChatService(mock(AiQaService.class), mock(AiChatHistoryMapper.class));
            ReflectionTestUtils.setField(service, "enabled", true);
            ReflectionTestUtils.setField(service, "apiKey", "test");
            ReflectionTestUtils.setField(service, "model", "deepseek-flash");
            ReflectionTestUtils.setField(service, "apiUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions");
            var client = new OpenAiCompatibleDeepSeekClient();
            ReflectionTestUtils.setField(client, "enabled", true);
            ReflectionTestUtils.setField(client, "apiKey", "test");
            ReflectionTestUtils.setField(client, "model", "deepseek-flash");
            ReflectionTestUtils.setField(client, "timeoutMs", 5000);
            ReflectionTestUtils.setField(client, "apiUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions");
            var messages = List.of(Map.<String, Object>of("role", "user", "content", "hello"));
            assertTrue(client.chat(messages, null).failed());
            var answer = service.chat("hello", "test", "localhost", 1L);
            assertTrue(answer.getIsUnknown());
            assertFalse(answer.getAnswer().contains("internal"));

            reply.set("""
                    {"choices":[{"message":{"content":"欢迎入学"}}]}
                    """);
            assertEquals("欢迎入学", service.chat("hello", "test", "localhost", 1L).getAnswer());
            assertEquals("欢迎入学", client.chat(messages, null).content());

            reply.set("""
                    {"choices":[{"message":{"content":null,"tool_calls":[{"id":"call1",
                      "function":{"name":"search_knowledge","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}
                    """);
            var turn = client.chat(messages, null);
            assertFalse(turn.failed());
            assertEquals("search_knowledge", turn.toolCalls().get(0).name());
        } finally {
            server.stop(0);
        }
    }
}
