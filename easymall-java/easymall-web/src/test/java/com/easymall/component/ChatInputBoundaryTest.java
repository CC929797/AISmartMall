package com.easymall.component;

import com.easymall.configuration.AiExecutionProperties;
import com.easymall.exception.BusinessException;
import com.easymall.security.CurrentUser;
import com.easymall.service.AiConversationService;
import com.easymall.commonent.RedisComponent;
import com.easymall.service.AiExecutionService;
import com.easymall.service.AiTaskRegistry;
import com.easymall.websocket.message.MessageHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 校验执行服务的输入边界，非法发送和取消均应在访问数据库或 Redis 前被拒绝。 */
class ChatInputBoundaryTest {
    private AiExecutionService component;
    private AiConversationService messages;
    private RedisComponent redis;

    @BeforeEach
    void setUp() {
        messages = mock(AiConversationService.class);
        redis = mock(RedisComponent.class);
        // 使用真实的本地任务注册表，非法输入仍应在进入会话受理和 Redis 之前被拒绝。
        AiExecutionProperties limits = new AiExecutionProperties();
        component = new AiExecutionService(messages, mock(ChatComponent.class), redis, mock(MessageHandler.class),
                new AiTaskRegistry(limits), limits);
    }

    @Test
    void overlongAndBlankMessagesNeverStartAnAsyncTask() {
        CurrentUser owner = new CurrentUser("INPUT00001", "合成用户", null, CurrentUser.Role.USER);
        for (String text : new String[]{"", " \t", "问".repeat(1001)}) {
            assertThatThrownBy(() -> component.sendMessage(owner, text, null, null)).isInstanceOf(BusinessException.class);
        }
        verifyNoInteractions(messages, redis);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void invalidCancelIdsCannotTouchTheDatabaseOrRedis(int messageId) {
        assertThatThrownBy(() -> component.cancelMessage("INPUT00001", null, messageId))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(messages, redis);
    }
}
