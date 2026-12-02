package com.easymall.websocket;

import com.easymall.entity.enums.ResponseCodeEnum;
import com.easymall.exception.BusinessException;
import com.easymall.redis.RedisUtils;
import com.easymall.security.CurrentUser;
import com.easymall.utils.JsonUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 签发供用户端 WebSocket 握手使用的一次性短期票据。Redis 记录仅服务端可读。
 * HTTP 接口先认证用户，再调用 issue 签发票据。Netty 握手时调用 consume 取回绑定信息，
 * 然后通过登录会话校验确认该用户仍然可以建立连接。
 */
@Service
public class WebSocketTicketService {
    // Redis 用票据字符串作为键的一部分，值保存签发时的用户 ID 和登录凭证。
    private static final String KEY_PREFIX = "easymall:ws:ticket:";
    // 32 个随机字节经 URL 安全的 Base64 编码并去掉填充后，得到 43 个字符。
    private static final Pattern TICKET_FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");
    private final SecureRandom random = new SecureRandom();
    private final RedisUtils<Object> redis;
    private final long ttlSeconds;
    private final Set<String> allowedOrigins;

    /** 初始化票据有效期和购物端页面来源白名单。多个来源用逗号分隔。 */
    public WebSocketTicketService(RedisUtils<Object> redis,
                                  @Value("${ws.ticket-ttl-seconds:30}") long ttlSeconds,
                                  @Value("${ws.allowed-origins:http://localhost:6001,http://127.0.0.1:6001}") String origins) {
        // 有效期用于限制领票后多久可以发起握手。建立连接后的身份有效期由登录会话管理。
        if (ttlSeconds < 1 || ttlSeconds > 120) {
            throw new IllegalArgumentException("WebSocket 票据有效期须为 1 至 120 秒");
        }
        this.redis = redis;
        this.ttlSeconds = ttlSeconds;
        this.allowedOrigins = Arrays.stream(origins.split(",")).map(String::strip)
                .filter(origin -> !origin.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if (allowedOrigins.isEmpty() || allowedOrigins.stream().anyMatch(origin -> origin.contains("*")
                || (!origin.startsWith("https://") && !origin.startsWith("http://")))) {
            throw new IllegalArgumentException("WebSocket 允许来源须为明确的 HTTP 或 HTTPS Origin");
        }
    }

    /**
     * 给经 HTTP 登录校验的购物端用户签发一张连接票据，默认有效期 30 秒。
     *
     * @param user 从当前 HTTP 请求登录态取得的用户
     * @param token 当前 HTTP 请求使用的登录凭证，用于握手阶段重新验证登录态
     * @return 给前端的随机票据和有效秒数
     */
    public Grant issue(CurrentUser user, String token) {
        // 票据限定于购物端 USER 角色，绑定时需要当前请求的登录凭证。
        if (user == null || user.role() != CurrentUser.Role.USER || token == null || token.isBlank()) {
            throw new BusinessException(ResponseCodeEnum.CODE_901);
        }
        // 每次签发都生成新的随机字节，初次连接和每次重连各领一张票。
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        // URL 安全的 Base64 编码
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        // 将绑定信息和过期时间一起写入 Redis，写入成功后才把票据交给前端。
        if (!redis.setex(KEY_PREFIX + ticket, JsonUtils.convertObj2Json(new Binding(user.userId(), token)), ttlSeconds)) {
            throw new BusinessException("购物助手连接暂不可用，请稍后重试。");
        }

        return new Grant(ticket, ttlSeconds);
    }

    /**
     * 先验证来源，再由握手处理器消费票据。匹配仅接受配置中的完整 Origin。
     * Origin 由协议、主机和端口决定，应配置为购物端页面本身的来源。
     */
    public boolean allowsOrigin(String origin) {
        return origin != null && allowedOrigins.contains(origin);
    }

    /**
     * GETDEL 保证并发握手最多有一个能拿到绑定信息，超期键由 Redis 清除。
     * 一旦取到绑定，这张票即已消费。后续身份校验失败或握手中断时，重连会申请新票。
     *
     * @param ticket 浏览器随握手请求传入的一次性票据
     * @return 签发时保存的绑定，格式非法、过期或已消费时返回空
     */
    public Binding consume(String ticket) {
        // 先检查字符和长度，只对符合签发格式的票据访问 Redis。
        if (ticket == null || !TICKET_FORMAT.matcher(ticket).matches()) {
            return null;
        }
        // 一次读取并删除，避免先 GET 再 DEL 时两个并发请求同时读到绑定。
        Object saved = redis.getAndDelete(KEY_PREFIX + ticket);

        return saved instanceof String json ? JsonUtils.convertJson2Obj(json, Binding.class) : null;
    }

    /**
     * 签发接口返回给浏览器的结果，包含票据和签发时的有效秒数。
     * toString 仅展示有效秒数，便于诊断时避免带出凭据。
     */
    public record Grant(String ticket, long expiresInSeconds) {
        @Override
        public String toString() {
            return "WebSocketTicketGrant[expiresInSeconds=" + expiresInSeconds + "]";
        }
    }

    /**
     * Redis 中供服务端使用的绑定信息。原登录凭证用于校验当前会话，用户 ID 用于核对归属。
     * toString 仅展示用户 ID。
     */
    public record Binding(String userId, String token) {
        @Override
        public String toString() {
            return "WebSocketTicketBinding[userId=" + userId + "]";
        }
    }
}
