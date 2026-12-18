package com.easymall.entity.vo;

import java.time.LocalDateTime;

/**
 * 管理端提示词历史列表中的一行。字段名称与 Prompt.vue 一致，列表和预览使用同一份数据。
 * 发布后再次回退时，版本号的大小无法说明哪一版正在生效，状态由查询时的生效指针决定。
 *
 * @param versionNo    当前提示词类型下的版本号，0 为初始版本
 * @param content      此版本保存的模板原文
 * @param changeNote   修改说明或初始模板来源
 * @param createdBy    创建人账号
 * @param createdAt    创建时间
 * @param publishedAt  最近一次发布时间，未发布时为空
 * @param publishedBy  最近一次发布人，未发布时为空
 * @param evaluationId 冒烟检查通过后生成的编号，未通过时为空
 * @param smokeResult  检查结果摘要，未检查时为空
 * @param status       当前、草稿或历史
 */
public record PromptVersionHistoryVO(long versionNo, String content, String changeNote,
                                     String createdBy, LocalDateTime createdAt, LocalDateTime publishedAt,
                                     String publishedBy, String evaluationId, String smokeResult, String status) {
}
