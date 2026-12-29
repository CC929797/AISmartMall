package com.easymall.service;

import com.easymall.observation.AiTrace;
import org.springframework.beans.factory.annotation.Autowired;
import io.micrometer.core.instrument.MeterRegistry;
import com.easymall.entity.po.AgentMessage;
import com.easymall.configuration.AiExecutionProperties;
import com.easymall.exception.BusinessException;
import com.easymall.security.CurrentUser;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.Disposables;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * 管理当前 Web 实例的 AI 在途任务，记录各用户占用的名额和每个任务的取消句柄。
 * 会话归属、活动消息 ID 和最终状态由数据库维护。本注册表供执行服务在事务提交后操作本地资源。
 */
@Component
public class AiTaskRegistry {
    @Autowired(required = false)
    private MeterRegistry meters;
    private final AiExecutionProperties limits;

    // 登记表只保留本机在途消息。重启后恢复过期任务时没有原始计时起点，不能补算耗时。
    AiTrace trace(Integer id) {
        Execution execution = active.get(id);
        return execution == null ? AiTrace.NONE : execution.trace;
    }

    /**
     * 消息保存并获得 ID 后登记，取消时可用该 ID 直接找到执行对象。
     */
    private final Map<Integer, Execution> active = new ConcurrentHashMap<>();
    /** 用户名额和实例总名额在同一把锁内更新。 */
    private final Map<String, Integer> byOwner = new HashMap<>();
    private int count;
    private boolean stopping;

    public AiTaskRegistry(AiExecutionProperties limits) {
        this.limits = limits;
    }

    /**
     * 受理前准备一个执行对象，此时还没有占用任何并发名额。
     */
    Execution prepare(String owner) {
        return new Execution(owner);
    }

    /**
     * 一次检查用户和实例两项限额，两项都满足时才同时占用。
     */
    private synchronized void reserve(Execution execution) {
        int usedByOwner = byOwner.getOrDefault(execution.owner, 0);
        if (stopping || count >= limits.getMaxInFlight() || usedByOwner >= limits.getMaxInFlightPerUser()) {
            String reason = stopping ? "stopping" : count >= limits.getMaxInFlight() ? "instance" : "user";
            new AiTrace(meters, null, null, execution.started).decision("admission_rejected", reason);
            throw new BusinessException("购物助手暂时繁忙，请稍后重试。");
        }
        count++;
        byOwner.put(execution.owner, usedByOwner + 1);
        execution.reserved = true;
    }

    /**
     * 事务回滚、调度失败和响应式终止共用这一步，reserved 标记使名额最多归还一次。
     */
    private synchronized void release(Execution execution) {
        if (!execution.reserved) return;
        execution.reserved = false;
        count--;
        byOwner.computeIfPresent(execution.owner, (owner, used) -> used == 1 ? null : used - 1);
    }

    /**
     * 撤销本实例中的订阅，并返回取消前的阶段供日志使用。
     * 调用方先完成数据库终态更新。重启恢复或尚未登记时，本实例可能没有此消息的句柄。
     */
    String cancel(Integer messageId) {
        Execution execution = active.get(messageId);
        if (execution == null) return "UNREGISTERED";
        String phase = execution.phase();
        execution.subscription.dispose();
        return phase;
    }

    /**
     * 停机时停止接收新任务，再取消所有已登记的订阅。
     */
    void shutdown() {
        synchronized (this) {
            stopping = true;
        }
        active.values().forEach(execution -> execution.subscription.dispose());
    }

    /**
     * 一条消息的本地执行记录，受理、阶段执行和终态处理共享它。
     */
    public final class Execution {
        private final String owner;
        // 提前到受理事务之前计时，这样首响应耗时也包含查重、申请名额和消息落库。
        private final long started = System.nanoTime();
        private AiTrace trace = AiTrace.NONE;

        void accepted(AgentMessage message, boolean duplicate) {
            trace = new AiTrace(meters, message.getTraceId(), message.getMessageId(), started);
            trace.accepted(duplicate);
        }

        public AiTrace trace() {
            return trace;
        }

        private final Disposable.Swap subscription = Disposables.swap();
        private volatile String phase = "QUEUE";
        private volatile Consumer<String> stageListener = ignored -> {};
        private Integer messageId;
        private boolean reserved;

        private Execution(String owner) {
            this.owner = owner;
        }

        /**
         * 校验当前执行句柄是否属于指定用户和消息 ID。
         * Web 受理消息时已从登录态取得 owner，注册时再绑定持久化消息 ID。
         * 远程签票前要求两个值同时匹配，避免把别的会话消息交给当前执行句柄。
         * 只还原业务执行所需的身份，不保留浏览器令牌、昵称等资料，也不从模型参数获取 userId。
         * @param messageOwner 消息归属的用户Id
         * @param id 消息 ID
         */
        public CurrentUser requireCaller(String messageOwner, Integer id) {
            synchronized (AiTaskRegistry.this) {
                if (owner == null || owner.isBlank() || !owner.equals(messageOwner)
                        || messageId == null || !messageId.equals(id) || active.get(id) != this || stopped()) {
                    throw new SecurityException("AI 请求归属无效");
                }
                // 还原业务执行所需的身份
                return new CurrentUser(owner, null, null, CurrentUser.Role.USER);
            }
        }

        /**
         * 新请求持有容量，重复请求在受理阶段直接返回。
         */
        void reserve() {
            AiTaskRegistry.this.reserve(this);
        }

        /**
         * 受理事务提交后绑定消息 ID，早于任何阶段的调度，便于及时处理取消。
         */
        void register(Integer id) {
            synchronized (AiTaskRegistry.this) {
                if (stopping) {
                    throw new RejectedExecutionException("AI 执行正在停止");
                }
                messageId = id;
                active.put(id, this);
            }
        }

        /**
         * 句柄返回前已收到取消时，Swap 会立即取消新装入的订阅，避免遗漏这个时序窗口。
         */
        void bind(Disposable handle) {
            subscription.update(handle);
        }

        /**
         * 本地订阅是否已撤销，供阶段启动前和分片推送前快速检查。
         */
        public boolean stopped() {
            return subscription.isDisposed();
        }

        /**
         * 受理后注册阶段事件的发布入口，便于对话页面显示当前进度。
         */
        void onStageChanged(Consumer<String> listener) {
            stageListener = listener;
        }

        /**
         * 在阶段通过状态校验、即将真正执行时更新，用于记录在何处收到取消。
         */
        void enter(String stage) {
            phase = stage;
            if (!stopped()) {
                stageListener.accept(stage);
            }
        }

        String phase() {
            return phase;
        }

        /**
         * 删除本次登记并归还容量。只移除与当前对象一致的登记，重复清理保持安全。
         */
        void close() {
            if (messageId != null) active.remove(messageId, this);
            AiTaskRegistry.this.release(this);
        }
    }
}
