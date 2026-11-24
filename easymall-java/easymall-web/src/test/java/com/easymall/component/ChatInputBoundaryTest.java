package com.easymall.component;

import com.easymall.exception.BusinessException;
import com.easymall.security.CurrentUser;
import com.easymall.service.AgentMessageService;
import com.easymall.commonent.RedisComponent;
import com.easymall.service.AiExecutionService;
import com.easymall.websocket.message.MessageHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 校验执行服务的输入边界，非法发送和取消均应在访问数据库或 Redis 前被拒绝。 */
class ChatInputBoundaryTest {
    private AiExecutionService component;
    private AgentMessageService messages;
    private RedisComponent redis;

    @BeforeEach
    void setUp() {
        messages = mock(AgentMessageService.class);
        redis = mock(RedisComponent.class);
        component = new AiExecutionService(messages, mock(ChatComponent.class), redis, mock(MessageHandler.class), 60);
        // 若旧代码误入保存步骤，立即终止，防止修改前测试启动任何异步任务。
        when(messages.saveMessage(anyString(), anyString()))
                .thenThrow(new IllegalStateException("synthetic premature save"));
    }

    @Test
    void overlongAndBlankMessagesNeverStartAnAsyncTask() {
        CurrentUser owner = new CurrentUser("INPUT00001", "合成用户", null, CurrentUser.Role.USER);
        for (String text : new String[]{"", " \t", "问".repeat(1001)}) {
            assertThatThrownBy(() -> component.sendMessage(owner, text)).isInstanceOf(BusinessException.class);
        }
        verifyNoInteractions(messages, redis);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void invalidCancelIdsCannotTouchTheDatabaseOrRedis(int messageId) {
        assertThatThrownBy(() -> component.cancelMessage("INPUT00001", messageId))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(messages, redis);
    }
}
