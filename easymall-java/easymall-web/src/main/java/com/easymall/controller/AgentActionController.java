package com.easymall.controller;

import com.easymall.action.AiActionService;
import com.easymall.annotation.GlobalInterceptor;
import com.easymall.entity.vo.ResponseVO;
import com.easymall.exception.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;

/**
 * 只操作已创建的提案。没有模型或浏览器可以直接提交金额、目标或创建任意动作的 HTTP 入口。
 */
@RestController
@RequestMapping("/agent/actions")
@ConditionalOnProperty(name = "ai.action.enabled", havingValue = "true")
public class AgentActionController extends ABaseController {
    private final AiActionService aiActionService;

    public AgentActionController(AiActionService aiActionService) {
        this.aiActionService = aiActionService;
    }

    /**
     * 重新读取本人动作，聊天结束后仍可查询，过期判断以数据库时钟为准。
     * @param id 动作编号
     */
    @GetMapping("/{id}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO get(@PathVariable("id") String id) {
        return getSuccessResponseVO(aiActionService.get(getCurrentUser().userId(), id));
    }

    /**
     * 确认
     * @param id 动作编号
     * @param request HTTP 请求
     * @throws IOException 如果请求体不为空
     */
    @PostMapping("/{id}/confirm")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO confirm(@PathVariable("id") String id, HttpServletRequest request) throws IOException {
        requireEmpty(request);
        return getSuccessResponseVO(aiActionService.confirm(getCurrentUser().userId(), id));
    }

    /**
     * 	放弃提案
     * @param id 动作编号
     * @param request HTTP 请求
     * @throws IOException 如果请求体不为空
     */
    @PostMapping("/{id}/cancel")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO cancel(@PathVariable("id") String id, HttpServletRequest request) throws IOException {
        requireEmpty(request);
        return getSuccessResponseVO(aiActionService.cancel(getCurrentUser().userId(), id));
    }

    /**
     * 只允许通过路径指定动作编号。
     * @param request HTTP 请求
     * @throws IOException 如果请求体不为空
     */
    private static void requireEmpty(HttpServletRequest request) throws IOException {
        if (request.getQueryString() != null || request.getContentLengthLong() > 0
                || !request.getParameterMap().isEmpty() || request.getInputStream().read() != -1) {
            throw new BusinessException("只允许通过路径指定动作编号");
        }
    }
}
