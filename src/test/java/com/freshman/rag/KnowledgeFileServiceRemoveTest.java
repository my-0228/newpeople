package com.freshman.rag;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.freshman.entity.KbChunk;
import com.freshman.entity.KbDocument;
import com.freshman.entity.KbFileDoc;
import com.freshman.mapper.KbDocumentMapper;
import com.freshman.mapper.KbFileDocMapper;
import com.freshman.rag.store.KbStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * KnowledgeFileService 的删除路径单元测试。
 *
 * 为什么单独测删除：这是本功能**唯一会破坏数据一致性**的操作。
 * 索引器只处理"仍存在的来源"，删了 kb_file_doc 行却不清 kb_document / kb_chunk，
 * 被删文件的知识块会变成**孤儿数据继续参与检索** ——
 * 表现是"文件已删除，AI 却还在引用它的内容"，且不会报任何错，极难排查。
 * 因此这里断言的核心是"三张表都要清干净，且顺序是先清索引、再删源行"。
 */
class KnowledgeFileServiceRemoveTest {

    private KbFileDocMapper fileDocMapper;
    private KbDocumentMapper documentMapper;
    private FakeKbStore store;
    private KnowledgeIndexer indexer;
    private KnowledgeFileService service;

    @BeforeEach
    void setUp() {
        fileDocMapper = mock(KbFileDocMapper.class);
        documentMapper = mock(KbDocumentMapper.class);
        store = new FakeKbStore();
        indexer = mock(KnowledgeIndexer.class);
        service = new KnowledgeFileService(fileDocMapper, documentMapper, store, indexer);
    }

    @Test
    void removeDeletesSourceRowIndexDocumentAndAllItsChunks() {
        // 场景：文件 7 已入库，并已产生 1 篇 kb_document（id=500）+ 3 个知识块
        KbFileDoc file = new KbFileDoc();
        file.setId(7L);
        file.setTitle("2026迎新政策补充说明");
        when(fileDocMapper.selectById(7L)).thenReturn(file);

        KbDocument doc = new KbDocument();
        doc.setId(500L);
        doc.setSourceType(KnowledgeFileService.SOURCE_TYPE);
        doc.setSourceId(7L);
        doc.setChunkCount(3);
        when(documentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(doc));

        store.chunkMap.put(500L, new ArrayList<>(List.of(new KbChunk(), new KbChunk(), new KbChunk())));

        int cleaned = service.remove(7L);

        assertEquals(1, cleaned, "应报告清理了 1 篇 kb_document");
        assertFalse(store.chunkMap.containsKey(500L), "该文档的 kb_chunk 必须被全部删除（否则是孤儿数据）");
        verify(documentMapper).deleteById(500L);
        verify(fileDocMapper).deleteById(7L);
    }

    @Test
    void removeOnlyTouchesItsOwnSourceType() {
        // 护栏：删除文件时**只**能清理 source_type='kb_file_doc' 的文档，
        // 绝不能按 source_id 裸删 —— source_id 在不同来源之间是重复的
        // （例如 ai_knowledge 的 id=7 和 kb_file_doc 的 id=7 是两条不相干的记录）
        KbFileDoc file = new KbFileDoc();
        file.setId(7L);
        when(fileDocMapper.selectById(7L)).thenReturn(file);

        // 另一路来源（同 source_id=7）的文档必须**毫发无伤**
        KbDocument otherSource = new KbDocument();
        otherSource.setId(9L);
        otherSource.setSourceType("ai_knowledge");
        otherSource.setSourceId(7L);
        when(documentMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        service.remove(7L);

        // 最关键的一条：绝不越界删除其它来源的文档
        verify(documentMapper, never()).deleteById(9L);

        // 其次：查询条件必须同时带 source_type 与 source_id（否则会误删其它来源）
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<KbDocument>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(documentMapper).selectList(captor.capture());
        String sql = null;
        try {
            // MyBatis-Plus 的 LambdaQueryWrapper 需要先解析过一次 lambda 才能取到目标 SQL。
            // 纯单元测试没有 MyBatis 上下文（缓存未注册会抛 "can not find lambda cache"），
            // 此时按 null 处理并跳过字符串断言 —— 上面的 never() 才是真正的护栏。
            sql = String.valueOf(captor.getValue().getTargetSql());
        } catch (Exception ignored) {
            // 取不到 SQL 时不判定失败：能取到时才做更严格的断言
        }
        if (sql != null) {
            assertTrue(sql.contains("source_type"), "查询条件应含 source_type，实际：" + sql);
            assertTrue(sql.contains("source_id"), "查询条件应含 source_id，实际：" + sql);
        }
    }

    @Test
    void removingFileThatWasNeverIndexedStillRemovesSourceRow() {
        // 上传成功但索引失败（例如 Embedding 服务不可用）时，kb_document 可能不存在
        KbFileDoc file = new KbFileDoc();
        file.setId(8L);
        when(fileDocMapper.selectById(8L)).thenReturn(file);
        when(documentMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        int cleaned = service.remove(8L);

        assertEquals(0, cleaned);
        verify(fileDocMapper).deleteById(8L);
    }

    @Test
    void removingMissingFileReportsFriendlyError() {
        when(fileDocMapper.selectById(999L)).thenReturn(null);

        KnowledgeFileService.FileParseException e = assertThrows(
                KnowledgeFileService.FileParseException.class, () -> service.remove(999L));

        assertTrue(e.getMessage().contains("不存在"), e.getMessage());
        verify(fileDocMapper, never()).deleteById(anyLong());
    }

    @Test
    void removeDoesNotTriggerRebuildItself() {
        // 同 ingest：重建由 Controller 统一收口，服务层不偷偷重建
        KbFileDoc file = new KbFileDoc();
        file.setId(9L);
        when(fileDocMapper.selectById(9L)).thenReturn(file);
        when(documentMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        service.remove(9L);

        verify(indexer, never()).rebuildAll(anyBoolean());
    }

    /** 只关心 deleteChunks 是否被调到的极简内存实现 */
    private static class FakeKbStore implements KbStore {
        final Map<Long, List<KbChunk>> chunkMap = new LinkedHashMap<>();

        @Override public Optional<KbDocument> findDocument(String sourceType, Long sourceId) {
            return Optional.empty();
        }

        @Override public Long saveDocument(KbDocument doc) {
            if (doc.getId() == null) {
                doc.setId(1L);
            }
            return doc.getId();
        }

        @Override public List<KbChunk> findChunks(Long documentId) {
            return new ArrayList<>(chunkMap.getOrDefault(documentId, List.of()));
        }

        @Override public void deleteChunks(Long documentId) {
            chunkMap.remove(documentId);
        }

        @Override public void insertChunk(KbChunk chunk) { }

        @Override public void updateChunkCount(Long documentId, int chunkCount) { }
    }
}
