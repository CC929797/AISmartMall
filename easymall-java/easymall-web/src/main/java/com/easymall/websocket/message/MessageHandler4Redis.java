package com.easymall.websocket.message;

import com.easymall.commonent.RedisComponent;
import com.easymall.entity.dto.MessageSendDTO;
import com.easymall.entity.enums.MessageOutPutTypeEnum;
import com.easymall.utils.JsonUtils;
import com.easymall.websocket.ChannelContextUtils;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RTopic;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 通过 Redis 发布订阅把 AI 消息交给 WebSocket 连接所在的实例。
 */
@Component("messageHandler4Redis")
@Slf4j
public class MessageHandler4Redis  implements MessageHandler {
    @Resource
    private RedissonClient redissonClient;

    @Resource
    private ChannelContextUtils channelContextUtils;

    @Resource
    private RedisComponent redisComponent;

    private static final String MESSAGE_TOPIC = "easymall:agent:events:v1";
    private static final String SEQUENCE_KEY = "easymall:agent:event-sequence:";
    // 序号和发布必须在同一条 Redis 命令里完成。首个终态发布后拦截迟到事件。
    private static final String PUBLISH_EVENT = """
            if redis.call('HEXISTS', KEYS[1], 'terminal') == 1 then return 0 end
            local seq = redis.call('HINCRBY', KEYS[1], 'sequence', 1)
            if ARGV[2] == '1' then redis.call('HSET', KEYS[1], 'terminal', '1') end
            redis.call('EXPIRE', KEYS[1], 86400)
            redis.call('PUBLISH', ARGV[3], tostring(seq) .. ':' .. ARGV[1])
            return seq
            """;
    private RTopic topic;
    private int listenerId;

    /**
     * 监听消息
     */
    @Override
    public void listenMessage() {
        topic = redissonClient.getTopic(MESSAGE_TOPIC, StringCodec.INSTANCE);
        listenerId = topic.addListener(String.class, (channel, frame) -> {
            int separator = frame.indexOf(':');
            if (separator < 1) {
                return;
            }
            // 解析消息,把里面的消息取出来封装为 MessageSendDTO 对象
            MessageSendDTO<?> message = JsonUtils.convertJson2Obj(frame.substring(separator + 1), MessageSendDTO.class);
            message.setSequence(Long.parseLong(frame.substring(0, separator)));
            channelContextUtils.sendMessage(message);
        });

    }

    /**
     * 发送消息
     * @param messageSendDTO 消息
     */
    @Override
    public void sendMessage(MessageSendDTO messageSendDTO) {
        // 取消标记只拦截流式分片，已落库的取消终态仍需要推给页面。
        if ((messageSendDTO.getEventType() == MessageSendDTO.EventType.TEXT_DELTA
                || (messageSendDTO.getEventType() == null && MessageOutPutTypeEnum.OUTPUTTING.getType().equals(messageSendDTO.getOutPutType())))
                && redisComponent.hasCancelMessage(messageSendDTO.getUserId(), messageSendDTO.getMessageId())) {
            return;
        }
        boolean terminal = messageSendDTO.getEventType() != null && messageSendDTO.getEventType().terminal();
        /**
         * 在Redis当中存储的聊天信息 (结束时是这样：(3) "terminal" (4) "1"))
         * easymall:agent:event-sequence:123
         * 1) "sequence"
         * 2) "8"
         * 3) "terminal"
         * 4) "1"
         */
        /**
         * 发布到Redis订阅消息：8:{"messageId":123,"eventType":"COMPLETED","payload":{"text":"回答正文"}}
         */
        redissonClient.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, PUBLISH_EVENT,
                RScript.ReturnType.LONG, List.of(SEQUENCE_KEY + messageSendDTO.getMessageId()),
                JsonUtils.convertObj2Json(messageSendDTO), terminal ? "1" : "0", MESSAGE_TOPIC);
    }

    @PreDestroy
    public void stopListening() {
        if (topic != null) {
            topic.removeListener(listenerId);
        }
    }
}
