package com.easymall.mcp;

import com.easymall.security.CurrentUser;
import com.easymall.action.AiActionRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 封闭的 Web → MCP 内部授权。两端共用协议和 Redis，分别由各自配置显式创建实例。
 * 不向浏览器提供发票接口，也不把票据放进聊天历史、模型参数或返回给前端的卡片。
 * 这里用 StringRedisTemplate，避免业务 RedisTemplate 的 JSON 序列化改变 Lua 比较的字节。
 */
public final class McpCallTicketService {
    private static final String AUDIENCE = "easymall-mcp";
    private static final Duration MAX_TTL = Duration.ofSeconds(60);
    private static final ObjectMapper JSON = new ObjectMapper();

    // 在一次 Redis 脚本内完成检查与消费。PTTL 为负表示键不存在或被错误地设置为永久有效。
    // 先核对完整的绑定前缀，再返回剩余的 owner。错误请求不会拿到 owner，也不会消耗合法调用的票据。
    // 成功时先删除再返回，多个进程同时提交同一凭据，只有一个能取得身份。
    private static final DefaultRedisScript<String> CONSUME = new DefaultRedisScript<>("""
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl <= 0 or ttl > tonumber(ARGV[2]) then return nil end
            local value = redis.call('GET', KEYS[1])
            local prefix = ARGV[1]
            if not value or string.sub(value, 1, #prefix) ~= prefix then return nil end
            local owner = string.sub(value, #prefix + 1)
            if owner == '' then return nil end
            redis.call('DEL', KEYS[1])
            return owner
            """, String.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final Duration ttl;

    public McpCallTicketService(StringRedisTemplate stringRedisTemplate, Duration ttl) {
        if (ttl == null || ttl.compareTo(Duration.ofSeconds(1)) < 0 || ttl.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException("MCP 票据有效期须在 1 到 60 秒之间");
        }
        this.stringRedisTemplate = stringRedisTemplate;
        this.ttl = ttl;
    }

    /**
     * 负责签发票据
     * 仅 Web 适配层传入已通过登录校验的身份快照。管理员、匿名或缺少归属的请求均不能签发商城用户票据。
     */
    public McpCallTicket issue(CurrentUser user, McpReadCall call) {
        // 校验用户和调用目标
        if (user == null || user.role() != CurrentUser.Role.USER || user.userId() == null
                || user.userId().isBlank() || call == null) {
            throw new IllegalArgumentException("缺少有效的商城用户或调用目标");
        }
        // 创建票据
        // 生成随机票据和一次性的请求Id
        McpCallTicket ticket = McpCallTicket.create();
        // SET NX 配合过期时间原子写入，不先写再设过期时间。遇到键冲突或写入结果未知时拒绝继续。
        try {
            // 系统生成票据，然后将授权信息保存在 Redis
            // 尝试写入 Redis，如果成功则返回票据，否则抛出异常
            if (Boolean.TRUE.equals(stringRedisTemplate.opsForValue().setIfAbsent(
                    ticket.redisKey(), binding(ticket, call) + user.userId(), ttl))) {
                return ticket;
            }
        } catch (RuntimeException unavailable) {
            // Redis 原始异常可能包含底层命令和参数，不能传到模型、日志或外部错误响应。
            throw new Unavailable();
        }
        throw new Unavailable();
    }

    /**
     * 负责在 MCP 服务端核销票据，并获取真正的用户身份
     * 仅由 MCP 端根据实际收到的工具和资源核销。Redis 故障与明确拒绝分开处理，均不回退到默认用户。
     */
    public Optional<String> consume(McpCallTicket ticket, McpReadCall actual) {
        if (ticket == null || actual == null) return Optional.empty();
        try {
            String owner = stringRedisTemplate.execute(CONSUME, List.of(ticket.redisKey()), binding(ticket, actual),
                    Long.toString(MAX_TTL.toMillis()));
            return Optional.ofNullable(owner).filter(value -> !value.isBlank());
        } catch (RuntimeException unavailable) {
            throw new Unavailable();
        }
    }

    /**
     * 目标服务、scope 和工具名全部由代码确定。请求号和资源 ID 经过格式校验，不包含分隔符。
       末尾保留分隔符，确保订单 12 不会匹配订单 123。owner 只从 Redis 读取，不从 HTTP 参数获取。
     * 负责生成票据需要绑定的授权信息
     */
    private static String binding(McpCallTicket ticket, McpReadCall call) {
        return String.join("|", AUDIENCE, call.operation().scope(), call.operation().tool(),
                ticket.requestId(), call.resourceId(), "");
    }

    /**
     * 独立 Redis 命名空间隔离读票和动作票。用途、工具、动作号与单次传输号都必须一致。
     */
    private static String actionBinding(McpCallTicket ticket, McpActionCall call) {
        return String.join("|", AUDIENCE, call.operation().scope(), call.operation().tool(),
                ticket.requestId(), call.actionId(), "");
    }

    /**
     * 只有 Web 的动作执行器使用此入口，登录人、支付组与固定业务号来自已持久化的动作。
     */
    public McpCallTicket issueAction(AiActionRequest action, McpActionCall call) {
        // 校验动作和授权
        var grant = call.authorize(action);
        // 创建票据
        var ticket = McpCallTicket.create();
        try {
            String value = actionBinding(ticket, call) + JSON.writeValueAsString(grant);
            if (Boolean.TRUE.equals(stringRedisTemplate.opsForValue().setIfAbsent(ticket.actionKey(), value, ttl))) {
                return ticket;
            }
        } catch (RuntimeException | JsonProcessingException unavailable) {
            throw new Unavailable();
        }
        throw new Unavailable();
    }

    /**
     * 沿用同一条原子核销脚本。错误工具或其他动作号不会消耗正确票据；成功后只交出授权快照。
     */
    public Optional<McpActionCall.Grant> consumeAction(McpCallTicket ticket, McpActionCall actual) {
        if (ticket == null || actual == null) return Optional.empty();
        try {
            String grant = stringRedisTemplate.execute(CONSUME, List.of(ticket.actionKey()),
                    actionBinding(ticket, actual), Long.toString(MAX_TTL.toMillis()));
            return grant == null ? Optional.empty() : Optional.of(JSON.readValue(grant, McpActionCall.Grant.class));
        } catch (RuntimeException | JsonProcessingException unavailable) {
            throw new Unavailable();
        }
    }

    public static final class Unavailable extends RuntimeException {
        public Unavailable() { super("MCP 票据服务暂不可用"); }
    }
}
