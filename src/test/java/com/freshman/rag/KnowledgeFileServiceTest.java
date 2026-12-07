package com.freshman.rag;

import com.freshman.entity.KbFileDoc;
import com.freshman.mapper.KbFileDocMapper;
import com.freshman.rag.dto.Chunk;
import com.freshman.rag.dto.IndexReport;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * KnowledgeFileService 单元测试：正文解析 + 上传校验 + 切分接入。
 *
 * 测试策略：
 *  - 真实构造 docx（POI）与 pdf（PDFBox）字节，**不用 mock 解析器** ——
 *    否则测的只是"我调了哪个方法"，抓不住"抽出来的正文到底对不对"。
 *  - 不连数据库、不调 Embedding API：Mapper 用 Mockito、Indexer 用 mock。
 *  - 覆盖重点（都是实际会踩的坑）：
 *      · GBK 编码的 txt（Windows 记事本"ANSI"另存）必须能正确解码，不能变乱码
 *      · UTF-8 BOM 必须剥掉，否则标题/首字符前会出现不可见字符
 *      · 扫描件 PDF（无文本层）必须抽到空并给出**专门的**可操作提示
 *      · 扩展名 / 大小 / 空文件三类校验必须拒绝
 *      · 入库的正文必须真的是"用 ChunkSplitter 能切成多块"的长文本
 */
class KnowledgeFileServiceTest {

    private KbFileDocMapper fileDocMapper;
    private KnowledgeIndexer indexer;
    private KnowledgeFileService service;

    /** 记录插入的实体，并按自增语义回填 id */
    private KbFileDoc lastInserted;

    @BeforeEach
    void setUp() {
        fileDocMapper = mock(KbFileDocMapper.class);
        indexer = mock(KnowledgeIndexer.class);
        when(indexer.rebuildAll(anyBoolean())).thenReturn(new IndexReport());

        // MyBatis-Plus 插入后会回填自增主键；mock 必须模拟这一点，
        // 否则 service 里的 "doc.getId() == null" 判断会误判为入库失败
        when(fileDocMapper.insert(any(KbFileDoc.class))).thenAnswer((Answer<Integer>) inv -> {
            KbFileDoc arg = inv.getArgument(0);
            arg.setId(1001L);
            lastInserted = arg;
            return 1;
        });

        service = new KnowledgeFileService(fileDocMapper, mock(com.freshman.mapper.KbDocumentMapper.class),
                mock(com.freshman.rag.store.KbStore.class), indexer);
    }

    // ==================== 1. txt / md ====================

    @Test
    void utf8TxtIsDecodedCorrectly() {
        String text = "2026年迎新政策补充说明\n\n第一条 报到时间为9月1日。第二条 需携带录取通知书。";
        String decoded = service.extractText("txt", text.getBytes(StandardCharsets.UTF_8));

        assertEquals(text, decoded, "UTF-8 中文 txt 应原样解出");
    }

    @Test
    void gbkTxtFallsBackAndIsNotMojibake() {
        // 模拟 Windows 记事本"ANSI"另存的 GBK 中文 txt
        byte[] gbk = "军训服装领取地点在第一食堂一楼。".getBytes(Charset.forName("GBK"));

        String decoded = service.extractText("txt", gbk);

        assertEquals("军训服装领取地点在第一食堂一楼。", decoded,
                "GBK 中文必须回退解码成功，绝不能变成 U+FFFD 乱码");
        assertFalse(decoded.contains("\uFFFD"), "回退解码后不应含替换字符");
    }

    @Test
    void utf8BomIsStrippedFromTxt() {
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] body = "标题".getBytes(StandardCharsets.UTF_8);
        byte[] bytes = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, bytes, 0, bom.length);
        System.arraycopy(body, 0, bytes, bom.length, body.length);

        String decoded = service.extractText("txt", bytes);

        assertEquals("标题", decoded, "UTF-8 BOM 必须被剥掉，否则首个字符会带不可见字符");
    }

    @Test
    void markdownUsesSamePlainTextPath() {
        String md = "# 迎新须知\n\n## 报到\n\n- 携带身份证\n- 携带录取通知书\n";
        assertEquals(md, service.extractText("md", md.getBytes(StandardCharsets.UTF_8)),
                "md 与 txt 走同一解码路径");
    }

    // ==================== 2. docx（真实 POI 文档） ====================

    @Test
    void docxExtractsBothParagraphsAndTableCells() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            // 段落
            doc.createParagraph().createRun().setText("迎新政策补充说明");
            // 表格：迎新文件常把关键数字放表里，只读段落会漏掉
            XWPFTable table = doc.createTable(2, 2);
            table.getRow(0).getCell(0).setText("项目");
            table.getRow(0).getCell(1).setText("金额");
            table.getRow(1).getCell(0).setText("住宿费");
            table.getRow(1).getCell(1).setText("1200元");
            doc.write(out);
            bytes = out.toByteArray();
        }

        String text = service.extractText("docx", bytes);

        assertTrue(text.contains("迎新政策补充说明"), "段落文本应被提取，实际：" + text);
        assertTrue(text.contains("住宿费") && text.contains("1200元"),
                "表格内容应被提取（XWPFWordExtractor 同时输出表格），实际：" + text);
    }

    @Test
    void corruptDocxThrowsWithFriendlyMessage() {
        byte[] notADocx = "this is definitely not a docx file".getBytes(StandardCharsets.UTF_8);

        KnowledgeFileService.FileParseException e = assertThrows(
                KnowledgeFileService.FileParseException.class,
                () -> service.extractText("docx", notADocx));

        assertTrue(e.getMessage().contains("Word"), "错误消息应说明是 Word 解析问题：" + e.getMessage());
    }

    // ==================== 3. pdf（真实 PDFBox 文档） ====================

    @Test
    void pdfWithTextLayerIsExtracted() throws Exception {
        byte[] bytes = buildPdf("Hello Freshman Orientation 2026");

        String text = service.extractText("pdf", bytes);

        assertTrue(text.contains("Hello Freshman Orientation 2026"),
                "有文本层的 PDF 应抽出正文，实际：" + text);
    }

    @Test
    void scannedPdfWithoutTextLayerYieldsBlankAndUploadGivesSpecificHint() throws Exception {
        // 只加一页、不写任何文字 —— 等价于扫描件（图片型 PDF，无文本层）
        byte[] blankPdf;
        try (PDDocument doc = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.save(out);
            blankPdf = out.toByteArray();
        }

        // 解析层：返回空白（不抛异常），由上层判定并给出针对性提示
        String text = service.extractText("pdf", blankPdf);
        assertTrue(text == null || text.isBlank(), "无文本层 PDF 应抽出空白，实际：" + text);

        // 上传层：必须明确提示"可能是扫描件无文本层"，而不是笼统的"解析失败"
        MockMultipartFile file = new MockMultipartFile("file", "scan.pdf", "application/pdf", blankPdf);
        KnowledgeFileService.FileParseException e = assertThrows(
                KnowledgeFileService.FileParseException.class, () -> service.ingest(file, null));
        assertTrue(e.getMessage().contains("扫描件"), "应明确提示扫描件：" + e.getMessage());
        assertTrue(e.getMessage().contains("文本层"), "应说明缺少文本层：" + e.getMessage());

        // 且**不能**留下半截数据
        verify(fileDocMapper, never()).insert(any(KbFileDoc.class));
    }

    // ==================== 4. 上传校验 ====================

    @Test
    void unsupportedExtensionIsRejected() {
        MockMultipartFile file = new MockMultipartFile("file", "policy.xlsx",
                "application/vnd.ms-excel", "x".getBytes(StandardCharsets.UTF_8));

        KnowledgeFileService.FileParseException e = assertThrows(
                KnowledgeFileService.FileParseException.class, () -> service.ingest(file, null));

        assertTrue(e.getMessage().contains("xlsx"), "应指出不支持的扩展名：" + e.getMessage());
        assertTrue(e.getMessage().contains("pdf"), "应列出支持的格式：" + e.getMessage());
        verify(fileDocMapper, never()).insert(any(KbFileDoc.class));
    }

    @Test
    void fileWithoutExtensionIsRejected() {
        MockMultipartFile file = new MockMultipartFile("file", "noext",
                "text/plain", "内容".getBytes(StandardCharsets.UTF_8));

        KnowledgeFileService.FileParseException e = assertThrows(
                KnowledgeFileService.FileParseException.class, () -> service.ingest(file, null));
        assertTrue(e.getMessage().contains("扩展名"), e.getMessage());
    }

    @Test
    void emptyFileIsRejected() {
        MockMultipartFile file = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);

        KnowledgeFileService.FileParseException e = assertThrows(
                KnowledgeFileService.FileParseException.class, () -> service.ingest(file, null));
        assertTrue(e.getMessage().contains("请选择") || e.getMessage().contains("为空"), e.getMessage());
    }

    @Test
    void whitespaceOnlyTxtIsRejectedAsUnparseable() {
        MockMultipartFile file = new MockMultipartFile("file", "blank.txt", "text/plain",
                "   \n\n  \t ".getBytes(StandardCharsets.UTF_8));

        KnowledgeFileService.FileParseException e = assertThrows(
                KnowledgeFileService.FileParseException.class, () -> service.ingest(file, null));
        assertTrue(e.getMessage().contains("文字"), e.getMessage());
        verify(fileDocMapper, never()).insert(any(KbFileDoc.class));
    }

    @Test
    void oversizedFileIsRejectedBeforeParsing() {
        // 11MB > 10MB 上限。用 byte[] 而不是真的读到内存也无妨，测试进程可控
        byte[] big = new byte[11 * 1024 * 1024];
        java.util.Arrays.fill(big, (byte) 'a');
        MockMultipartFile file = new MockMultipartFile("file", "big.txt", "text/plain", big);

        KnowledgeFileService.FileParseException e = assertThrows(
                KnowledgeFileService.FileParseException.class, () -> service.ingest(file, null));
        assertTrue(e.getMessage().contains("超过上限"), e.getMessage());
        verify(fileDocMapper, never()).insert(any(KbFileDoc.class));
    }

    // ==================== 5. 入库落点与标题 ====================

    @Test
    void ingestStoresExtractedTextAndDerivesTitleFromFileName() {
        String body = "第一条 报到时间。第二条 缴费方式。第三条 宿舍分配。";
        MockMultipartFile file = new MockMultipartFile("file", "2026迎新政策补充说明.txt",
                "text/plain", body.getBytes(StandardCharsets.UTF_8));

        KnowledgeFileService.IngestResult result = service.ingest(file, null);

        assertEquals(1001L, result.id());
        assertEquals("2026迎新政策补充说明", result.title(), "标题应取文件名去扩展名");
        assertEquals(body.length(), result.charCount());
        assertFalse(result.truncated());

        assertNotNull(lastInserted);
        assertEquals(body, lastInserted.getContent(), "入库的必须是解析出的正文");
        assertEquals("txt", lastInserted.getFileType());
        assertEquals("2026迎新政策补充说明.txt", lastInserted.getFileName(), "原始文件名要留档");
        assertEquals(Integer.valueOf(1), lastInserted.getStatus(), "默认启用，FileDocSource 才会抽取它");
        assertEquals(Integer.valueOf(body.length()), lastInserted.getCharCount());
    }

    @Test
    void customTitleWinsOverFileNameAndIsTrimmedToColumnWidth() {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain",
                "内容".getBytes(StandardCharsets.UTF_8));

        assertEquals("我填的标题", service.ingest(file, "  我填的标题  ").title(), "自定义标题应优先并 trim");

        // 标题列宽 varchar(300)：超长必须截断，否则严格模式下插入直接失败
        String longTitle = "标".repeat(350);
        KnowledgeFileService.IngestResult r = service.ingest(file, longTitle);
        assertEquals(300, r.title().length(), "标题应被截断到 300 字符");
    }

    @Test
    void ingestDoesNotTriggerRebuildByItself() {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain",
                "内容内容内容".getBytes(StandardCharsets.UTF_8));

        service.ingest(file, null);

        // 重建由调用方（Controller）统一触发，服务层不该偷偷重建 ——
        // 否则"上传成功后回显 IndexReport"会变成两次重建，白花钱
        verify(indexer, never()).rebuildAll(anyBoolean());
    }

    // ==================== 6. 与切分器的衔接（正文确实是长文本） ====================

    @Test
    void storedContentIsSplittableByChunkSplitter() {
        // 用真实切分器验证：文件正文进去后能被切成多块，而不是"一整块塞进去"。
        // 正文必须造得像真实文件：有换行分段、每段内容足够长。
        // 反例（第一版测试就踩了这个坑）：把 30 条挤成一行且每段仅 13 字，
        // 切分器会因"段内无句读可切 + 碎片全部低于 min-size"把它们合并回 1 块 ——
        // 那是**正确**行为，不是 bug。测试输入不对会得出"切分器坏了"的错误结论。
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 30; i++) {
            sb.append("第").append(i).append("条 关于迎新期间各项安排的具体规定，")
              .append("请新生务必仔细阅读并按要求准备相关材料，如有疑问请联系辅导员。\n\n");
        }
        String body = sb.toString();
        assertTrue(body.length() > 1200, "测试正文应足够长，实际 " + body.length() + " 字");

        MockMultipartFile file = new MockMultipartFile("file", "rules.txt", "text/plain",
                body.getBytes(StandardCharsets.UTF_8));

        service.ingest(file, null);
        assertNotNull(lastInserted);

        ChunkSplitter splitter = new ChunkSplitter();
        java.util.List<Chunk> chunks = splitter.split(lastInserted.getContent(),
                new ChunkSplitter.Options(400, 60, 30));

        assertTrue(chunks.size() > 1,
                "长文本应被切成多块，实际 " + chunks.size() + " 块（正文 " + body.length() + " 字）");
        for (Chunk c : chunks) {
            assertFalse(c.getContent().isBlank(), "不应产生空白块");
            assertTrue(c.getContent().length() <= 400,
                    "单块不应超过 size 上限，实际 " + c.getContent().length());
        }
    }

    @Test
    void contentOverLimitIsTruncatedAndFlagged() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < KnowledgeFileService.MAX_CONTENT_CHARS + 5000; i++) {
            sb.append('测');
        }
        MockMultipartFile file = new MockMultipartFile("file", "huge.txt", "text/plain",
                sb.toString().getBytes(StandardCharsets.UTF_8));

        KnowledgeFileService.IngestResult result = service.ingest(file, null);

        assertTrue(result.truncated(), "超限必须标记 truncated，供页面提醒管理员");
        assertEquals(KnowledgeFileService.MAX_CONTENT_CHARS, result.charCount());
        assertEquals(KnowledgeFileService.MAX_CONTENT_CHARS, lastInserted.getContent().length());
    }

    // ==================== 工具方法 ====================

    @Test
    void extensionParsingHandlesEdgeCases() {
        assertEquals("pdf", KnowledgeFileService.extensionOf("a.PDF"), "扩展名应转小写");
        assertEquals("docx", KnowledgeFileService.extensionOf("a.b.docx"), "只取最后一段");
        assertEquals("", KnowledgeFileService.extensionOf("noext"));
        assertEquals("", KnowledgeFileService.extensionOf("trailing."));
        assertEquals("", KnowledgeFileService.extensionOf(null));
    }

    @Test
    void titleFallbackNeverProducesEmptyTitle() {
        // kb_file_doc.title 是 NOT NULL：任何情况下都不能返回空串
        assertEquals("未命名文件", KnowledgeFileService.resolveTitle(null, ""));
        assertEquals("未命名文件", KnowledgeFileService.resolveTitle("  ", null));
        assertEquals(".gitignore", KnowledgeFileService.resolveTitle(null, ".gitignore"),
                "隐藏文件不应被去掉扩展名后变成空标题");
    }

    // ==================== 辅助：真造一个带文本层的 PDF ====================

    private static byte[] buildPdf(String line) throws Exception {
        try (PDDocument doc = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(PDType1Font.HELVETICA, 12);
                cs.newLineAtOffset(50, 700);
                cs.showText(line);
                cs.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }
}
