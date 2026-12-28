package com.easymall.mcp;

import com.easymall.action.McpActionHandler;
import com.easymall.mcp.McpActionCall.Operation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.List;
import java.util.Map;

/**
 * 只将已有动作的执行与查证暴露给内部 Web。这里没有创建、确认提案或按任意订单号写入的能力。
 * 各业务工具使用相同的参数结构，但票据用途不同。查证不能被转换为重新提交。
 */
final class McpActionTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final McpActionHandler handler;

    McpActionTools(McpActionHandler handler) {
        this.handler = handler;
    }

    /** 发布与核销使用同一份白名单，每个操作都需有显式的工具说明和已启用的处理器。 */
    java.util.Set<Operation> operations() {
        var enabled = java.util.EnumSet.noneOf(Operation.class);
        for (var op : Operation.values()) if (handler.supports(op)) enabled.add(op);
        return enabled;
    }

    List<SyncToolSpecification> specifications() {
        return operations().stream().map(op -> tool(op, switch (op) {
            case CANCEL -> "执行用户已确认的待付款支付组取消";
            case LOOKUP -> "仅查证该动作已绑定的关单结果";
            case REFUND -> "执行用户已确认的单条订单明细全额退款";
            case REFUND_LOOKUP -> "仅查证该动作已绑定的明细退款结果";
            // 查证只能读取原动作的提交凭据，不能从已完成的主单反推哪张卡执行了收货。
            case RECEIPT -> "确认用户已核对的主订单收货";
            case RECEIPT_LOOKUP -> "仅查证本动作的收货结果";
            // 工具描述明确区分有副作用的发表和只读查证。
            case REVIEW -> "发表用户已确认的商品文字首评";
            case REVIEW_LOOKUP -> "仅查证本动作的首评发表结果";
        })).toList();
    }

    /**
     * 工具注解说明副作用，真正的授权依赖一次性票据、确认审计和各业务事务内的条件更新。
     */
    private SyncToolSpecification tool(Operation operation, String description) {
        // 定义工具输入参数的 JSON 模式
        var schema = new McpSchema.JsonSchema("object",
                Map.of("actionId", Map.of("type", "string", "pattern", "^" + McpActionCall.ID_PATTERN + "$")),
                List.of("actionId"), false, null, null);

        boolean lookup = operation.lookup();
        // 创建工具对象
        var tool = McpSchema.Tool.builder().name(operation.tool()).description(description).inputSchema(schema)
                .annotations(new McpSchema.ToolAnnotations(description, lookup, !lookup, true, false, false)).build();
        // 创建工具调用处理程序
        return SyncToolSpecification.builder().tool(tool).callHandler((exchange, request) -> {
            try {
                var verified = VerifiedActionContext.require(exchange.transportContext(), request);
                if (verified.call().operation() != operation) {
                    throw new SecurityException("工具用途不符");
                }
                // 处理动作调用
                var reply = handler.handle(verified.call(), verified.grant());
                return McpSchema.CallToolResult.builder().isError(false)
                        .addTextContent(JSON.writeValueAsString(reply)).build();
            } catch (RuntimeException | JsonProcessingException failed) {
                // 工具异常不等于业务失败。隐藏底层信息，让 Web 保持待核实，禁止自动改走本地。
                return McpSchema.CallToolResult.builder().isError(true).addTextContent("ACTION_UNRESOLVED").build();
            }
        }).build();
    }
}
