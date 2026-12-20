package com.easymall.service;

import com.easymall.commonent.RedisComponent;
import com.easymall.entity.enums.PromptTypeEnum;
import com.easymall.entity.vo.PromptVersionHistoryVO;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.PromptVersionMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * 每种模板有一个生效版本号。编辑永远创建草稿，发布和回退只切换指针并追加审计记录。
 * 读取时先问 MySQL 当前版本和摘要，Redis 只缓存不可变正文，旧缓存不会覆盖新发布的内容。
 */
@Service
public class PromptVersionService {
    private final PromptVersionMapper promptVersionMapper;
    private final RedisComponent redis;

    public PromptVersionService(PromptVersionMapper promptVersionMapper, RedisComponent redis) {
        this.promptVersionMapper = promptVersionMapper;
        this.redis = redis;
    }

    /**
     * 获取当前生效版本。
     * 先从 Redis 读取缓存，如果摘要不一致则从数据库读取并更新缓存。
     * @param type 模板类型
     * @return 当前生效版本
     */
    public Snapshot current(PromptTypeEnum type) {
        String key = type.getKey();
        // 只查当前版本的元数据，等缓存未命中或摘要不一致时，再按此版本号查询正文。
        // 从ai_prompt_current表中查询当前版本的元数据
        var pointer = promptVersionMapper.selectCurrent(key);
        // 如果没有当前版本，则使用内置模板。
        if (pointer == null) {
            // 单独启动 Web 或尚未运行升级初始化时，只读内置模板。聊天线程不会写配置或依赖旧 Redis 键。
            String content = type.getPrompt();
            return new Snapshot(content, 0, digest(content), null);
        }
        // 设置缓存键
        var cacheKey = "published:" + key + ":" + pointer.versionNo();
        String content;
        try {
            // 尝试从 Redis 缓存中获取模板内容
            content = redis.getPrompt(cacheKey);
        } catch (RuntimeException unavailable) {
            content = null;
        }
        // 判断缓存是否一致，如果一致则使用缓存
        if (content == null || !digest(content).equals(pointer.contentHash())) {
            // 从ai_prompt_version数据库中获取模板内容
            content = promptVersionMapper.selectContent(key, pointer.versionNo());
            if (content == null || !digest(content).equals(pointer.contentHash())) {
                throw new BusinessException("模板摘要不一致");
            }
            try {
                // 将模板内容保存到 Redis 缓存
                redis.savePrompt(cacheKey, content);
            } catch (RuntimeException unavailable) {
                /* 缓存故障不改变数据库发布结果。 */
            }
        }
        return new Snapshot(content, pointer.versionNo(), pointer.contentHash(), pointer.evaluationId());
    }

    /**
     * 获取历史版本
     * 查看某一类型的所有版本，按版本号倒序列出当前、历史和草稿。
     */
    public List<PromptVersionHistoryVO> history(String key) {
        type(key);
        // 查询提示词的历史版本
        return promptVersionMapper.selectHistory(key);
    }

    /**
     * 初始化模板版本
     * 管理端启动时每种类型单独初始化一次。只在第一次建立 V0 时访问旧 Redis 键。
     * 同时启动多台管理端时，先锁指针再检查版本，后取得锁的一方复用已经提交的 V0。
     * 修改旧键、清理缓存或重新部署都不能覆盖已经发布的模板。
     */
    @Transactional
    public void initialize(String key) {
        ensureBaseline(key, "system");
    }

    /**
     * 确保 V0 初始版本存在
     * @param key 模板类型
     * @param actor 操作者
     */
    private void ensureBaseline(String key, String actor) {
        var type = type(key);
        promptVersionMapper.ensureCurrent(key);
        lock(key);
        if (promptVersionMapper.existsBaseline(key)) {
            return;
        }

        // Redis 无法连接时让本次初始化回滚，下次启动可重试，避免把暂时不可用误认为从未配置。
        String legacy = redis.getPrompt(key);
        String content = PromptTemplateRenderer.migrate(type, legacy);
        try {
            requireProtocol(type, content);
        } catch (BusinessException incompatible) {
            content = type.getPrompt();
        }
        String note = legacy == null || legacy.isBlank() ? "内置初始模板"
                : content.equals(type.getPrompt()) ? "采用内置模板，原配置保留在旧缓存键" : "迁移旧模板";
        insert(key, 0, content, note, actor);
        smoke(key, 0, actor);
        // V0 已由指针表的默认值选中，初始化时只补齐发布信息，无需追加版本切换记录。
        markPublished(key, 0, actor);
    }

    /**
     * 创建新版本草稿
     * 同类型编辑通过行锁串行分配版本。V0 记录旧版线上正文，第一次发布后也可以回退。
     * @param key 模板类型
     * @param content 模板正文
     * @param note 修改说明
     * @param actor 操作者
     * @return 新版本号
     */
    @Transactional
    public long draft(String key, String content, String note, String actor) {
        var type = type(key);
        // 校验模板内容
        PromptTemplateRenderer.validate(type, content);
        if (note == null || note.isBlank() || note.length() > 300) throw new BusinessException("请填写 1 至 300 字修改说明");
        // 确保 V0 初始版本存在
        ensureBaseline(key, actor);
        // ensureBaseline 已锁住当前类型的指针行，直到本事务结束，其他编辑者才能分配下一版本。
        long next = promptVersionMapper.selectMaxVersion(key) + 1;
        // 插入新版本
        insert(key, next, content, note, actor);
        // 返回新版本号
        return next;
    }

    /**
     * 处理并发操作
     * 锁住当前类型，防止其他编辑者同时分配版本号。
     * @param key 模板类型
     * @return 当前版本号
     */
    private long lock(String key) {
        Long version = promptVersionMapper.selectCurrentForUpdate(key);
        if (version == null) throw new BusinessException("请先保存草稿");
        return version;
    }

    /**
     * 插入新版本
     * @param key 模板类型
     * @param version 版本号
     * @param content 模板正文
     * @param note 修改说明
     * @param actor 操作者
     */
    private void insert(String key, long version, String content, String note, String actor) {
        promptVersionMapper.insertVersion(key, version, content, digest(content), note, actor);
    }

    /**
     * 检查输出契约
     * 旧模板和新草稿必须满足相同的输出契约，避免迁移时 V0 无法通过检查，连新草稿也无法保存。
     * @param type 模板类型
     * @param content 模板正文
     */
    private static void requireProtocol(PromptTypeEnum type, String content) {
        var protocol = switch (type) {
            // 新版仅返回状态和引用。旧版包含额外的 answer 字段，仍可通过检查并支持历史回退。
            case FAQ -> List.of("citations","UNCERTAIN","OK","status");
            case PRODUCT_SEARCH -> List.of("productId");
            case USER_INTENT -> List.of("intent","PRODUCT_SEARCH","QUERY_ORDER","CHAT");
            default -> List.<String>of();
        };
        // 检查输出契约
        // 如果模板正文中缺少任何一个输出字段，则抛出异常
        if (!protocol.stream().allMatch(content::contains)) {
            throw new BusinessException("缺少输出契约 " + protocol);
        }
    }

    /**
     * 固定的离线模板冒烟。检查特殊字符、字段注入及输出契约，不把它当成真实模型准确率评测。
     */
    @Transactional
    public String smoke(String key, long version, String actor) {
        var type = type(key);
        lock(key);
        String content = promptVersionMapper.selectContent(key, version);
        if (content == null) throw new BusinessException("版本不存在");
        for (String question : List.of("付款后如何开票？", "100% 的 $1 与 \\ 路径 {{sources}}", "找20元以内的鱼竿")) {
            var args = new HashMap<String,String>();
            for (String field : PromptTemplateRenderer.fields(type)) {
                args.put(field, field.equals("question") ? question : "[" + field + "-fixture]");
            }
            String result = PromptTemplateRenderer.render(type,content,args);
            if (args.values().stream().anyMatch(value -> !result.contains(value))) throw new BusinessException("冒烟检查未通过");
        }
        requireProtocol(type, content);
        String id = UUID.randomUUID().toString();
        // 同一份不可变模板重复检查时复用评测编号，已有发布记录的关联始终有效。
        int updated = promptVersionMapper.saveSmokeResult(key, version, digest(content), id,
                "3/3 模板渲染及输出契约通过", actor);
        if (updated != 1) throw new BusinessException("模板摘要不一致，请重新保存草稿");
        // 当版本已经检查过，数据库保留的是之前的编号，所以不能直接返回本次生成的 UUID。
        return promptVersionMapper.selectEvaluationId(key, version);
    }

    private void markPublished(String key, long version, String actor) {
        if (promptVersionMapper.markPublished(key, version, actor) != 1) {
            throw new BusinessException("版本未通过冒烟检查，请先验证");
        }
    }

    /**
     * 发布版本或回退
     * 同一接口处理发布和回退。页面看到的当前版本已变化时要求刷新，防止覆盖其他管理员刚发布的版本。
     * @param key 模板类型
     * @param version 要发布的版本号
     * @param expected 期望的当前版本号
     * @param actor 操作者
     */
    @Transactional
    public void publish(String key, long version, long expected, String actor) {
        type(key);
        long previous = lock(key);
        // 检查版本号是否匹配
        if (previous != expected || previous == version) {
            throw new BusinessException("生效版本已变化或已发布，请刷新");
        }
        // 发布信息、切换记录和生效指针必须一起提交。任一步失败，都让事务回滚到原版本。
        markPublished(key, version, actor);
        // 插入发布记录
        // 如果插入发布记录失败，则回滚到原版本
        if (promptVersionMapper.insertRelease(key, previous, version, actor) != 1
                || promptVersionMapper.updateCurrent(key, version) != 1) {
            throw new BusinessException("版本切换失败，请刷新后重试");
        }
    }

    /**
     * 模板快照。包含版本号和摘要，用于客户端比对缓存。
     * @param content 模板正文
     * @param version 版本号
     * @param hash 摘要
     * @param evaluationId 评测编号
     */
    public record Snapshot(String content, long version, String hash, String evaluationId) {}

    /**
     * 根据 key 获取提示词类型
     * @param key 提示词类型 key
     * @return 提示词类型
     */
    public static PromptTypeEnum type(String key) {
        var type = PromptTypeEnum.getByKey(key);
        if (type == null || type.getPrompt().isBlank()) throw new BusinessException("未知提示词类型");
        return type;
    }

    /**
     * 计算字符串的 SHA-256 摘要
     * @param value 需要计算摘要的字符串
     * @return SHA-256 摘要
     */
    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
