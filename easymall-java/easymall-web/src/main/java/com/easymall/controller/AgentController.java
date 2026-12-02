package com.easymall.controller;

import com.easymall.annotation.GlobalInterceptor;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.vo.ResponseVO;
import com.easymall.service.AiConversationService;
import com.easymall.service.AiExecutionService;
import com.easymall.security.CurrentUser;
import com.easymall.validation.AiCommentInputs;
import com.easymall.validation.InputLimits;
import com.easymall.validation.InputValidator;
import com.easymall.websocket.WebSocketTicketService;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户端 AI 会话和消息接口。接口从登录态取得用户 ID，并将会话和消息的归属检查交给服务层。
 */
@RestController
@RequestMapping("/agent")
public class AgentController extends ABaseController{
    @Resource
    private AiConversationService conversations;
    @Resource
    private AiExecutionService aiExecutionService;
    @Resource
    private WebSocketTicketService webSocketTickets;

    /**
     * 为当前用户新建会话。
     *
     * @param title 会话标题，省略或只填写空白时由服务层使用默认标题
     * @return 新建的会话信息
     */
    @PostMapping("/conversations")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO createConversation(@Size(max = 100) String title) {
        return getSuccessResponseVO(conversations.create(getCurrentUser().userId(), title));
    }

    /**
     * 查询当前用户的会话，包含可以继续阅读历史的归档会话。
     *
     * @return 本人的会话列表
     */
    @GetMapping("/conversations")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO listConversations() {
        return getSuccessResponseVO(conversations.list(getCurrentUser().userId()));
    }

    /**
     * 归档本人会话。归档成功后仍可查询历史，无法再受理新的提问。
     * @param id 会话 ID
     */
    @PostMapping("/conversations/{id}/archive")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO archiveConversation(@PathVariable("id") String id) {
        conversations.archive(getCurrentUser().userId(), id);
        return getSuccessResponseVO(null);
    }

    /**
     * 读取本人消息的最新状态和结果，供页面恢复可能错过的 WebSocket 终态。
     * @param id 消息ID
     */
    @GetMapping("/messages/{id}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO getMessage(@PathVariable("id") @Min(1) Integer id) {
        return getSuccessResponseVO(conversations.read(getCurrentUser().userId(), id));
    }

    /**
     * HTTP 回包丢失时用发送前生成的请求 ID 查找原消息。
     */
    @GetMapping("/conversations/{id}/requests/{clientRequestId}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO getMessageByRequest(@PathVariable("id") String id, @PathVariable("clientRequestId") String clientRequestId) {
        return getSuccessResponseVO(conversations.readByRequest(getCurrentUser().userId(), id, clientRequestId));
    }

    /**
     * 只有已登录的用户可领票。本次票据的有效期和使用次数独立于 HTTP 登录态。
     */
    @PostMapping("/ws-ticket")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO issueWebSocketTicket(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        // 校验用户标识
        return getSuccessResponseVO(webSocketTickets.issue(getCurrentUser(), getTokenUserInfo().getToken()));
    }

    /**
     * 返回已受理消息的快照，供用户端关联后续 WebSocket 事件。
     *
     * @param message 提问正文
     * @param conversationId 本次提问所属的会话 ID
     * @param clientRequestId 前端生成的请求 ID，重试同一次发送时应沿用
     * @return 新受理的消息，或者重复请求对应的原消息
     */
    @PostMapping("/sendMessage")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO sendMessage(@NotBlank @Size(max = InputLimits.MAX_MESSAGE_LENGTH) String message,
                                  String conversationId, String clientRequestId) {
        CurrentUser currentUser = getCurrentUser();
        // 用户 ID 取自登录态，校验用户标识和消息正文后再受理。
        AiCommentInputs.requireMessage(currentUser.userId(), message);
        AgentMessage agentMessage = aiExecutionService.sendMessage(currentUser, message, conversationId, clientRequestId);
        return getSuccessResponseVO(agentMessage);
    }

    /**
     * 分页读取指定会话的历史消息。旧版请求省略会话 ID 时，读取本人的「历史会话」。
     *
     * @param pageNo 要读取的页码
     * @param maxMessageId 分页的消息 ID 上界，包含该 ID
     * @param conversationId 当前选择的会话 ID
     * @return 按消息 ID 倒序排列的分页结果
     */
    @PostMapping("/loadHistoryMessage")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO loadHistoryMessage(@Min(1) @Max(InputLimits.MAX_PAGE_NO) Integer pageNo,
                                         @Min(1) Integer maxMessageId, String conversationId) {
        InputValidator.optionalPageNo(pageNo);
        if (maxMessageId != null) {
            InputValidator.requireRange(maxMessageId, 1, Integer.MAX_VALUE);
        }

        return getSuccessResponseVO(conversations.history(getCurrentUser().userId(), conversationId, pageNo, maxMessageId));
    }

    /**
     * 取消
     * 尝试取消当前用户的消息，并返回数据库中的实际状态。
     *
     * @param messageId 消息 ID
     * @param conversationId 当前会话 ID。旧版请求省略时由已归属本人的消息确定会话
     * @return 消息快照，可能包含先于取消完成的结果
     */
    @PostMapping("/cancelMessage")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO cancelMessage(@NotNull @Min(1) Integer messageId, String conversationId) {
        return getSuccessResponseVO(aiExecutionService.cancelMessage(getCurrentUser().userId(), conversationId, messageId));
    }
}
