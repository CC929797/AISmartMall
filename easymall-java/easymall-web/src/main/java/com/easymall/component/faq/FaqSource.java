package com.easymall.component.faq;

/**
 * sourceId 是本轮可引用的短编号，跨轮追溯用 questionId + version + chunkIndex。
 * 标题、政策全文片段及时间从 MySQL 取得，模型无权改写这些展示字段。
 */
public record FaqSource(String sourceId, int questionId, long version, int chunkIndex, String title,
                        String question, String content, String applicableConditions, String updateTime) {}
