package com.freshman.service;

import com.freshman.mapper.AiChatHistoryMapper;
import com.freshman.entity.AiChatHistory;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GeneralChatStreamTest {
    @Test
    void streamsTextWithPreviousTurnAndCommitsOnlyFinishedAnswers() throws Exception {
        var request = new AtomicReference<String>();
        var ending = new AtomicReference<>("data: [DONE]\n\n");
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", ex -> {
            request.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(200, 0);
            try (var out = ex.getResponseBody()) {
                String events = ": heartbeat\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"content\":\"好\"},\"finish_reason\":\"stop\"}]}\n\n";
                out.write((events + ending.get()).getBytes(StandardCharsets.UTF_8));
            }
        });
        upstream.start();
        try {
            var history = mock(AiChatHistoryMapper.class);
            when(history.insert(any(AiChatHistory.class))).thenReturn(1);
            var previous = new AiChatHistory();
            previous.setQuestion("解释递归");
            previous.setAnswer("函数调用自己");
            when(history.selectList(any())).thenReturn(new ArrayList<>(List.of(previous)));
            var chat = new DeepSeekChatService(mock(AiQaService.class), history);
            ReflectionTestUtils.setField(chat, "enabled", true);
            ReflectionTestUtils.setField(chat, "apiKey", "test");
            ReflectionTestUtils.setField(chat, "model", "deepseek-flash");
            ReflectionTestUtils.setField(chat, "apiUrl", "http://127.0.0.1:" + upstream.getAddress().getPort());
            List<String> pieces = new ArrayList<>();
            chat.stream("举个例子", "test", 1L, "localhost", pieces::add);
            assertEquals(List.of("你", "好"), pieces);
            assertTrue(request.get().contains("函数调用自己"));
            assertFalse(request.get().contains("迎新"));
            assertTrue(request.get().contains("\"stream\":true"));
            verify(history).insert(any(AiChatHistory.class));
            ending.set("");
            assertThrows(java.io.IOException.class,
                    () -> chat.stream("again", "test", 1L, "localhost", pieces::add));
            verify(history, times(1)).insert(any(AiChatHistory.class));
        } finally {
            upstream.stop(0);
        }
    }
}
