package com.freshman.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Tag("it")
@EnabledIfSystemProperty(named = "liveChat", matches = "true")
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ChatEntrancesIT {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;

    private String ask(String endpoint, String name, String session, String question) throws Exception {
        return mvc.perform(post(endpoint).with(user(name).roles("TEACHER"))
                        .contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("sessionId", session, "question", question))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String streamText(String response) throws Exception {
        StringBuilder answer = new StringBuilder();
        boolean finished = false;
        for (String line : response.lines().toList()) {
            JsonNode event = json.readTree(line);
            assertNotEquals("error", event.path("type").asText());
            if ("text".equals(event.path("type").asText())) answer.append(event.path("value").asText());
            if ("done".equals(event.path("type").asText())) finished = true;
        }
        assertTrue(finished);
        return answer.toString();
    }

    @Test
    void liveGeneralChatRemembersTheFirstTurn() throws Exception {
        String name = db.queryForObject("select username from sys_user order by id limit 1", String.class);
        String session = UUID.randomUUID().toString();
        mvc.perform(get("/deepseek-chat").with(user(name).roles("TEACHER"))).andExpect(status().isOk());
        assertFalse(streamText(ask("/api/deepseek/stream", name, session,
                "请记住暗号紫色松果。只回答收到。")).isBlank());
        assertTrue(streamText(ask("/api/deepseek/stream", name, session,
                "我刚才的暗号是什么？只回答暗号。")).contains("紫色松果"));
    }

    @Test
    void generalChatStartsOutsideLegacyCampusHistoryAndAnswersAboutAnotherUniversity() throws Exception {
        String name = db.queryForObject("select username from sys_user order by id limit 1", String.class);
        String page = mvc.perform(get("/deepseek-chat").with(user(name).roles("TEACHER")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(page.contains("'deepseek_session_id::'"));
        String answer = streamText(ask("/api/deepseek/stream", name, UUID.randomUUID().toString(),
                "哈尔滨工业大学你知道吗"));
        assertTrue(answer.contains("哈尔滨工业大学"));
        assertTrue(java.util.stream.Stream.of("航天", "工科", "1920", "工业和信息化部", "威海", "深圳")
                .anyMatch(answer::contains));
        assertFalse(answer.contains("东北石油大学"));
    }

    @Test
    void liveCampusChatCitesSchoolMaterial() throws Exception {
        String name = db.queryForObject("select username from sys_user order by id limit 1", String.class);
        JsonNode data = json.readTree(ask("/api/ai/chat", name, UUID.randomUUID().toString(),
                "新生报到需要携带哪些材料？")).path("data");
        assertFalse(data.path("degraded").asBoolean(true));
        assertFalse(data.path("answer").asText().isBlank());
        assertFalse(data.path("citations").isEmpty());
    }
}
