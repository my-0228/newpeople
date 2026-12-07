package com.freshman.controller;

import com.freshman.rag.KnowledgeFileService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * KnowledgeFileController 的 MVC 层测试。
 *
 * 为什么必须单独测这一层（不能只测 Service）：
 *  管理页模板用 Thymeleaf/SpringEL 访问 Java **record** 的访问器 —— 模板里写的是
 *  {@code row.file.id} / {@code row.chunkCount}，而 record 的访问器是
 *  {@code file()} / {@code chunkCount()}（不是 getFile()）。
 *  这类问题编译期完全查不出来，Service 单元测试也覆盖不到：
 *  只有**真的渲染一次模板**才能发现，否则要等到管理员点开页面才 500。
 *
 * 同时验证 /admin/** 的 ADMIN 权限确实生效（需求文档称无需额外权限代码，
 *  这里用 403 断言把这个"无需"钉死为可执行的事实）。
 */
@SpringBootTest
@AutoConfigureMockMvc
class KnowledgeFileControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private KnowledgeFileService fileService;

    private com.freshman.entity.KbFileDoc sampleFile() {
        com.freshman.entity.KbFileDoc f = new com.freshman.entity.KbFileDoc();
        f.setId(1L);
        f.setTitle("2026迎新政策补充说明");
        f.setFileName("2026迎新政策补充说明.txt");
        f.setFileType("txt");
        f.setCharCount(362);
        f.setStatus(1);
        f.setCreateTime(java.time.LocalDateTime.of(2026, 9, 25, 10, 30));
        return f;
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void pageRendersFileListAndUploadForm() throws Exception {
        var doc = sampleFile();
        when(fileService.listWithChunkCount())
                .thenReturn(List.of(new KnowledgeFileService.KbFileRow(doc, 5)));
        when(fileService.countAll()).thenReturn(1L);

        mockMvc.perform(get("/admin/kb-file"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/kb-files"))
                // 这些断言真正证明 record 访问器被模板解析成功（否则整页 500）
                .andExpect(model().attributeExists("rows", "fileCount"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("2026迎新政策补充说明")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("2026迎新政策补充说明.txt")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("文件知识库")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("上传并入库")))
                // chunkCount=5 应被渲染出来（证明 row.chunkCount 可访问）
                .andExpect(content().string(org.hamcrest.Matchers.containsString(">5<")));
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void emptyListRendersPlaceholderInsteadOfFailing() throws Exception {
        when(fileService.listWithChunkCount()).thenReturn(List.of());
        when(fileService.countAll()).thenReturn(0L);

        mockMvc.perform(get("/admin/kb-file"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("还没有上传任何文件")));
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void uploadFailureShowsErrorMessageAndRedirects() throws Exception {
        when(fileService.ingest(any(), isNull()))
                .thenThrow(new KnowledgeFileService.FileParseException("不支持的格式"));

        MockMultipartFile f = new MockMultipartFile("file", "a.xlsx", "application/vnd.ms-excel",
                "x".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/admin/kb-file/upload").file(f))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/kb-file"))
                .andExpect(flash().attribute("error", "不支持的格式"));
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void deleteRedirectsAndFlashesResult() throws Exception {
        when(fileService.remove(7L)).thenReturn(1);
        when(fileService.rebuild()).thenReturn(new com.freshman.rag.dto.IndexReport(1, 1, 0, 0, 0, 1));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/admin/kb-file/7/delete"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/kb-file"))
                .andExpect(flash().attributeExists("success"));
    }

    @Test
    @WithMockUser(username = "x", roles = "ADMIN")
    void rebuildRedirectsWithReport() throws Exception {
        when(fileService.rebuild()).thenReturn(new com.freshman.rag.dto.IndexReport(174, 5, 5, 173, 0, 3963));

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/admin/kb-file/rebuild"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/kb-file"))
                .andExpect(flash().attributeExists("success"));
    }

    /** 权限护栏：非 ADMIN 访问必须被挡（需求称 /admin/** 已由 SecurityConfig 限定，这里钉死它） */
    @Test
    @WithMockUser(username = "student", roles = "STUDENT")
    void studentIsForbidden() throws Exception {
        mockMvc.perform(get("/admin/kb-file")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "teacher", roles = "TEACHER")
    void teacherIsForbidden() throws Exception {
        mockMvc.perform(get("/admin/kb-file")).andExpect(status().isForbidden());
    }
}
