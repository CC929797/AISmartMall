package com.easymall.action;

import java.time.LocalDateTime;

/**
 * Mapper 的内部投影。字段顺序与 XML 的显式查询列一致。
 * 不直接返回给浏览器，避免泄露业务幂等号、内部版本和未经核验的快照。
 */
public record AiActionRequest(String actionId, String ownerId, String conversationId, int messageId,
                              AiActionType actionType, String targetId, String parametersSnapshot,
                              int snapshotVersion, String parametersHash, AiActionStatus status,
                              LocalDateTime expiresAt, String businessRequestId, String businessResultId,
                              String result, long version) {
}
