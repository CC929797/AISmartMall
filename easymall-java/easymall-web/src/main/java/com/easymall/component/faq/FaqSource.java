package com.easymall.component.faq;

/**
 * sourceId 是本轮可引用的短编号，跨轮追溯用 questionId + version + chunkIndex。
 * 标题、政策全文片段及时间从 MySQL 取得，模型无权改写这些展示字段。
 */
public record FaqSource(String sourceId, int questionId, long version, int chunkIndex, String title,
                        String question, String content, String applicableConditions, String updateTime,
                        @com.alibaba.fastjson2.annotation.JSONField(serialize = false)
                        @com.fasterxml.jackson.annotation.JsonIgnore Match match) {
    /** 匹配方式只用于本轮排序。相似问法本身不能作为政策依据，不能拼进模型提示词或历史卡片。 */
    enum Match { STANDARD, ALIAS, SEMANTIC }

    /** 对外组装证据时只保留政策原文和引用信息，兼容没有相似问法的旧来源。 */
    public FaqSource(String sourceId, int questionId, long version, int chunkIndex, String title,
                     String question, String content, String applicableConditions, String updateTime) {
        this(sourceId, questionId, version, chunkIndex, title, question, content, applicableConditions, updateTime,
                Match.SEMANTIC);
    }
}
