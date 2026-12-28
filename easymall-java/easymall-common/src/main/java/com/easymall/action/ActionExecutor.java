package com.easymall.action;

/**
 * 同一种动作在 Web 只装配一个执行器。关单、退款和收货分别授权，本地与 MCP 共用对应业务事务。
 * 未决动作只能调用 lookup 查证，即使部署时切换执行器也不得再次提交。
 */
public interface ActionExecutor {
    AiActionType type();

    /** 仅供审计使用的固定名称，不拼接请求内容。 */
    String toolName();

    /** 默认复用原有审计名称。远程查证使用独立工具，需要与真正提交关单的审计区分。 */
    default String lookupToolName() { return toolName(); }

    /** 创建和确认各调用一次。核验本人权限、目标范围、额度和当前规则，发生变化时返回 false。 */
    boolean allowed(String owner, String target, ActionSnapshot snapshot);

    /** 仅成功抢到执行权的线程调用。发生传输异常时由工作流转入待查证。 */
    Outcome execute(AiActionRequest action, ActionSnapshot snapshot);

    /** 只能按原业务号读取持久化结果。未查到记录不能推断失败，更不能重新发起业务。 */
    Outcome lookup(AiActionRequest action);

    /** 返回明确结果或待查证；业务编号一经取得不得换号。不允许把渠道报文直接写入审计。 */
    record Outcome(AiActionStatus status, String businessResultId) {
        public Outcome {
            // 校验状态和业务结果编号
            if (!AiActionStatus.EXECUTING.accepts(status)
                    || (businessResultId != null && !businessResultId.matches("[a-zA-Z0-9_-]{1,64}"))) {
                throw new IllegalArgumentException("业务结果不合法");
            }
        }
    }
}
