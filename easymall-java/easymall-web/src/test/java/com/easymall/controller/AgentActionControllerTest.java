package com.easymall.controller;

import com.easymall.action.*;
import com.easymall.configuration.AiActionConfiguration;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.service.OrderInfoService;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.easymall.security.CurrentUser;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 接口边界测试。只模拟登录拦截器已放入请求的身份及工作流，不使用真实账户。 */
class AgentActionControllerTest {
    private final AiActionService actions = mock(AiActionService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AgentActionController(actions)).build();
    private final CurrentUser user = new CurrentUser("A", null, null, CurrentUser.Role.USER);
    private static final String KEY = CurrentUser.class.getName();
    private static final String PATH = "/agent/actions/test-id";

    @Test void onlyAuthenticatedOwnerAndPathIdReachWorkflow() throws Exception {
        mvc.perform(get(PATH).requestAttr(KEY, user)).andExpect(status().isOk());
        mvc.perform(post(PATH + "/confirm").requestAttr(KEY, user)).andExpect(status().isOk());
        mvc.perform(post(PATH + "/cancel").requestAttr(KEY, user)).andExpect(status().isOk());
        verify(actions).get("A", "test-id");
        verify(actions).confirm("A", "test-id");
        verify(actions).cancel("A", "test-id");
    }

    @Test void rejectsOverridesAndMissingIdentityBeforeCallingWorkflow() {
        // 独立 MockMvc 不包含全局异常处理器，确认原始业务异常并核对零调用。
        assertThatThrownBy(() -> mvc.perform(post(PATH + "/confirm"))).hasRootCauseInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> mvc.perform(post(PATH + "/confirm?owner=B").requestAttr(KEY, user)))
                .hasRootCauseInstanceOf(BusinessException.class);
        // 评价确认只能传动作号，星级、目标和正文均须来自已经核对的服务端快照。
        assertThatThrownBy(() -> mvc.perform(post(PATH + "/confirm").requestAttr(KEY, user)
                .contentType("application/json").content("{\"rating\":1,\"content\":\"改写\",\"orderItemId\":\"A_2\"}")))
                .hasRootCauseInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> mvc.perform(post(PATH + "/confirm").requestAttr(KEY, user)
                .contentType("application/json").content("{\"amount\":99}"))).hasRootCauseInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> mvc.perform(post(PATH + "/cancel").requestAttr(KEY, user).param("target", "A1")))
                .hasRootCauseInstanceOf(BusinessException.class);
        verifyNoInteractions(actions);
    }

    @Test void configurationRequiresOptInAndAnExplicitExecutor() {
        // 缺省配置不会依赖迁移表。仅开启基础设施也不能让模型获得任何真实订单操作能力。
        var runner = new ApplicationContextRunner()
                .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(new ApplicationConversionService()))
                .withUserConfiguration(AiActionConfiguration.class, AgentActionController.class)
                .withBean(AiActionMapper.class, () -> mock(AiActionMapper.class))
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(AiActionService.class).doesNotHaveBean(AgentActionController.class));
        runner.withPropertyValues("ai.action.enabled=true").run(ctx -> {
            assertThat(ctx).hasSingleBean(AgentActionController.class).hasSingleBean(AiActionService.class);
            assertThatThrownBy(() -> ctx.getBean(AiActionService.class)
                    .create("A", "C", 1, AiActionType.CANCEL_ORDER, "A1", null))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(ctx.getBean(AiActionMapper.class));
        });
        // 不配置执行模式时保留本地路径，即使读客户端关闭也可以单独启用受控的 MCP 写入。
        var enabled = runner.withPropertyValues("ai.action.enabled=true", "ai.action.cancel-order-enabled=true")
                .withBean(OrderInfoMapper.class, () -> mock(OrderInfoMapper.class))
                .withBean(OrderInfoService.class, () -> mock(OrderInfoService.class));
        enabled.run(ctx -> assertThat(ctx.getBean(ActionExecutor.class)).isInstanceOf(LocalCancellationExecutor.class));
        // 收货开关与退款独立。三个执行器共用远程客户端，各自只能处理注册的动作类型。
        enabled.withPropertyValues("ai.action.executor=mcp", "ai.action.refund-enabled=true",
                        "ai.action.confirm-receipt-enabled=true", "MCP_SERVICE_TOKEN=" + "a".repeat(32))
                .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .withBean(com.easymall.mappers.RefundRequestMapper.class, () -> mock(com.easymall.mappers.RefundRequestMapper.class))
                .withBean(com.easymall.refund.RefundService.class, () -> mock(com.easymall.refund.RefundService.class))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed().hasSingleBean(com.easymall.mcp.McpActionClient.class);
                    assertThat(ctx.getBeansOfType(ActionExecutor.class).values())
                            .allMatch(McpActionExecutor.class::isInstance).extracting(ActionExecutor::type)
                            .containsExactlyInAnyOrder(AiActionType.CANCEL_ORDER, AiActionType.REFUND, AiActionType.CONFIRM_RECEIPT);
                });
        enabled.withPropertyValues("ai.action.executor=mcp", "MCP_SERVICE_TOKEN=" + "a".repeat(32))
                .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(ActionExecutor.class);
                    assertThat(ctx.getBean(ActionExecutor.class)).isInstanceOf(McpActionExecutor.class);
                });
        // 拼错配置或缺失服务认证凭据时，不应悄悄切换到本地执行。
        enabled.withPropertyValues("ai.action.executor=invalid").run(ctx -> assertThat(ctx).hasFailed());
        enabled.withPropertyValues("ai.action.executor=mcp", "MCP_SERVICE_TOKEN=")
                .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .run(ctx -> assertThat(ctx).hasFailed());
    }
}
