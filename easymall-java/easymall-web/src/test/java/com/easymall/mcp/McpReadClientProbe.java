package com.easymall.mcp;

import com.easymall.action.AiActionRequest;
import com.easymall.action.McpActionExecutor;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;

import com.easymall.security.CurrentUser;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Mono;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 第二阶段跨进程实验的 Web 子进程，使用 Web 自己的测试类路径和真实客户端。
 * 只连接本机隔离 Redis 的 DB 13。固定服务凭据由父进程临时生成，不读取商城配置或用户登录令牌。
 */
public final class McpReadClientProbe {
    public static void main(String[] args) throws Exception {
        var config = new RedisStandaloneConfiguration("127.0.0.1", 16379);
        config.setDatabase(13);
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        try (var client = new McpReadClient(new StringRedisTemplate(factory),
                System.getenv("EASYMALL_TEST_SERVICE"), Integer.parseInt(args[0]), 30)) {
            var a = new CurrentUser("virtualA", null, null, CurrentUser.Role.USER);
            var b = new CurrentUser("virtualB", null, null, CurrentUser.Role.USER);
            // 只有集成测试使用的合成快照和回执通过临时目录交换，票据仍由真实 Web 客户端签发。
            // 每次启动子进程只做一次指定用途的调用，绝不在测试代码里补发写操作。
            if (args.length == 3 && args[1].startsWith("action-")) {
                var json = new ObjectMapper().findAndRegisterModules();
                var dir = Path.of(args[2]);
                var action = json.readValue(dir.resolve("action.json").toFile(), AiActionRequest.class);
                var operation = McpActionCall.Operation.valueOf(args[1].substring("action-".length()));
                var actions = new McpActionClient(new McpCallTicketService(new StringRedisTemplate(factory),
                        Duration.ofSeconds(30)), System.getenv("EASYMALL_TEST_SERVICE"), Integer.parseInt(args[0]));
                var reply = actions.send(action, new McpActionCall(operation, action.actionId()));
                json.writeValue(dir.resolve(operation + ".json").toFile(), reply);
                return;
            }
            // 第三阶段连接实际注册的工具和隔离 MySQL，第二阶段仍使用原始探针，两个实验分别保留。
            if (args.length > 1 && "business".equals(args[1])) {
                checkReadTools(client, a, b);
                // 只读 MCP 服务不会公布取消工具。即使给出足以签票的合成动作，也应在调用工具前明确拒绝。
                var actions = new McpActionClient(new McpCallTicketService(new StringRedisTemplate(factory),
                        Duration.ofSeconds(30)), System.getenv("EASYMALL_TEST_SERVICE"), Integer.parseInt(args[0]));
                var cancel = new McpActionCall(McpActionCall.Operation.CANCEL, java.util.UUID.randomUUID().toString());
                var synthetic = new AiActionRequest(cancel.actionId(), a.userId(), "chat", 1,
                        com.easymall.action.AiActionType.CANCEL_ORDER, "P1", "{}", 1, "a".repeat(64),
                        com.easymall.action.AiActionStatus.EXECUTING, null, java.util.UUID.randomUUID().toString(),
                        null, "EXECUTING", 1);
                assertThatThrownBy(() -> actions.send(synthetic, cancel)).isInstanceOf(McpActionExecutor.NotDispatched.class);
                return;
            }
            for (int i = 0; i < 20; i++) {
                // 交替提交顺序，服务端会独立记录每个订单号实际读取到的 owner。
                var left = client.call(a, order("A" + i));
                var right = client.call(b, order("B" + i));
                var results = (i % 2 == 0 ? Mono.zip(left, right) : Mono.zip(right, left))
                        .block(Duration.ofSeconds(15));
                assertThat(results.getT1().isError()).isFalse();
                assertThat(results.getT2().isError()).isFalse();
            }
            // A 让服务端查 B 的测试资源，模拟工具必须根据已验证身份拒绝，不能只看订单号。
            assertThat(client.call(a, order("B99")).block(Duration.ofSeconds(12)).isError()).isTrue();
        } finally {
            factory.destroy();
        }
    }

    /** 业务断言全部走正式的 Web 客户端、授权过滤器、SDK 注册工具和 MyBatis 映射，不能只看 HTTP 200。 */
    private static void checkReadTools(McpReadClient client, CurrentUser a, CurrentUser b) {
        var timeout = Duration.ofSeconds(15);
        var product = client.detail(a, "P1").block(timeout).orElseThrow();
        assertThat(product.variants()).hasSize(2);
        var first = product.variants().getFirst();
        assertThat(first.price()).isEqualByComparingTo("18.16");
        assertThat(first.inStock()).isFalse();
        assertThat(first.specifications()).extracting(ReadModels.Specification::value).containsExactly("冷杉红栗", "XL");
        assertThat(product.variants().getLast().price()).isEqualByComparingTo("32.50");
        assertThat(client.stock(b, "P1").block(timeout).orElseThrow().variants())
                .containsExactly(new ReadModels.StockState("sku1", false), new ReadModels.StockState("sku2", true));
        for (String hidden : java.util.List.of("OFF", "DELETED", "MISSING")) {
            assertThat(client.detail(a, hidden).block(timeout)).isEmpty();
            assertThat(client.stock(a, hidden).block(timeout)).isEmpty();
        }
        for (int i = 0; i < 20; i++) {
            // 在同一客户端交替做本人和交叉查询，每轮两个请求并发发出。交叉请求必须均为空。
            boolean own = i % 2 == 0;
            var pair = Mono.zip(client.order(a, own ? "A1" : "B1"), client.order(b, own ? "B1" : "A1")).block(timeout);
            if (own) {
                var summary = pair.getT1().orElseThrow();
                assertThat(summary.orderId()).isEqualTo("A1");
                assertThat(summary.orderItemList()).hasSize(2);
                assertThat(summary.amount()).isEqualByComparingTo("50.66");
                assertThat(pair.getT2().orElseThrow().orderId()).isEqualTo("B1");
            } else {
                assertThat(pair.getT1()).isEmpty();
                assertThat(pair.getT2()).isEmpty();
            }
        }
        for (String id : java.util.List.of("OLD", "DELETED", "MISSING")) {
            assertThat(client.order(a, id).block(timeout)).isEmpty();
        }
        // 直接检查 DTO 解析前的响应，不能靠客户端忽略敏感字段掩盖服务端泄露。
        String raw = client.call(a, order("A1")).block(timeout).toString();
        assertThat(raw).contains("orderStatusName", "orderItemList")
                .doesNotContain("virtualA", "userId", "payOrderId", "privateNote", "privatePayment");
    }

    private static McpReadCall order(String id) {
        return new McpReadCall(McpReadCall.Operation.ORDER_SUMMARY, id);
    }
}
