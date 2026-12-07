package com.freshman.it;

import com.freshman.rag.HybridRetriever;
import com.freshman.rag.KnowledgeFileService;
import com.freshman.rag.RagProperties;
import com.freshman.rag.dto.IndexReport;
import com.freshman.rag.dto.RetrievalResult;
import com.freshman.rag.dto.ScoredChunk;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 文件知识库的**真实端到端验证**：真实 MySQL（含既有 173 个已向量化 chunk）+ 真实 Embedding API。
 *
 * 这条链路是本次功能的核心主张，必须端到端证明：
 *   上传文件 → 解析正文入库 → 索引器切块向量化 → **能被检索到** → 删除后**不再被检索到**
 *
 * 运行（未配 key 会自动跳过）：
 *   mvn test -Dtest=KnowledgeFileIT -Dtest.excludedGroups=eval
 *
 * 成本：1 次文件块向量化（本测试约 10 个块）+ 1 次问题向量化，**分币级**。
 * 注意：索引重建复用旧向量，既有 173 块的向量不会重算、不重复付费。
 *
 * 数据安全：测试正文使用**虚构的**专有名词（星海书院 / 启航广场 / 蓝鲸助学金），
 * 确保命中的一定是本测试上传的文件，而不是既有 173 块里的内容。
 * 清理在 finally 中执行 —— 即使断言失败也不会在库里留垃圾。
 */
@Tag("it")
@SpringBootTest
class KnowledgeFileIT {

    /** 虚构专有名词：既有语料里绝不可能出现，用来保证"命中的是本次上传的文件" */
    private static final String UNIQUE_TERM = "星海书院";
    private static final String UNIQUE_TERM_2 = "蓝鲸助学金";

    @Autowired
    private KnowledgeFileService fileService;

    @Autowired
    private HybridRetriever retriever;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RagProperties ragProperties;

    private Long uploadedId;

    @Test
    void uploadFileBecomesRetrievableAndRemovalClearsItCompletely() {
        requireApiKey();

        String body = buildDistinctiveDocument();
        MockMultipartFile file = new MockMultipartFile("file", "2026迎新政策补充说明.txt",
                "text/plain", body.getBytes(StandardCharsets.UTF_8));

        try {
            // ---------- 1. 上传入库（只落 kb_file_doc，不触发重建） ----------
            KnowledgeFileService.IngestResult result = fileService.ingest(file, null);
            uploadedId = result.id();
            assertNotNull(uploadedId, "应拿到自增主键");
            assertEquals("2026迎新政策补充说明", result.title(), "标题默认取文件名去扩展名");
            assertEquals(body.length(), result.charCount());

            Integer rows = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_file_doc WHERE id = ?", Integer.class, uploadedId);
            assertEquals(1, rows, "正文应已落入 kb_file_doc");

            // ---------- 2. 重建索引：切块 + 向量化 ----------
            IndexReport report = fileService.rebuild();
            System.out.println("[KnowledgeFileIT] 重建报告=" + report);

            Long docId = jdbc.queryForObject(
                    "SELECT id FROM kb_document WHERE source_type = 'kb_file_doc' AND source_id = ?",
                    Long.class, uploadedId);
            assertNotNull(docId, "索引器应为该文件建一篇 kb_document");

            String title = jdbc.queryForObject("SELECT title FROM kb_document WHERE id = ?", String.class, docId);
            assertEquals("2026迎新政策补充说明", title, "kb_document.title 应取文件标题（引用展示用）");

            String urlPath = jdbc.queryForObject("SELECT url_path FROM kb_document WHERE id = ?", String.class, docId);
            assertNull(urlPath, "文件没有独立页面，url_path 应为 NULL（与 ai_knowledge 同一处理）");

            Integer chunks = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_chunk WHERE document_id = ?", Integer.class, docId);
            assertTrue(chunks != null && chunks > 1,
                    "长文档应被切成多块，实际 " + chunks + " 块（证明文件走的是 needsSplitting=true 的切分路径）");

            // 逐块校验切分质量：不超过 size 上限、不含空白块、偏移落在原文长度内，
            // 并且**块内容与原文按偏移切片完全一致**（这是最强的溯源不变量：
            // 证明 char_start/char_end 不是随手填的，引用定位一定准确）。
            // 这几条不依赖向量化，因此即使 Embedding 不可用也能证明**切分**本身是对的。
            List<java.util.Map<String, Object>> chunkRows = jdbc.queryForList(
                    "SELECT chunk_index, content, char_start, char_end FROM kb_chunk "
                            + "WHERE document_id = ? ORDER BY chunk_index", docId);
            assertEquals(chunks.intValue(), chunkRows.size(), "查出的块数应与计数一致");
            List<String> chunkTexts = new ArrayList<>();
            int prevEnd = 0;
            for (int i = 0; i < chunkRows.size(); i++) {
                var row = chunkRows.get(i);
                String content = String.valueOf(row.get("content"));
                assertEquals(i, ((Number) row.get("chunk_index")).intValue(), "chunk_index 应连续从 0 开始");
                assertFalse(content.isBlank(), "第 " + i + " 块不应为空白");
                assertTrue(content.length() <= 400,
                        "第 " + i + " 块长度 " + content.length() + " 不应超过 chunk.size=400");

                int cs = ((Number) row.get("char_start")).intValue();
                int ce = ((Number) row.get("char_end")).intValue();
                assertTrue(cs >= 0 && ce > cs && ce <= body.length(),
                        "第 " + i + " 块偏移应落在原文范围内：[" + cs + "," + ce + ") / 原文 " + body.length());
                assertEquals(content, body.substring(cs, ce),
                        "第 " + i + " 块的正文必须与原文按偏移切片完全一致（引用溯源的前提）");

                // 前一块终点与本块起点之间**只允许是空白字符**。
                // 依据：ChunkSplitter 产出每块时会 trim 首尾空白，而 overlap 的起点又必须
                // 回退到句末标点之后（不允许从句中间截断），所以块与块之间可能剩下
                // 恰好被 trim 掉的换行/空格（实测就是 1 个换行）。
                // 这是**有意的**设计，不是空洞；真正要禁止的是"丢掉了非空白正文"。
                if (i > 0) {
                    String between = body.substring(prevEnd, cs);
                    assertTrue(between.isBlank(),
                            "第 " + i + " 块与上一块之间只能被 trim 掉空白，实际夹着内容：[" + between + "]");
                }
                prevEnd = Math.max(prevEnd, ce);
                chunkTexts.add(content);
            }

            // 无损性断言：把各块用空格连接、空白归一化后，必须等于原文的空白归一化结果。
            //
            // 为什么必须"用空格连接"而不是直接首尾相接：切分器产出每块时会 trim 掉首尾空白，
            // 块与块之间原本的段分隔（\n\n，实测每处恰好 2 个字符）落在 char_end 之外，
            // 不会被存进任何一块的 content。直接拼会丢掉这 2 个字符，
            // 而归一化会把原文的 \n\n 压成 1 个空格 —— 于是拼接结果就"少了一个空格"。
            // 补上分隔符再比较，语义才对齐（块本来就是分开存储、分开召回的）。
            //
            // 这条断言锁住两件事：块内容没被改写、正文没有任何非空白字符丢失。
            assertEquals(normalizeWhitespace(body), normalizeWhitespace(String.join(" ", chunkTexts)),
                    "各块（按分隔符合并、空白归一化）必须等于原文，证明切块无损");

            Integer embedded = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_chunk WHERE document_id = ? AND status = 1 AND embedding IS NOT NULL",
                    Integer.class, docId);
            assertEquals(chunks, embedded, "全部块都应向量化成功（status=1 且 embedding 非空）");

            // ---------- 3. 检索：文件里才有的内容必须能被检索到 ----------
            RetrievalResult hit = retriever.retrieve(UNIQUE_TERM + "的线上学习平台叫什么", 5);
            assertTrue(hit.hasQualifiedMaterial(), "应检索到合格材料（gateMode=" + hit.getGateMode()
                    + ", topScore=" + hit.getTopScore() + "）");

            ScoredChunk topHit = hit.getChunks().stream()
                    .filter(c -> KnowledgeFileService.SOURCE_TYPE.equals(c.getSourceType()))
                    .findFirst()
                    .orElse(null);
            assertNotNull(topHit, "检索结果中应包含来源为 kb_file_doc 的块，实际来源="
                    + hit.getChunks().stream().map(ScoredChunk::getSourceType).toList());
            assertEquals(uploadedId, topHit.getSourceId(), "命中的必须是本次上传的文件");
            assertEquals("2026迎新政策补充说明", topHit.getTitle(), "引用标题应是文件标题（学生看到的就是它）");
            assertNotNull(topHit.getSnippet(), "引用应带摘要供前端展开");

            System.out.println("[KnowledgeFileIT] 命中来源=" + topHit.getSourceType()
                    + " title=" + topHit.getTitle()
                    + " vectorCosine=" + topHit.getVectorCosine()
                    + " snippet=" + topHit.getSnippet());

            // 第二个虚构词也应能命中同一个文件（证明是内容被索引，不是碰巧关键词匹配）
            RetrievalResult hit2 = retriever.retrieve(UNIQUE_TERM_2 + "的申请条件是什么", 5);
            assertTrue(hit2.getChunks().stream()
                            .anyMatch(c -> KnowledgeFileService.SOURCE_TYPE.equals(c.getSourceType())),
                    "第二个虚构词也应命中该文件");

            // ---------- 4. 删除：连同索引一起清干净，不能再被检索到 ----------
            int cleaned = fileService.remove(uploadedId);
            assertEquals(1, cleaned, "应清理 1 篇 kb_document");
            uploadedId = null;   // 已删除，finally 无需再清

            fileService.rebuild();

            assertEquals(0, count("kb_file_doc", "id = ?", result.id()), "kb_file_doc 行应已删除");
            assertEquals(0, count("kb_document", "id = ?", docId),
                    "kb_document 应已删除（否则是孤儿数据）");
            assertEquals(0, count("kb_chunk", "document_id = ?", docId),
                    "kb_chunk 应已全部删除（否则被删文件的内容会继续被检索到）");

            // 内存索引也应已刷新：再问同一问题，不应再命中该文件
            RetrievalResult afterDelete = retriever.retrieve(UNIQUE_TERM + "的线上学习平台叫什么", 5);
            assertTrue(afterDelete.getChunks().stream()
                            .noneMatch(c -> KnowledgeFileService.SOURCE_TYPE.equals(c.getSourceType())),
                    "删除后不应再检索到该文件的内容");

        } finally {
            // 清理：任何一步失败都不在库里留测试垃圾
            if (uploadedId != null) {
                try {
                    fileService.remove(uploadedId);
                    fileService.rebuild();
                } catch (Exception e) {
                    System.out.println("[KnowledgeFileIT] 清理失败（需人工检查）：" + e.getMessage());
                }
            }
        }
    }

    /**
     * 造一份"文件里才有"的正文：含虚构专有名词、多段落、长度足以切成多块。
     * 结构刻意做成真实政策的编号条目形式（切分器会按 "第N条" 与空行分段）。
     */
    private String buildDistinctiveDocument() {
        StringBuilder sb = new StringBuilder();
        sb.append("2026级新生迎新政策补充说明\n\n");
        sb.append("第一条 ").append(UNIQUE_TERM)
          .append("是学校为本届新生新建的线上学习平台，报到后需在三天内完成实名注册，")
          .append("注册入口位于迎新系统首页右上角，使用学号与身份证后六位登录。\n\n");
        sb.append("第二条 ").append(UNIQUE_TERM_2)
          .append("面向家庭经济困难的新生发放，申请条件是家庭年收入低于当地最低生活保障线，")
          .append("并需提交户籍所在地民政部门盖章的证明材料，申请截止时间为报到后两周内。\n\n");
        sb.append("第三条 报到当天校内主要通道启航广场将实行单向通行管制，")
          .append("送新生的私家车须从东门进入、北门驶离，全程听从现场志愿者引导。\n\n");
        sb.append("第四条 军训服装在第一食堂一楼统一发放，尺码不合适的可当场更换一次，")
          .append("更换后不再受理。军训期间每日早晨六点三十分在启航广场集合点名。\n\n");
        sb.append("第五条 宿舍分配结果可在迎新系统个人中心查询，")
          .append("对分配结果有异议的，可在报到后三日内向所在学院学生工作办公室提出复核申请。\n\n");
        return sb.toString();
    }

    private void requireApiKey() {
        String key = ragProperties.getEmbedding().getApiKey();
        Assumptions.assumeTrue(key != null && !key.isBlank(),
                "未配置 Embedding API Key，跳过需要真实向量化的端到端验证");
    }

    private int count(String table, String where, Object arg) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + where, Integer.class, arg);
        return n == null ? 0 : n;
    }

    /**
     * 空白归一化：把连续空白折叠成单个空格并 trim。
     *
     * 用途见测试内的无损性断言 —— 切分器会 trim 掉每块首尾空白（含作为段分隔的换行），
     * 所以原文与"各块拼接结果"的差异只允许出现在空白上。
     * 中文正文里换行/空格本身不承载语义，归一化后比较是合理的等价判定。
     */
    private static String normalizeWhitespace(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").trim();
    }
}
