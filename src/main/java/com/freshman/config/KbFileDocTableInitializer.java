package com.freshman.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 文件知识库建表保护
 *
 * 为什么需要它：kb_file_doc 是"文件知识库"功能的**必备表**，但它不在项目原有的
 * 整库脚本里。若只写代码不建表，管理员一上传就是
 * {@code Table 'freshman_orientation.kb_file_doc' doesn't exist}，且报错发生在
 * 业务操作中途而不是启动期，排查成本高。
 * 因此把建表前移到启动期，做成幂等保护：
 *  - 表已存在 → 什么都不做（正常情况，仅一条 debug 日志）；
 *  - 表不存在 → 建表并打 INFO 日志。
 *
 * 与 ForumDataInitializer 的差异（有意为之）：
 *  那个类做的是**插入示例数据**（表为空才插），本类做的是**建表结构**（DDL，幂等）。
 *  两者都是"启动期自愈"，但前者有副作用（写数据），后者只有结构、不写任何业务数据。
 *
 * 失败策略：**只告警不阻断启动**（与 VectorIndexLoader 同一约定）——
 *  建表失败（例如数据库账号无 DDL 权限）时应用照常起来，其他功能不受影响，
 *  管理员可在日志看到原因，也可手工执行 docs/sql/kb_file_doc.sql 补建。
 *
 * DDL 必须与 docs/sql/kb_file_doc.sql 保持一致，改动时两处同改。
 *
 * 所属模块：系统配置 / AI 智能问答模块
 * @author AI Module Team
 * @version 1.0
 */
@Component
@Order(0)   // 早于依赖该表的初始化器执行（ForumDataInitializer 等）
public class KbFileDocTableInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(KbFileDocTableInitializer.class);

    /**
     * 建表语句：逐字对应 docs/sql/kb_file_doc.sql。
     * 用 IF NOT EXISTS 而不是"先查 information_schema 再建"，是为了让"判断 + 创建"
     * 成为一条原子语句，避免并发/手工建表时的竞态。
     */
    private static final String DDL = """
            CREATE TABLE IF NOT EXISTS `kb_file_doc` (
              `id`          bigint(20)   NOT NULL AUTO_INCREMENT COMMENT '文件文档ID',
              `title`       varchar(300) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '标题(默认取文件名去扩展名)',
              `file_name`   varchar(255) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '原始文件名',
              `file_type`   varchar(10)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '文件类型: txt/md/docx/pdf',
              `content`     mediumtext   COLLATE utf8mb4_unicode_ci COMMENT '提取出的正文',
              `char_count`  int(11)      DEFAULT '0' COMMENT '正文字符数',
              `status`      tinyint(4)   DEFAULT '1' COMMENT '状态: 0-禁用 1-启用',
              `create_time` datetime     DEFAULT CURRENT_TIMESTAMP COMMENT '上传时间',
              `update_time` datetime     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
              PRIMARY KEY (`id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='RAG文件知识库表'
            """;

    private final JdbcTemplate jdbc;

    public KbFileDocTableInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            boolean existed = tableExists();
            jdbc.execute(DDL);
            if (existed) {
                log.debug("[文件知识库] kb_file_doc 表已存在，跳过建表");
            } else {
                log.info("[文件知识库] kb_file_doc 表不存在，已自动创建成功（文件知识库功能可用）");
            }
        } catch (Exception e) {
            log.warn("[文件知识库] kb_file_doc 表自动创建失败，上传文件将不可用：{}", e.getMessage());
            log.warn("[文件知识库] 请手工执行 docs/sql/kb_file_doc.sql 补建该表，或检查数据库账号是否有 DDL 权限");
        }
    }

    /** 仅供日志区分"新建"与"已存在"，判断失败按"不存在"处理（不影响 DDL 的幂等性） */
    private boolean tableExists() {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables "
                            + "WHERE table_schema = DATABASE() AND table_name = 'kb_file_doc'",
                    Integer.class);
            return n != null && n > 0;
        } catch (Exception e) {
            return false;
        }
    }
}
