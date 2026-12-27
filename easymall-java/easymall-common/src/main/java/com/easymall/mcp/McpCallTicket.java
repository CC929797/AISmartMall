package com.easymall.mcp;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 单次调用的内部凭据，仅在 Web 可信适配层和 MCP 入口短暂使用。
 * 请求号用于绑定本次独立调用，不复用浏览器 Token、聊天会话 ID 或模型传入的编号。
 * @param value 随机生成的一次性授权票据
 * @param requestId 本次调用的唯一请求标识
 */
public record McpCallTicket(@JsonIgnore String value, @JsonIgnore String requestId) {
    // HTTP 请求头名称
    public static final String TICKET_HEADER = "X-Mcp-Call-Ticket";
    // HTTP 请求头名称
    public static final String REQUEST_HEADER = "X-Mcp-Request-Id";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern TICKET = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern REQUEST = Pattern.compile("[a-f0-9]{32}");

    /**
     * 用户 A 查询订单 A1
     *         ↓
     * 系统生成一次性通行证
     *         ↓
     * 有效时间30秒
     *         ↓
     * 只允许查询指定订单
     *         ↓
     * 使用一次后失效
     */
    public McpCallTicket {
        if (value == null || !TICKET.matcher(value).matches()
                || requestId == null || !REQUEST.matcher(requestId).matches()) {
            throw new IllegalArgumentException("MCP 调用凭据格式无效");
        }
    }

    static McpCallTicket create() {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        return new McpCallTicket(Base64.getUrlEncoder().withoutPadding().encodeToString(random),
                UUID.randomUUID().toString().replace("-", ""));
    }

    /**
     * Redis 键仅保存随机票据的摘要。即使调试时看到键名，也不能直接作为 HTTP 凭据使用。
     */
    String redisKey() {
        return "easymall:mcp:call:v1:" + digest();
    }

    /** 与只读凭据使用不同的键空间，同一串请求头不能跨用途使用。 */
    String actionKey() {
        return "easymall:mcp:action:v1:" + digest();
    }

    private String digest() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("MCP 票据摘要不可用");
        }
    }

    /**
     * 防止 record 默认输出把原始票据写入异常、日志和 Reactor 上下文描述。
     */
    @Override
    public String toString() {
        return "McpCallTicket[已隐藏]";
    }
}
