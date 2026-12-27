package com.easymall.mcp;

import com.easymall.config.McpServiceAuthenticationFilter;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.mappers.ProductPropertyValueMapper;
import com.easymall.mappers.ProductSkuMapper;
import com.easymall.service.McpReadService;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.WebFluxStreamableServerTransportProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.mcp.server.autoconfigure.McpServerStreamableHttpWebFluxAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerObjectMapperAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.netty.http.server.HttpServer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 第二个 JVM 运行 Web 客户端，当前 JVM 使用真实 Spring AI 自动配置、过滤器、工具和三份 Mapper XML。
 * 测试数据只存在于隔离库单条连接的临时表，连接结束时消失。无需清空商城表，也不读其他人的订单。
 */
@EnabledIfSystemProperty(named = "ai.mcp.business.integration", matches = "true")
class McpReadToolsIT {
    /** 两组工具测试共享同一隔离库入口。每组独占一个物理连接，临时表不会污染开发订单。 */
    static SingleConnectionDataSource isolatedDatabase() throws Exception {
        Path env = Path.of(System.getProperty("ai.mysql.env-file")).toAbsolutePath().normalize();
        assertThat(env.toString().replace('\\', '/')).endsWith("/runtime/phase0/baseline.env");
        String password = Files.readAllLines(env).stream().filter(s -> s.startsWith("BASELINE_DB_PASSWORD="))
                .findFirst().orElseThrow().split("=", 2)[1].strip();
        return new SingleConnectionDataSource(
                "jdbc:mysql://127.0.0.1:13306/easymall_test?connectTimeout=2000&socketTimeout=10000",
                "baseline", password, true);
    }

    @Test
    void isolatedDatabaseAndRealToolRegistration(@TempDir Path dir) throws Exception {
        try (var ds = isolatedDatabase()) {
            var db = new JdbcTemplate(ds);
            assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("easymall_test");
            seedTemporaryTables(db);
            var reads = mapperService(ds);
            assertThatThrownBy(() -> reads.findOwnedOrder(" ", "A1")).isInstanceOf(SecurityException.class);
            assertThat(reads.findOwnedOrder("virtualB", "A1")).isEmpty();
            assertThat(reads.findOwnedOrder("virtualA", "A1").orElseThrow().orderItemList()).hasSize(2);

            var address = new RedisStandaloneConfiguration("127.0.0.1", 16379);
            address.setDatabase(13);
            var redis = new LettuceConnectionFactory(address);
            redis.afterPropertiesSet();
            try {
                runServer(dir, reads, new StringRedisTemplate(redis));
            } finally {
                redis.destroy();
            }
            // 同一商品下架后重新读取，不能依靠旧的上架记录或 Redis 中的历史库存作答。
            db.update("UPDATE product_info SET status=0 WHERE product_id='P1'");
            assertThat(reads.detail("P1")).isEmpty();
            assertThat(reads.stock("P1")).isEmpty();
        }
    }

    @SuppressWarnings("unchecked")
    private McpReadService mapperService(SingleConnectionDataSource ds) throws Exception {
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("com/easymall/mappers/OrderInfoMapper.xml"),
                new ClassPathResource("com/easymall/mappers/ProductSkuMapper.xml"),
                new ClassPathResource("com/easymall/mappers/ProductPropertyValueMapper.xml"));
        var session = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        return new McpReadService(session.getMapper(OrderInfoMapper.class), session.getMapper(ProductSkuMapper.class),
                session.getMapper(ProductPropertyValueMapper.class));
    }

    private void runServer(Path dir, McpReadService reads, StringRedisTemplate redis) {
        String token = UUID.randomUUID().toString();
        new ReactiveWebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(McpServerObjectMapperAutoConfiguration.class,
                        McpServerStreamableHttpWebFluxAutoConfiguration.class, McpServerAutoConfiguration.class))
                .withUserConfiguration(McpTransportConfiguration.class, McpReadTools.class)
                .withBean(StringRedisTemplate.class, () -> redis)
                .withBean(McpReadService.class, () -> reads)
                .withPropertyValues("spring.ai.mcp.server.enabled=true", "spring.ai.mcp.server.type=SYNC",
                        "spring.ai.mcp.server.protocol=STREAMABLE", "spring.ai.mcp.server.streamable-http.mcp-endpoint=/mcp")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(McpSyncServer.class);
                    // 验证的是自动装配后的实际工具清单，不能仅检查配置类里声明了几个方法。
                    var tools = context.getBean(McpSyncServer.class).listTools();
                    assertThat(tools).extracting(tool -> tool.name()).containsExactlyInAnyOrder(
                            "getMyOrderSummary", "getProductDetail", "queryProductStock");
                    for (var tool : tools) {
                        assertThat(tool.annotations().readOnlyHint()).isTrue();
                        assertThat(tool.inputSchema().properties()).containsOnlyKeys(
                                tool.name().equals("getMyOrderSummary") ? "orderId" : "productId");
                    }
                    var transport = context.getBean(WebFluxStreamableServerTransportProvider.class);
                    // 只在首次工具调用通过真实授权过滤器后模拟一次会话丢失。此时旧票已被 Redis 核销，
                    // 如果客户端直接重放原请求、沿用旧票或只在下一轮用户提问时恢复，首个商品断言就会失败。
                    var sessionExpired = new AtomicBoolean();
                    var handler = WebHttpHandlerBuilder.webHandler(RouterFunctions.toWebHandler(transport.getRouterFunction()))
                            .filter(new McpServiceAuthenticationFilter(token), context.getBean(McpToolAuthorizationFilter.class))
                            .filter((exchange, chain) -> {
                                // 授权过滤器已移除票据头，只有校验成功的请求才持有服务端写入的上下文。
                                if (exchange.getAttributes().containsKey(VerifiedMcpContext.KEY)
                                        && sessionExpired.compareAndSet(false, true)) {
                                    exchange.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
                                    return exchange.getResponse().setComplete();
                                }
                                return chain.filter(exchange);
                            })
                            .build();
                    var listener = HttpServer.create().host("127.0.0.1").port(0)
                            .handle(new ReactorHttpHandlerAdapter(handler)).bindNow(Duration.ofSeconds(10));
                    try {
                        McpTicketRedisIT.runWebProcess(dir, listener.port(), token, "business");
                        assertThat(sessionExpired.get()).as("服务端必须实际模拟一次旧会话失效").isTrue();
                    } finally {
                        listener.disposeNow(Duration.ofSeconds(10));
                    }
                });
    }

    private void seedTemporaryTables(JdbcTemplate db) {
        // 先为所有用到的表创建同名临时副本。任一建表失败立即终止，绝不回退到普通表写数据。
        for (String table : List.of("product_info", "product_sku", "product_property_value", "order_info", "order_item")) {
            // 别名区分临时目标表与同名的源表。恒假条件只复制列定义，不复制业务行或索引。
            db.execute("CREATE TEMPORARY TABLE " + table
                    + " AS SELECT src.* FROM easymall_test." + table + " AS src WHERE 1 = 0");
        }
        db.update("""
                INSERT INTO product_info(product_id,product_name,status) VALUES
                ('P1','测试商品',1),('OFF','下架',0),('DELETED','已删除',-1)
                """);
        db.update("""
                INSERT INTO product_sku(product_id,property_value_id_hash,property_value_ids,price,stock,sort) VALUES
                ('P1','sku1','V1-V2',18.16,0,1),('P1','sku2','V3',32.50,8,2),('P1','noPrice','V3',NULL,9,3),
                ('OFF','sku3','V3',10,10,1),('DELETED','sku4','V3',10,10,1)
                """);
        db.update("""
                INSERT INTO product_property_value(product_id,property_value_id,property_name,property_value) VALUES
                ('P1','V1','颜色分类','冷杉红栗'),('P1','V2','尺码','XL'),('P1','V3','颜色','白色'),('OFF','V1','颜色','蓝色')
                """);
        db.update("""
                INSERT INTO order_info(order_id,user_id,order_time,order_status,amount,pay_order_id) VALUES
                ('A1','virtualA',NOW(),1,50.66,'privatePayment'),('B1','virtualB',NOW(),2,18.16,NULL),
                ('OLD','virtualA',DATE_SUB(NOW(),INTERVAL 20 DAY),1,10,NULL),
                ('DELETED','virtualA',NOW(),-1,10,NULL)
                """);
        db.update("""
                INSERT INTO order_item(order_id,order_item_id,product_id,property_value_id_hash,item_amount,buy_count,remark)
                VALUES ('A1','A1_1','P1','sku1',18.16,1,'privateNote'),('A1','A1_2','P1','sku2',32.5,1,NULL),
                       ('B1','B1_1','P1','sku1',18.16,1,NULL)
                """);
    }
}
