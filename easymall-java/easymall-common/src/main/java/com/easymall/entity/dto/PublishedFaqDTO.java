package com.easymall.entity.dto;

import java.time.LocalDateTime;

/**
 * FAQ 检索回查结果。问题和答案来自 rag_question，已发布版本来自 search_sync_state。
 * 一行对应一条完整知识，Web 端按向量片段下标选取原文并生成本轮引用编号。
 */
public record PublishedFaqDTO(int questionId, String title, String question, String answer,
                              String applicableConditions, LocalDateTime updateTime, long publishedVersion) {
}
