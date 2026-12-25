package com.easymall.action;

/**
 * 单类动作的后端契约。阶段二只开放显式启用的待付款支付组取消，其余操作继续关闭。
 * 后续本地和 MCP 执行器均须在业务事务中复核归属与状态，并按固定业务请求号幂等。
 */
public interface ActionExecutor {
    AiActionType type();

    /** 仅供审计使用的固定名称，不拼接请求内容。 */
    String toolName();

    /** 创建和确认各调用一次。核验本人权限、目标范围、额度和当前规则，发生变化时返回 false。 */
    boolean allowed(String owner, String target, ActionSnapshot snapshot);

    /** 仅成功抢到执行权的线程调用。发生传输异常时由工作流转入待查证。 */
    Outcome execute(AiActionRequest action, ActionSnapshot snapshot);

    /** 只能按原业务号读取持久化结果。未查到记录不能推断失败，更不能重新发起业务。 */
    Outcome lookup(AiActionRequest action);

    /** 返回明确结果或待查证；业务编号一经取得不得换号。不允许把渠道报文直接写入审计。 */
    record Outcome(AiActionStatus status, String businessResultId) {
        public Outcome {
            if (!AiActionStatus.EXECUTING.accepts(status)
                    || (businessResultId != null && !businessResultId.matches("[a-zA-Z0-9_-]{1,64}"))) {
                throw new IllegalArgumentException("业务结果不合法");
            }
        }
    }
}
