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
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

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

    private static final String MESSAGE_TOPIC = "message.topic";

    /**
     * 监听消息
     */
    @Override
    public void listenMessage() {
        RTopic rTopic = redissonClient.getTopic(MESSAGE_TOPIC);
        rTopic.addListener(MessageSendDTO.class, (channel, message) -> {
            //log.info("收到消息: {}", JsonUtils.convertObj2Json(message));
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
        if (MessageOutPutTypeEnum.OUTPUTTING.getType().equals(messageSendDTO.getOutPutType())
                && redisComponent.hasCancelMessage(messageSendDTO.getUserId(), messageSendDTO.getMessageId())) {
            return;
        }
        RTopic rTopic = redissonClient.getTopic(MESSAGE_TOPIC);
        rTopic.publish(messageSendDTO);
    }

    @PreDestroy
    public void aVoid(){
        redissonClient.shutdown();
    }
}
