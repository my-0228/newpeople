package com.freshman.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * RAG 文件知识库实体类
 * 功能：管理员上传的文件（txt/md/docx/pdf）解析出的**原始正文**存放处。
 *
 * 职责边界（关键，不要混）：
 *  - 本表只存**原始材料**，地位与 ai_knowledge / guide_faq / sys_news 等业务表平级，
 *    是 {@code FileDocSource} 这一路数据源的取数来源；
 *  - 切块与向量数据归 kb_document / kb_chunk，由 KnowledgeIndexer 维护。
 *
 * 为什么必须落地正文（而不是只存向量）：
 *  1. kb_chunk 里只有 400 字左右的碎片，原文被拆散、**无法还原**；
 *  2. 切块参数（chunk.size/overlap）或 embedding 模型变更时需要**重新切块重嵌**，
 *     正文在库即可自动重跑，否则只能让管理员把所有文件重传一遍；
 *  3. 管理页要按"文件"粒度列出/删除，kb_chunk 没有这个粒度。
 *
 * 所属模块：AI 智能问答模块 / RAG 数据层
 * @author AI Module Team
 * @version 1.0
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("kb_file_doc")
public class KbFileDoc {

    /** 文件文档ID，自增主键；同时作为 kb_document.source_id（source_type='kb_file_doc'） */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 标题，默认取文件名去扩展名 */
    private String title;

    /** 原始文件名（含扩展名），仅用于展示与溯源 */
    private String fileName;

    /** 文件类型：txt / md / docx / pdf（小写，不含点） */
    private String fileType;

    /** 解析出的正文全文（mediumtext，MySQL 5.6 无 JSON 列类型） */
    private String content;

    /** 正文字符数，供管理页展示与排查 */
    private Integer charCount;

    /** 状态：0-禁用 1-启用；FileDocSource 只抽取 status=1 的行 */
    private Integer status;

    /** 上传时间 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 更新时间 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
