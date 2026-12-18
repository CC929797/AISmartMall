package com.easymall.service;

import com.easymall.entity.enums.PromptTypeEnum;
import com.easymall.exception.BusinessException;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 只解析固定名字，不支持表达式或递归插值。用户原话中的百分号、美元符和花括号保持原样。
 */
public final class PromptTemplateRenderer {
    private static final Pattern SLOT = Pattern.compile("\\{\\{([a-z]+)}}");

    private PromptTemplateRenderer() {}

    /**
     * 获取不同提示词需要的参数
     * 顺序只用于迁移旧 Redis 模板，运行时根据字段名绑定。
     * @param type 提示词类型
     */
    public static List<String> fields(PromptTypeEnum type) {
        return switch (type) {
            case GLOBAL -> List.of();
            case USER_INTENT, CHAT -> List.of("question");
            case PRODUCT_SEARCH -> List.of("candidates", "question");
            case FAQ -> List.of("sources", "question");
            default -> throw new BusinessException("该类型没有可配置的提示词");
        };
    }

    /**
     * 检查模板占位符是否合法
     * 非法模板停在草稿入口。删除合法占位后若还剩双括号，通常是字段拼错或漏写闭合符号。
     * @param type 提示词类型
     * @param text 模板文本
     */
    public static void validate(PromptTypeEnum type, String text) {
        if (text == null || text.isBlank() || text.length() > 12000 || text.contains("%s")) {
            throw new BusinessException("模板应为 1 至 12000 字，请使用命名占位符");
        }
        var expected = fields(type);
        var seen = new HashSet<String>();
        var matcher = SLOT.matcher(text);
        while (matcher.find()) {
            if (!seen.add(matcher.group(1))) throw new BusinessException("占位符不能重复");
        }
        String rest = matcher.replaceAll("");
        if (rest.contains("{{") || rest.contains("}}") || !seen.equals(Set.copyOf(expected))) {
            throw new BusinessException("占位符格式错误，本模板需要 " + expected);
        }
    }

    /**
     * 将实际参数填入模板
     * @param type 提示词类型
     * @param text 模板文本
     * @param args 实际参数
     * @return 填入参数后的模板
     */
    public static String render(PromptTypeEnum type, String text, Map<String,String> args) {
        validate(type, text);
        if (!args.keySet().equals(Set.copyOf(fields(type)))) {
            throw new BusinessException("模板参数不完整");
        }
        return SLOT.matcher(text).replaceAll(m -> Matcher.quoteReplacement(args.get(m.group(1))));
    }

    /**
     * 兼容旧版本的 %s 提示词
     * 只在尚未建立正式版本时读取旧模板。旧聊天的第一个参数曾是知识库，迁移后与普通对话分开。
     * @param type 提示词类型
     * @param legacy 旧模板文本
     * @return 兼容旧模板的文本
     */
    public static String migrate(PromptTypeEnum type, String legacy) {
        if (legacy == null || legacy.isBlank()) {
            return type.getPrompt();
        }
        String text = legacy;
        if (legacy.contains("%s")) {
            if (type == PromptTypeEnum.CHAT) {
                text = text.replaceFirst("%s", "普通对话无政策资料");
            }
            for (String field : fields(type)) {
                text = text.replaceFirst("%s", "{{" + field + "}}");
            }
        }
        try {
            validate(type, text);
            return text;
        } catch (BusinessException invalid) {
            // 不改动原 Redis 键。损坏的旧模板不能阻断线上对话。
            return type.getPrompt();
        }
    }
}
