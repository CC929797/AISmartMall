package com.easymall.mcp;

import com.easymall.entity.dto.ToolResult;
import com.easymall.mcp.McpReadCall.Operation;
import com.easymall.service.McpReadService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 默认注册三个同步只读处理器。SDK 的同步工具由工作线程执行，数据库访问不放进 WebFlux 过滤器。
 * 显式声明工具列表，未来增加枚举常量不会自动开放新工具。身份仅从本次 HTTP 校验结果取得。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "protocol", havingValue = "STREAMABLE")
public class McpReadTools {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Bean
    List<SyncToolSpecification> mallTools(McpReadService mcpReadService, Optional<McpActionTools> actions) {
        // Spring AI 按工具列表注册。保留三个只读工具，仅在服务端显式开启后追加两个受控动作工具。
        var reads = List.of(
                tool(Operation.PRODUCT_DETAIL, "查询已上架商品的名称、封面、规格及各规格实价", mcpReadService),
                tool(Operation.PRODUCT_STOCK, "按商品编号查询每个可见 SKU 的库存状态", mcpReadService),
                tool(Operation.ORDER_SUMMARY, "按主订单号查询当前用户的近期订单摘要", mcpReadService));
        return java.util.stream.Stream.concat(reads.stream(),
                actions.stream().flatMap(tools -> tools.specifications().stream())).toList();
    }
    /**
     * 定义工具名称
     *       ↓
     * 定义工具描述
     *       ↓
     * 定义工具参数 Schema
     *       ↓
     * 收到工具调用
     *       ↓
     * requireOwner() 获取可信用户
     *       ↓
     * 选择对应业务方法
     *       ↓
     * 调用 McpReadService
     *       ↓
     * 封装 ToolResult
     */

    /**
     * 创建一个同步工具的规范描述。
     * @param operation 工具操作
     * @param description 工具描述
     * @param mcpReadService 读服务
     * @return 同步工具规范描述
     */
    private SyncToolSpecification tool(Operation operation, String description, McpReadService mcpReadService) {
        // schema 只有一个必填业务编号。readOnlyHint 用于说明能力，真正的限制来自过滤器和下方的固定分发。
        String field = operation.field();
        var schema = new McpSchema.JsonSchema("object",
                Map.of(field, Map.of("type", "string", "pattern", McpReadCall.RESOURCE_PATTERN)),
                List.of(field), false, null, null);
        // tool 只有名称、描述、输入模式和元数据。元数据中的 readOnlyHint 用于说明能力，真正的限制来自过滤器和下方的固定分发。
        var tool = McpSchema.Tool.builder().name(operation.tool()).description(description)
                .inputSchema(schema).annotations(new McpSchema.ToolAnnotations(
                        description, true, false, true, false, false)).build();
        // callHandler 用于执行工具逻辑。这里直接使用 Lambda 表达式实现。
        return SyncToolSpecification.builder().tool(tool).callHandler((exchange, request) -> {
            try {
                // 即使绕开 HTTP 直接调用处理器，没有匹配的有效上下文也无法查询。商品工具也执行相同的检查。
                String owner = VerifiedMcpContext.requireOwner(exchange.transportContext(), request);
                // 检查工具名称
                if (!operation.tool().equals(request.name())) {
                    return failure();
                }
                // 检查业务编号
                String resourceId = (String) request.arguments().get(field);
                Optional<?> data = switch (operation) {
                    // 根据工具操作执行相应的查询
                    case PRODUCT_DETAIL -> mcpReadService.detail(resourceId);
                    case PRODUCT_STOCK -> mcpReadService.stock(resourceId);
                    case ORDER_SUMMARY -> mcpReadService.findOwnedOrder(owner, resourceId);
                };
                // 越权订单与不存在的订单返回完全相同的空结果。只有无匹配是正常业务分支，异常不能冒充空数据。
                ToolResult<?> result = data.isPresent()
                        ? new ToolResult<>("OK", true, false, data.get(), null, null)
                        : ToolResult.rejected("NOT_FOUND", "未找到可见的记录");
                // 返回结果
                return McpSchema.CallToolResult.builder().isError(false)
                        .addTextContent(JSON.writeValueAsString(result)).build();
            } catch (RuntimeException | JsonProcessingException failed) {
                // 禁止将数据库报错、原始请求或用户身份传回客户端。Web 会中止本轮查询，不进行绕过授权的重试。
                return failure();
            }
        }).build();
    }

    private static McpSchema.CallToolResult failure() {
        return McpSchema.CallToolResult.builder().isError(true).addTextContent("READ_FAILED").build();
    }
}
