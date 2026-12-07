package com.freshman.rag.source;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.freshman.entity.KbFileDoc;
import com.freshman.mapper.KbFileDocMapper;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 来源：kb_file_doc（管理员上传的文件知识库，第 11 路数据源）
 *
 * 正文 = content（上传时已解析好的纯文本全文），一行文件即一篇**长文档**，需要切分。
 * title 取 kb_file_doc.title（默认是文件名去扩展名），引用展示时学生看到的就是它。
 *
 * urlPathTemplate 返回 null：文件没有独立的 Web 页面，引用在对话框内展开原文即可
 * （与 ai_knowledge 同一处理方式）。
 *
 * 注意：字段与 extend 关系刻意与其他 10 个 Source 保持逐字一致，便于对照。
 * 但本类**不使用** 基类的 join/joinCsv 工具 —— 正文在上传时已经解析成一个完整
 * 字符串（content 列），没有多个字段需要拼接。此处 extend 仅为与其余来源保持
 * 同一继承层级与接口契约。
 *
 * 所属模块：AI 智能问答模块 / RAG
 */
@Component
public class FileDocSource extends AbstractDocumentSource {

    private final KbFileDocMapper mapper;

    public FileDocSource(KbFileDocMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String sourceType() {
        return "kb_file_doc";
    }

    @Override
    public String urlPathTemplate() {
        return null;   // 文件无独立页面，前端展开原文
    }

    @Override
    public boolean needsSplitting() {
        return true;   // 长文本，必须按 §5.1 规则切分
    }

    @Override
    public List<RawDocument> extract() {
        // 按 id 升序：保证重建顺序稳定、报告可复现（与索引器按 sourceType 排序的意图一致）
        List<KbFileDoc> rows = mapper.selectList(new LambdaQueryWrapper<KbFileDoc>()
                .eq(KbFileDoc::getStatus, 1)
                .orderByAsc(KbFileDoc::getId));
        List<RawDocument> out = new ArrayList<>(rows.size());
        for (KbFileDoc r : rows) {
            // 契约：sourceId 绝不允许为 null（kb_document 的唯一键不阻止 NULL 重复行）
            if (r.getId() == null) {
                continue;
            }
            // 正文为空的行走不到这里（上传时已拒绝空文本），此处不做二次兜底：
            // 索引器 indexOne() 对 body.isBlank() 本来就会跳过，逻辑不重复
            out.add(new RawDocument(
                    r.getId(),
                    r.getTitle(),
                    r.getContent(),
                    null,                 // 文件内容没有现成关键词列，走纯向量 + 正文分词
                    "文件知识库"));
        }
        return out;
    }
}
