package com.freshman.controller;

import com.freshman.rag.KnowledgeFileService;
import com.freshman.rag.dto.IndexReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * 文件知识库后台控制器
 *
 * 权限：仅 ADMIN —— /admin/** 已被 SecurityConfig 限定为 hasRole("ADMIN")，
 *       因此本控制器**无需**再写任何权限代码（与 AdminController 同一约定）。
 *
 * 页面风格与 flash 回显方式刻意与 AdminController / UploadController 保持一致
 * （RedirectAttributes.addFlashAttribute + redirect），便于统一维护。
 *
 * 所属模块：AI 智能问答模块 / RAG + 系统管理
 * @author AI Module Team
 * @version 1.0
 */
@Controller
@RequestMapping("/admin/kb-file")
public class KnowledgeFileController {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeFileController.class);

    private final KnowledgeFileService fileService;

    public KnowledgeFileController(KnowledgeFileService fileService) {
        this.fileService = fileService;
    }

    /** 管理页：上传表单 + 已入库文件列表（含每个文件的实际知识块数） */
    @GetMapping
    public String page(Model model) {
        model.addAttribute("rows", fileService.listWithChunkCount());
        model.addAttribute("fileCount", fileService.countAll());
        model.addAttribute("supportedExt", "txt / md / docx / pdf");
        model.addAttribute("maxMb", KnowledgeFileService.MAX_FILE_SIZE / 1024 / 1024);
        model.addAttribute("maxChars", KnowledgeFileService.MAX_CONTENT_CHARS);
        return "admin/kb-files";
    }

    /**
     * 上传并入库，随后**同步**全量增量重建
     *
     * 注意：重建是同步的，文件越大等待越久，页面上已写明提示。
     * 用户上传 10MB / 30 万字符的极端文件时，本次请求会包含数百个块的向量化耗时。
     */
    @PostMapping("/upload")
    public String upload(@RequestParam("file") MultipartFile file,
                         @RequestParam(value = "title", required = false) String title,
                         RedirectAttributes ra) {
        KnowledgeFileService.IngestResult result;
        try {
            result = fileService.ingest(file, title);
        } catch (KnowledgeFileService.FileParseException e) {
            // 可预期的失败：原样把原因展示给管理员（例如扫描件 PDF 的提示）
            ra.addFlashAttribute("error", e.getMessage());
            return "redirect:/admin/kb-file";
        }

        // 入库成功但索引失败不应让管理员以为"整个操作失败"：两者分开回显
        try {
            IndexReport report = fileService.rebuild();
            ra.addFlashAttribute("success", String.format(
                    "文件《%s》入库成功（%d 字符），索引重建完成：全库 %d 篇文档 / %d 个知识块，"
                            + "本次新向量化 %d 块，复用跳过 %d 块，失败 %d 块，耗时 %d ms",
                    result.title(), result.charCount(), report.getDocumentCount(), report.getChunkCount(),
                    report.getEmbeddedCount(), report.getSkippedCount(), report.getFailedCount(), report.getCostMs()));
            if (result.truncated()) {
                ra.addFlashAttribute("warning", String.format(
                        "该文件正文超过 %d 字符，已截断入库（仅前 %d 字符进入知识库）",
                        KnowledgeFileService.MAX_CONTENT_CHARS, KnowledgeFileService.MAX_CONTENT_CHARS));
            }
            if (report.getFailedCount() > 0) {
                ra.addFlashAttribute("warning", String.format(
                        "%d 个知识块向量化失败（已标记 status=2），可稍后点【重建索引】重试，失败块会自愈",
                        report.getFailedCount()));
            }
        } catch (Exception e) {
            // 文件已经进库了，所以这里必须说清"入库成功、索引失败"，否则管理员会以为白传了
            log.warn("[文件知识库] 文件已入库但索引重建失败：id={}, {}", result.id(), e.getMessage());
            ra.addFlashAttribute("warning", String.format(
                    "文件《%s》已入库成功（%d 字符），但索引重建失败：%s。可点击【重建索引】重试，无需重新上传",
                    result.title(), result.charCount(), e.getMessage()));
        }
        return "redirect:/admin/kb-file";
    }

    /** 删除文件并清理它的知识块（不清索引会留下继续被检索到的孤儿数据） */
    @PostMapping("/{id}/delete")
    public String delete(@PathVariable Long id, RedirectAttributes ra) {
        try {
            int cleaned = fileService.remove(id);
            IndexReport report = fileService.rebuild();
            ra.addFlashAttribute("success", String.format(
                    "删除成功：已清理 %d 篇索引文档及其全部知识块，索引重建完成（全库 %d 篇文档 / %d 个知识块）",
                    cleaned, report.getDocumentCount(), report.getChunkCount()));
        } catch (KnowledgeFileService.FileParseException e) {
            ra.addFlashAttribute("error", e.getMessage());
        } catch (Exception e) {
            log.warn("[文件知识库] 删除失败：id={}, {}", id, e.getMessage());
            ra.addFlashAttribute("error", "删除失败：" + e.getMessage());
        }
        return "redirect:/admin/kb-file";
    }

    /** 手动重建索引（兜底入口；正常上传/删除已自动触发） */
    @PostMapping("/rebuild")
    public String rebuild(RedirectAttributes ra) {
        try {
            IndexReport report = fileService.rebuild();
            ra.addFlashAttribute("success", String.format(
                    "索引重建完成：全库 %d 篇文档 / %d 个知识块，本次新向量化 %d 块，复用跳过 %d 块，失败 %d 块，耗时 %d ms",
                    report.getDocumentCount(), report.getChunkCount(), report.getEmbeddedCount(),
                    report.getSkippedCount(), report.getFailedCount(), report.getCostMs()));
        } catch (Exception e) {
            log.warn("[文件知识库] 手动重建失败：{}", e.getMessage());
            ra.addFlashAttribute("error", "索引重建失败：" + e.getMessage());
        }
        return "redirect:/admin/kb-file";
    }
}
