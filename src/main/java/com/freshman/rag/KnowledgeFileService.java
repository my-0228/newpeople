package com.freshman.rag;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.freshman.entity.KbDocument;
import com.freshman.entity.KbFileDoc;
import com.freshman.mapper.KbDocumentMapper;
import com.freshman.mapper.KbFileDocMapper;
import com.freshman.rag.dto.IndexReport;
import com.freshman.rag.store.KbStore;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 文件知识库服务：上传文件 → 解析正文 → 落 kb_file_doc → 触发索引重建 / 删除清理
 *
 * 设计要点（对应开发方案 §5）：
 *  1. **解析与入库只做本表**；切块、向量化全部交给现有的 KnowledgeIndexer，
 *     所以本类不重复实现任何切分逻辑（否则两处规则迟早不一致）。
 *  2. **删除必须显式清索引**：索引器只处理"仍存在的来源"，被删文件的
 *     kb_document / kb_chunk 不会自动消失，会变成孤儿数据继续参与检索。
 *  3. **每次上传都全量 rebuildAll(false) 不亏钱**：索引器的增量语义按
 *     content_hash 复用旧向量，只有新文件的块才真正调 Embedding API；
 *     这样还顺带获得失败块（status=2）自愈能力。
 *
 * 所属模块：AI 智能问答模块 / RAG
 * @author AI Module Team
 * @version 1.0
 */
@Service
public class KnowledgeFileService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeFileService.class);

    /** 本功能在 kb_document.source_type 上占用的标识，必须与 FileDocSource 一致 */
    public static final String SOURCE_TYPE = "kb_file_doc";

    /** 支持的扩展名（小写，不含点） */
    public static final Set<String> SUPPORTED_EXT = Set.of("txt", "md", "docx", "pdf");

    /** 单文件大小上限，与 spring.servlet.multipart.max-file-size 保持一致 */
    public static final long MAX_FILE_SIZE = 10L * 1024 * 1024;

    /** 正文截断上限（≈750 个 400 字块，控制单次同步重建耗时与 Embedding 成本） */
    public static final int MAX_CONTENT_CHARS = 300_000;

    /** 标题长度上限，与 kb_document.title 列宽（varchar(300)）一致 */
    private static final int MAX_TITLE = 300;

    private final KbFileDocMapper fileDocMapper;
    private final KbDocumentMapper documentMapper;
    private final KbStore store;
    private final KnowledgeIndexer indexer;

    public KnowledgeFileService(KbFileDocMapper fileDocMapper,
                                KbDocumentMapper documentMapper,
                                KbStore store,
                                KnowledgeIndexer indexer) {
        this.fileDocMapper = fileDocMapper;
        this.documentMapper = documentMapper;
        this.store = store;
        this.indexer = indexer;
    }

    // ==================== 上传入库 ====================

    /**
     * 上传并入库（**不含**索引重建，由调用方决定何时重建）
     *
     * @param file  上传的文件，扩展名必须 ∈ {txt, md, docx, pdf}
     * @param title 可选自定义标题，为空时取文件名去扩展名
     * @return 入库结果（含是否被截断），供页面回显
     * @throws FileParseException 校验失败或解析失败（消息可直接展示给管理员）
     */
    public IngestResult ingest(MultipartFile file, String title) {
        // ---------- 1. 非空校验 ----------
        if (file == null || file.isEmpty()) {
            throw new FileParseException("请选择要上传的文件");
        }

        // ---------- 2. 扩展名校验 ----------
        String originalName = file.getOriginalFilename();
        String ext = extensionOf(originalName);
        if (ext.isEmpty()) {
            throw new FileParseException("无法识别文件扩展名，仅支持 " + String.join(" / ", sortedExt()));
        }
        if (!SUPPORTED_EXT.contains(ext)) {
            throw new FileParseException("不支持的文件格式（." + ext + "），仅支持 " + String.join(" / ", sortedExt()));
        }

        // ---------- 3. 大小校验（与 multipart 配置双保险；超限时容器通常已先拒绝） ----------
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new FileParseException("文件大小 " + mb(file.getSize())
                    + "MB 超过上限 " + (MAX_FILE_SIZE / 1024 / 1024) + "MB");
        }

        // ---------- 4. 读取字节并解析正文 ----------
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (Exception e) {
            throw new FileParseException("读取上传文件失败：" + e.getMessage());
        }
        if (bytes.length == 0) {
            throw new FileParseException("文件内容为空");
        }

        String content = extractText(ext, bytes);
        if (content == null || content.isBlank()) {
            // PDF 抽不到文本是**最常见**的一种失败，必须给出可操作的提示，而不是笼统的"解析失败"
            if ("pdf".equals(ext)) {
                throw new FileParseException("未能从该 PDF 中提取到任何文字，它很可能是**扫描件（图片型 PDF），没有文本层**。"
                        + "请改用带文本层的 PDF，或先用 OCR 工具转换后再上传（OCR 属后续扩展，本期不支持）");
            }
            throw new FileParseException("未能从该文件中提取到任何文字，请确认文件内容非空且不是纯图片");
        }

        // ---------- 5. 截断（双保险，防超大文件拖慢同步重建） ----------
        boolean truncated = false;
        if (content.length() > MAX_CONTENT_CHARS) {
            content = content.substring(0, MAX_CONTENT_CHARS);
            truncated = true;
            log.warn("[文件知识库] 文件 {} 正文 {} 字符，超过上限 {}，已截断",
                    originalName, content.length(), MAX_CONTENT_CHARS);
        }

        // ---------- 6. 落库（本表只存原始材料，切块归索引器） ----------
        KbFileDoc doc = new KbFileDoc();
        doc.setTitle(resolveTitle(title, originalName));
        doc.setFileName(originalName);
        doc.setFileType(ext);
        doc.setContent(content);
        doc.setCharCount(content.length());
        doc.setStatus(1);
        fileDocMapper.insert(doc);
        if (doc.getId() == null) {
            throw new FileParseException("文件入库失败：未拿到自增主键");
        }

        log.info("[文件知识库] 入库成功：id={}, title={}, type={}, chars={}, truncated={}",
                doc.getId(), doc.getTitle(), ext, content.length(), truncated);
        return new IngestResult(doc.getId(), doc.getTitle(), content.length(), truncated);
    }

    // ==================== 删除（必须清索引） ====================

    /**
     * 删除文件并清理它产生的索引数据
     *
     * 流程（顺序不能变，先清索引再删源行）：
     *  1. 查 kb_document where source_type='kb_file_doc' and source_id=id；
     *  2. 对每个命中文档：删全部 kb_chunk + 删 kb_document 行；
     *  3. 删 kb_file_doc 行。
     *
     * 内存索引（VectorIndex / KeywordRetriever）由调用方在事务外统一刷新，
     * 避免在删除循环里反复重建。
     *
     * @return 被清理的 kb_document 数量（0 表示该文件从未成功索引过）
     */
    public int remove(Long id) {
        if (id == null) {
            throw new FileParseException("缺少文件ID");
        }
        KbFileDoc exists = fileDocMapper.selectById(id);
        if (exists == null) {
            throw new FileParseException("文件不存在或已被删除（id=" + id + "）");
        }

        int cleaned = 0;
        List<KbDocument> docs = documentMapper.selectList(new LambdaQueryWrapper<KbDocument>()
                .eq(KbDocument::getSourceType, SOURCE_TYPE)
                .eq(KbDocument::getSourceId, id));
        for (KbDocument d : docs) {
            if (d.getId() == null) {
                continue;
            }
            store.deleteChunks(d.getId());
            documentMapper.deleteById(d.getId());
            cleaned++;
        }

        fileDocMapper.deleteById(id);
        log.info("[文件知识库] 删除完成：id={}, title={}, 清理 kb_document {} 篇", id, exists.getTitle(), cleaned);
        return cleaned;
    }

    // ==================== 查询（供管理页装配） ====================

    /** 列出全部文件（新上传的排前面） */
    public List<KbFileDoc> listAll() {
        return fileDocMapper.selectList(new LambdaQueryWrapper<KbFileDoc>()
                .orderByDesc(KbFileDoc::getId));
    }

    /**
     * 一次查询装配"文件 + 知识块数"列表
     *
     * 为什么不在循环里逐条查：文件列表可能有几十行，那就是 N+1 次查询。
     * 这里先按 source_id 批量取 kb_document，再在内存里归并。
     */
    public List<KbFileRow> listWithChunkCount() {
        List<KbFileDoc> files = listAll();
        if (files.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(files.size());
        for (KbFileDoc f : files) {
            ids.add(f.getId());
        }

        Map<Long, KbDocument> bySourceId = new HashMap<>();
        List<KbDocument> docs = documentMapper.selectList(new LambdaQueryWrapper<KbDocument>()
                .eq(KbDocument::getSourceType, SOURCE_TYPE)
                .in(KbDocument::getSourceId, ids));
        for (KbDocument d : docs) {
            if (d.getSourceId() != null) {
                bySourceId.put(d.getSourceId(), d);
            }
        }

        List<KbFileRow> rows = new ArrayList<>(files.size());
        for (KbFileDoc f : files) {
            KbDocument d = bySourceId.get(f.getId());
            rows.add(new KbFileRow(f, d == null ? 0 : nz(d.getChunkCount())));
        }
        return rows;
    }

    /** 统计已入库文件数，供仪表盘/页面头部展示 */
    public long countAll() {
        return fileDocMapper.selectCount(null);
    }

    // ==================== 索引重建（统一入口，便于集中记录日志） ====================

    /**
     * 重建知识库索引（增量）
     *
     * force=false：未变更文档整篇跳过、未变更块复用旧向量，**只对新内容付费**。
     * 上传/删除后都由本方法收口，页面再回显 IndexReport 摘要。
     */
    public IndexReport rebuild() {
        IndexReport report = indexer.rebuildAll(false);
        log.info("[文件知识库] 索引重建完成：{}", report);
        return report;
    }

    // ==================== 文本解析 ====================

    /**
     * 按扩展名分派解析。包级可见，便于单元测试直接调用（不经 MultipartFile）。
     *
     * @param ext   小写扩展名，必须是 SUPPORTED_EXT 之一
     * @param bytes 文件字节
     * @return 解析出的正文（可能为空串，由调用方判定并给出针对性提示）
     * @throws FileParseException 解析过程失败（消息面向管理员）
     */
    String extractText(String ext, byte[] bytes) {
        switch (ext) {
            case "txt":
            case "md":
                return decodePlainText(bytes);
            case "docx":
                return extractDocx(bytes);
            case "pdf":
                return extractPdf(bytes);
            default:
                throw new FileParseException("不支持的文件格式：." + ext);
        }
    }

    /**
     * txt / md 解码：先按 **UTF-8 严格模式**解码，失败再回退 GBK。
     *
     * 为什么不能直接 new String(bytes, UTF_8)：Java 的默认替换行为会把非法字节
     * 静默变成 U+FFFD，中文 txt 如果是 GBK（Windows 记事本"ANSI"另存就会这样）
     * 就会得到满篇乱码，而且**不报任何错**，管理员只会觉得"AI 答得乱七八糟"。
     * 用 CodingErrorAction.REPORT 让非法序列抛异常，从而能可靠地回退。
     */
    String decodePlainText(byte[] bytes) {
        // 去掉 UTF-8 BOM（记事本"UTF-8 with BOM"另存会带，否则标题首字符会变成不可见字符）
        int offset = 0;
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            offset = 3;
        }

        String utf8 = strictDecode(bytes, offset, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return utf8;
        }
        // UTF-8 解码失败 → 回退 GBK（GBK 对 ASCII 兼容，能覆盖绝大多数中文遗留文件）
        String gbk = strictDecode(bytes, offset, java.nio.charset.Charset.forName("GBK"));
        if (gbk != null) {
            log.info("[文件知识库] 文件非 UTF-8 编码，已按 GBK 解码成功");
            return gbk;
        }
        // 两种编码都不成立：用 UTF-8 的替换模式兜底，至少不丢内容（会含少量 U+FFFD）
        log.warn("[文件知识库] UTF-8 与 GBK 严格解码均失败，改用替换模式兜底（正文可能含少量乱码字符）");
        return new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8);
    }

    /** 严格解码：非法字节序列返回 null（而不是静默替换） */
    private static String strictDecode(byte[] bytes, int offset, java.nio.charset.Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer cb = decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset));
            return cb.toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * docx 解析：XWPFWordExtractor.getText() 会同时输出**段落与表格**文本，
     * 比只遍历 paragraphs 更完整（迎新政策这类文件经常把关键数字放在表里）。
     */
    String extractDocx(byte[] bytes) {
        try (InputStream in = new ByteArrayInputStream(bytes);
             XWPFDocument doc = new XWPFDocument(in);
             XWPFWordExtractor extractor = new XWPFWordExtractor(doc)) {
            return extractor.getText();
        } catch (Exception e) {
            throw new FileParseException("解析 Word 文档失败（文件可能已损坏，或不是真正的 .docx 格式）：" + e.getMessage());
        }
    }

    /**
     * pdf 解析：PDFTextStripper + setSortByPosition(true)。
     * 开启位置排序是因为 pdf 内部文本流不保证阅读顺序（尤其多栏排版），
     * 不排序时抽出来的正文会前后错乱，切块后语义完全对不上。
     */
    String extractPdf(byte[] bytes) {
        try (InputStream in = new ByteArrayInputStream(bytes);
             PDDocument pd = PDDocument.load(in)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(pd);
        } catch (Exception e) {
            throw new FileParseException("解析 PDF 失败（文件可能已加密、损坏或不是真正的 PDF）：" + e.getMessage());
        }
    }

    // ==================== 工具方法 ====================

    /** 取小写扩展名（不含点）；无扩展名时返回空串 */
    static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 标题：优先用管理员填的，否则取文件名去扩展名；统一截断到列宽 */
    static String resolveTitle(String customTitle, String originalName) {
        String t = customTitle == null ? "" : customTitle.trim();
        if (t.isEmpty()) {
            String name = originalName == null ? "" : originalName.trim();
            int dot = name.lastIndexOf('.');
            // 只去掉最后一段扩展名；隐藏文件（.gitignore）不去，避免标题变空串
            t = (dot > 0) ? name.substring(0, dot) : name;
        }
        if (t.isEmpty()) {
            t = "未命名文件";
        }
        return t.length() <= MAX_TITLE ? t : t.substring(0, MAX_TITLE);
    }

    private static List<String> sortedExt() {
        List<String> list = new ArrayList<>(SUPPORTED_EXT);
        Collections.sort(list);
        return list;
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.2f", bytes / 1024.0 / 1024.0);
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }

    // ==================== 内部类型 ====================

    /**
     * 文件解析/校验失败。
     * 独立成一个异常类型，是为了让 Controller 能精确捕获"可展示给管理员的原因"，
     * 而把真正的系统异常交给全局错误处理，避免把堆栈信息糊到页面上。
     */
    public static class FileParseException extends RuntimeException {
        public FileParseException(String message) {
            super(message);
        }
    }

    /** 上传入库结果 */
    public record IngestResult(Long id, String title, int charCount, boolean truncated) {}

    /** 管理页列表行：文件 + 它在 kb_document 里的实际知识块数 */
    public record KbFileRow(KbFileDoc file, int chunkCount) {}
}
