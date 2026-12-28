package com.easymall.action;

import com.easymall.mappers.AiActionMapper;
import com.easymall.mcp.McpActionCall;
import java.util.EnumMap;

import static com.easymall.action.AiActionStatus.*;

/**
 * MCP 端的业务授权边界。持有单次传输票据只是第一步，实际执行必须有数据库中的用户确认记录。
 * 本类不创建、确认或替换动作，也不自行修改动作终态。Web 统一管理动作生命周期和审计。
 */
public final class McpActionHandler {
    private final AiActionMapper aiActionMapper;
    private final EnumMap<AiActionType, ActionExecutor> executors = new EnumMap<>(AiActionType.class);

    /** 仅装配服务端明确开放的业务。工具注册、过滤器和实际执行从同一份清单判断权限。 */
    public McpActionHandler(AiActionMapper aiActionMapper, ActionExecutor... enabled) {
        this.aiActionMapper = aiActionMapper;
        for (var executor : enabled) {
            if (executors.put(executor.type(), executor) != null) throw new IllegalArgumentException("重复动作执行器");
        }
    }

    public boolean supports(McpActionCall.Operation operation) {
        return executors.containsKey(operation.type());
    }

    /** 只允许 MCP 确认过的动作进入写路径。切换模式前已由本地受理的动作允许只读查证。 */
    private AiActionRequest verified(McpActionCall call, McpActionCall.Grant grant) {
        var op = call.operation();
        if (!supports(op)) throw new SecurityException("动作未开放");
        var action = aiActionMapper.confirmedAction(op.type(), grant.owner(), call.actionId(), op.writeOperation().tool());
        if (action == null && op.lookup()) {
            action = aiActionMapper.confirmedAction(op.type(), grant.owner(), call.actionId(), executors.get(op.type()).toolName());
        }
        if (action == null || action.actionType() != op.type() || !call.actionId().equals(action.actionId())
                || !grant.equals(McpActionCall.Grant.of(action)) || AiActionService.decode(action) == null) {
            throw new SecurityException("缺少匹配的确认记录");
        }
        return action;
    }

    /**
     * 处理 MCP 动作调用
     * @param call 动作调用
     * @param grant 授权
     * @return 动作调用回复
     */
    public McpActionCall.Reply handle(McpActionCall call, McpActionCall.Grant grant) {
        var action = verified(call, grant);
        // 根据动作类型获取本地动作执行器(Local....)执行器
        var executor = executors.get(action.actionType());
        AiActionStatus status;
        // 已经完成的动作直接返回原状态
        if (action.status() == SUCCEEDED || action.status() == FAILED) {
            status = action.status();
        }
        // 只读查询或已经执行中的动作允许查证
        else if (call.operation().lookup() || action.status() != EXECUTING
                || action.businessResultId() != null) {
            // 已经绑定业务单的重复请求只查原单。UNKNOWN 无论是否收到新票都不能发起第二次写入。
            status = executor.lookup(action).status();
        } else {
            // 各业务在事务内进行加锁、快照复核与绑定，两张不同票同时到达也只能领取一次。
            status = executor.execute(action, AiActionService.decode(action)).status();
            if (status == FAILED) {
                // 并发时，另一请求可能在本次读取后先绑定业务单。此时返回真实结果，不能将竞争失败当成业务失败。
                var latest = verified(call, grant);
                if (latest.businessResultId() != null) status = executor.lookup(latest).status();
            }
        }
        return new McpActionCall.Reply(action.actionId(), action.businessRequestId(), call.operation(), status);
    }
}
