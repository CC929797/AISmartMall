package com.easymall.controller;

import com.easymall.commonent.RedisComponent;
import com.easymall.entity.dto.LogisticsSendDTO;
import com.easymall.entity.enums.PromptTypeEnum;
import com.easymall.entity.vo.ResponseVO;
import com.easymall.security.CurrentUser;
import com.easymall.service.PromptVersionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/setting")
public class SettingController extends ABaseController{
    @Resource
    private RedisComponent redisComponent;
    @Resource
    private PromptVersionService promptVersionService;

    /**
     * 保存发货人物流信息到Redis
     * @param logisticsSendDTO 物流信息
     */
    @RequestMapping("/saveLogistics")
    public ResponseVO saveLogistics(LogisticsSendDTO logisticsSendDTO) {
        redisComponent.saveLogistics(logisticsSendDTO);
        return getSuccessResponseVO(null);
    }

    /**
     * 获取物流信息
     */
    @RequestMapping("/getLogistics")
    public ResponseVO getLogistics() {
        return getSuccessResponseVO(redisComponent.getLogisticsInfo());
    }

    /**
     * 从提示词枚举类获取提示词列表
     * @return
     */
    @RequestMapping("/loadPromptList")
    public ResponseVO loadPromptList() {
        return getSuccessResponseVO(PromptTypeEnum.getPrompts());
    }

    /**
     * 获取用户ID
     * 只接受后台拦截器核实的账号。表单中即使传了修改人也不会影响审计记录。
     */
    private String operator(HttpServletRequest request) {
        return ((CurrentUser) request.getAttribute(CurrentUser.class.getName())).userId();
    }

    /**
     * 获取提示词详情
     * @param key 提示词键
     * @return 提示词详情
     */
    @RequestMapping("/getPromptDetail")
    public ResponseVO getPromptDetail(String key) {
        return getSuccessResponseVO(promptVersionService.current(PromptVersionService.type(key)).content());
    }

    /**
     * 获取提示词版本
     * @param key 提示词键
     * @return 提示词版本历史
     */
    @RequestMapping("/promptVersions")
    public ResponseVO promptVersions(String key) {
        return getSuccessResponseVO(promptVersionService.history(key));
    }

    /**
     * 保存提示词草稿
     * 沿用原保存地址，但保存只新增草稿，线上请求仍读取已发布版本。
     * @param key 提示词键
     * @param value 提示词内容
     * @param note 提示词备注
     * @param request 请求
     * @return 保存结果
     */
    @PostMapping("/savePrompt")
    public ResponseVO savePrompt(String key, String value, String note, HttpServletRequest request) {
        return getSuccessResponseVO(promptVersionService.draft(key,value,note,operator(request)));
    }

    /**
     * 提示词烟测
     * @param key 提示词键
     * @param version 提示词版本
     * @param request 请求
     * @return 烟测结果
     */
    @PostMapping("/smokePrompt")
    public ResponseVO smokePrompt(String key, long version, HttpServletRequest request) {
        return getSuccessResponseVO(promptVersionService.smoke(key,version,operator(request)));
    }

    /**
     * 发布提示词
     * 发布和回退走相同的并发检查，expected 是管理员打开列表时看到的生效版本。
     * @param key 提示词键
     * @param version 提示词版本
     * @param expected 期望版本
     * @param request 请求
     * @return 发布结果
     */
    @PostMapping("/publishPrompt")
    public ResponseVO publishPrompt(String key, long version, long expected, HttpServletRequest request) {
        // 发布提示词
        promptVersionService.publish(key,version,expected,operator(request));
        return getSuccessResponseVO(null);
    }
}
