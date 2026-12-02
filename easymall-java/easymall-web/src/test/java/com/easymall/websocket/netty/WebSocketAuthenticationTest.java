package com.easymall.websocket.netty;

import com.easymall.entity.dto.MessageSendDTO;
import com.easymall.security.CurrentUser;
import com.easymall.security.UserAuthenticationService;
import com.easymall.websocket.ChannelContextUtils;
import com.easymall.websocket.WebSocketTicketService;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebSocketAuthenticationTest {
    private static final String ORIGIN = "http://localhost:6001";
    private UserAuthenticationService authentication;
    private WebSocketTicketService tickets;
    private ChannelContextUtils contexts;
    private EmbeddedChannel channel;

    @BeforeEach
    void setUp() {
        authentication = mock(UserAuthenticationService.class);
        tickets = mock(WebSocketTicketService.class);
        when(tickets.allowsOrigin(ORIGIN)).thenReturn(true);
        when(tickets.consume("synthetic-ticket"))
                .thenReturn(new WebSocketTicketService.Binding("WS-OWNER", "synthetic-token"));
        contexts = new ChannelContextUtils();
        ReflectionTestUtils.setField(contexts, "userAuthenticationService", authentication);
    }

    @AfterEach
    void tearDown() {
        contexts.closeConnections();
        if (channel != null) {
            channel.finishAndReleaseAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/ws", "/ws?token=synthetic-token", "/ws?ticket=one&ticket=two", "/ws-other?ticket=synthetic-ticket",
            "/ws?ticket=unknown", "/ws/?ticket=unknown", "/ws/?ticket=", "/ws/?ticket=one&ticket=two",
            "/ws/other?ticket=synthetic-ticket", "/ws//?ticket=synthetic-ticket"})
    void malformedOrInvalidHandshakeIsForbidden(String uri) {
        HandlerTokenValidation validation = new HandlerTokenValidation();
        ReflectionTestUtils.setField(validation, "channelContextUtils", contexts);
        ReflectionTestUtils.setField(validation, "webSocketTickets", tickets);
        channel = new EmbeddedChannel(validation);

        channel.writeInbound(handshake(uri));

        FullHttpResponse response = channel.readOutbound();
        assertNotNull(response);
        try {
            assertEquals(HttpResponseStatus.FORBIDDEN, response.status());
        } finally {
            response.release();
        }
        assertFalse(channel.isActive());
        assertNull(channel.readInbound());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/ws?ticket=synthetic-ticket", "/ws/?ticket=synthetic-ticket"})
    void verifiedHandshakeContinuesToWebSocketProtocolHandler(String uri) {
        CurrentUser user = new CurrentUser("WS-OWNER", "synthetic", null, CurrentUser.Role.USER);
        when(authentication.resolve("synthetic-token")).thenReturn(user);
        HandlerTokenValidation validation = new HandlerTokenValidation();
        ReflectionTestUtils.setField(validation, "channelContextUtils", contexts);
        ReflectionTestUtils.setField(validation, "webSocketTickets", tickets);
        channel = new EmbeddedChannel(validation);
        FullHttpRequest request = handshake(uri);

        assertTrue(channel.writeInbound(request));

        FullHttpRequest forwarded = channel.readInbound();
        assertSame(request, forwarded);
        forwarded.release();
        assertTrue(channel.isActive());
        assertNull(channel.readOutbound());
        verify(authentication).resolve("synthetic-token");
    }

    private static FullHttpRequest handshake(String uri) {
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
        request.headers().set(HttpHeaderNames.ORIGIN, ORIGIN).set(HttpHeaderNames.UPGRADE, "websocket")
                .set(HttpHeaderNames.CONNECTION, "Upgrade");
        return request;
    }

    @Test
    void heartbeatCannotKeepARevokedSessionAlive() {
        CurrentUser user = new CurrentUser("WS-OWNER", "synthetic", null, CurrentUser.Role.USER);
        when(authentication.resolve("synthetic-token")).thenReturn(user);
        HandlerWebSocket handler = new HandlerWebSocket();
        ReflectionTestUtils.setField(handler, "channelContextUtils", contexts);
        channel = new EmbeddedChannel(handler);
        assertTrue(contexts.addAuthenticatedContext("synthetic-token", channel));
        when(authentication.resolve("synthetic-token")).thenReturn(null);

        channel.writeInbound(new TextWebSocketFrame("ping"));

        assertFalse(channel.isActive());
        assertNull(channel.readOutbound());
    }

    @Test
    void validHeartbeatPreservesExistingNoResponseProtocol() {
        CurrentUser user = new CurrentUser("WS-OWNER", "synthetic", null, CurrentUser.Role.USER);
        when(authentication.resolve("synthetic-token")).thenReturn(user);
        HandlerWebSocket handler = new HandlerWebSocket();
        ReflectionTestUtils.setField(handler, "channelContextUtils", contexts);
        channel = new EmbeddedChannel(handler);
        assertTrue(contexts.addAuthenticatedContext("synthetic-token", channel));

        channel.writeInbound(new TextWebSocketFrame("ping"));

        assertTrue(channel.isActive());
        assertNull(channel.readOutbound());
        verify(authentication, times(2)).resolve("synthetic-token");
    }

    @Test
    void privatePushWaitsUntilTheHttpConnectionHasCompletedItsUpgrade() {
        CurrentUser user = new CurrentUser("WS-OWNER", "synthetic", null, CurrentUser.Role.USER);
        when(authentication.resolve("synthetic-token")).thenReturn(user);
        HandlerWebSocket handler = new HandlerWebSocket();
        ReflectionTestUtils.setField(handler, "channelContextUtils", contexts);
        channel = new EmbeddedChannel(handler);
        assertTrue(contexts.addAuthenticatedContext("synthetic-token", channel));
        MessageSendDTO<?> message = new MessageSendDTO<>();
        message.setUserId("WS-OWNER");
        message.setAssistantMessage("synthetic private reply");

        contexts.sendMessage(message);
        assertNull(channel.readOutbound(), "A pending HTTP upgrade cannot encode private WebSocket frames");

        channel.pipeline().fireUserEventTriggered(new WebSocketServerProtocolHandler.HandshakeComplete(
                "/ws", new DefaultHttpHeaders(), null));
        contexts.sendMessage(message);

        TextWebSocketFrame frame = channel.readOutbound();
        assertNotNull(frame);
        frame.release();
    }
}
