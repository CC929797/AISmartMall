package com.easymall.entity.dto;

import java.time.LocalDateTime;

/**
 * FAQ 检索回查结果。问题和答案来自 rag_question，已发布版本来自 search_sync_state。
 * 一行对应一条完整知识，Web 端按向量片段下标选取原文并生成本轮引用编号。
 */
public record PublishedFaqDTO(int questionId, String title, String question, String answer,
                              String applicableConditions, LocalDateTime updateTime, long publishedVersion,
                              String similarQuestion) {
    /** 旧调用方没有提供相似问法时，仅按标准问题参与匹配。MyBatis 使用包含原始 JSON 的完整构造器。 */
    public PublishedFaqDTO(int id, String title, String question, String answer, String conditions,
                           LocalDateTime updated, long version) {
        this(id, title, question, answer, conditions, updated, version, null);
    }
}
