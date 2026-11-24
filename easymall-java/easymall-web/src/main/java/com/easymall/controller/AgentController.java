package com.easymall.controller;

import com.easymall.annotation.GlobalInterceptor;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.vo.PaginationResultVO;
import com.easymall.entity.vo.ResponseVO;
import com.easymall.service.AgentMessageService;
import com.easymall.service.AiExecutionService;
import com.easymall.security.CurrentUser;
import com.easymall.validation.AiCommentInputs;
import com.easymall.validation.InputLimits;
import com.easymall.validation.InputValidator;
import jakarta.annotation.Resource;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户端 AI 消息接口，提供消息发送、历史查询和取消。
 */
@RestController
@RequestMapping("/agent")
@Slf4j
public class AgentController extends ABaseController{
    @Resource
    private AgentMessageService agentMessageService;
    @Resource
    private AiExecutionService aiExecutionService;

    /**
     * 返回已受理的消息，便于用户端关联后续的 WebSocket 事件。
     */
    @RequestMapping("/sendMessage")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO sendMessage(@NotBlank @Size(max = InputLimits.MAX_MESSAGE_LENGTH) String message) {
        CurrentUser currentUser = getCurrentUser();
        // 校验用户信息
        AiCommentInputs.requireMessage(currentUser.userId(), message);
        AgentMessage agentMessage = aiExecutionService.sendMessage(currentUser, message);
        return getSuccessResponseVO(agentMessage);
    }

    /**
     * 加载历史消息
     * @param pageNo
     * @param maxMessageId
     * @return
     */
    @RequestMapping("/loadHistoryMessage")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO loadHistoryMessage(@Min(1) @Max(InputLimits.MAX_PAGE_NO) Integer pageNo, @Min(1) Integer maxMessageId) {
        InputValidator.optionalPageNo(pageNo);
        if (maxMessageId != null) { InputValidator.requireRange(maxMessageId, 1, Integer.MAX_VALUE); }
        AgentMessageQuery agentMessageQuery = new AgentMessageQuery();
        agentMessageQuery.setOrderBy("message_id desc");
        agentMessageQuery.setPageNo(pageNo);
        agentMessageQuery.setUserId(getTokenUserInfo().getUserId());
        agentMessageQuery.setMaxMessageId(maxMessageId);
        PaginationResultVO<AgentMessage> resultVO = agentMessageService.findListByPage(agentMessageQuery);
        return getSuccessResponseVO(resultVO);
    }

    /**
     * 尝试取消当前用户的消息，并返回数据库中的实际状态。
     *
     * @param messageId 消息 ID
     * @return 消息快照，可能包含先于取消完成的结果
     */
    @RequestMapping("/cancelMessage")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO cancelMessage(@NotNull @Min(1) Integer messageId) {
        String userId = getTokenUserInfo().getUserId();
        AiCommentInputs.requireMessageId(userId, messageId);
        return getSuccessResponseVO(aiExecutionService.cancelMessage(userId, messageId));
    }
}
