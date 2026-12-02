package com.easymall.websocket.netty;

import com.easymall.websocket.ChannelContextUtils;
import com.easymall.websocket.WebSocketTicketService;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.*;
import io.netty.util.CharsetUtil;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 校验 WebSocket 升级的路径、来源和一次性握手票据。
 * 本处理器位于 Netty 的 HTTP 请求聚合器之后、WebSocket 协议处理器之前。
 * 已登录的用户打开购物助手或断线重连时，浏览器会拿着刚领取的票据进入这里。
 * 升级成功后，后续的 WebSocket 帧由 HandlerWebSocket 处理。
 */
@ChannelHandler.Sharable
@Component
@Slf4j
public class HandlerTokenValidation extends SimpleChannelInboundHandler<FullHttpRequest> {
    @Resource
    private ChannelContextUtils channelContextUtils;
    @Resource
    private WebSocketTicketService webSocketTickets;

    /**
     * 按请求格式、票据记录、登录会话的顺序校验。全部通过后，交给 Netty 完成协议升级。
     *
     * @param ctx 当前连接的处理器上下文，用于转交请求或发出拒绝响应
     * @param request 聚合后的 HTTP 升级请求，包含路径、票据和 Origin 等请求头
     */
    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
        // ticket 来自握手 URL，Origin 来自浏览器请求头。用列表检查它们各自只出现一次。
        QueryStringDecoder queryStringDecoder = new QueryStringDecoder(request.uri());
        List<String> tickets = queryStringDecoder.parameters().get("ticket");
        List<String> origins = request.headers().getAll(HttpHeaderNames.ORIGIN);
        // 兼容现有前端带尾斜杠的地址，仍只允许这两个精确路径。
        String path = queryStringDecoder.path();
        boolean supportedPath = "/ws".equals(path) || "/ws/".equals(path);
        // 先校验路径、GET 方法、升级请求头和页面来源，全部通过后再消费票据。
        // Origin 对应打开购物助手的页面地址，例如 http://localhost:6001。
        // 新握手地址只接受一次性票据参数，旧的 token 参数会触发拒绝。
        if (!supportedPath || !HttpMethod.GET.equals(request.method())
                || !"websocket".equalsIgnoreCase(request.headers().get(HttpHeaderNames.UPGRADE))
                || !request.headers().containsValue(HttpHeaderNames.CONNECTION, HttpHeaderValues.UPGRADE, true)
                || origins.size() != 1 || !webSocketTickets.allowsOrigin(origins.getFirst())
                || tickets == null || tickets.size() != 1 || queryStringDecoder.parameters().containsKey("token")) {
            sendErrorResponse(ctx);
            return;
        }
        WebSocketTicketService.Binding binding;
        try {
            // 从签发时写入的 Redis 键中取出绑定信息，并在同一个原子操作里删除这个键。
            binding = webSocketTickets.consume(tickets.getFirst());
        } catch (RuntimeException e) {
            // Redis 或反序列化发生异常时，结束此次握手。日志只记异常类型，避免泄露凭据。
            log.warn("WebSocket 票据校验暂不可用：{}", e.getClass().getSimpleName());
            sendErrorResponse(ctx);
            return;
        }
        // 过期、用过或格式不合法的票据取不到绑定。取到后再检查原登录会话仍有效且用户一致。
        if (binding == null || binding.userId() == null || binding.token() == null
                || !channelContextUtils.addAuthenticatedContext(binding.token(), binding.userId(), ctx.channel())) {
            sendErrorResponse(ctx);
            return;
        }
        // 当前处理器返回后会自动释放入站消息，retain 为下一个处理器保留这份请求。
        ctx.fireChannelRead(request.retain());
    }

    /**
     * 在 HTTP 握手阶段返回统一的 403 响应，响应写出后关闭连接。
     *
     * @param ctx 当前尚未升级为 WebSocket 的连接上下文
     */
    private void sendErrorResponse(ChannelHandlerContext ctx){
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.FORBIDDEN,
                Unpooled.copiedBuffer("WebSocket 握手未获授权", CharsetUtil.UTF_8));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes());
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }
}
