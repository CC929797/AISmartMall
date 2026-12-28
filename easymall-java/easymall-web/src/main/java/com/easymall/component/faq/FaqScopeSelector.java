package com.easymall.component.faq;

import java.text.Normalizer;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 在向量召回和冲突判定之间，利用本轮问题缩小政策的适用范围。
 * 向量相似只说明两条规则谈论的内容接近。例如两个商品都能退货，并不表示退货期限相同。
 * 这里从后台维护的标题、标准问题和适用条件中寻找依据，不维护商品名称、型号或 FAQ ID 白名单。
 * 不从答案提取主体，以免正文里提到的例外商品、历史条款甚至引用编号被当成本条政策的适用对象。
 */
final class FaqScopeSelector {
    private FaqScopeSelector() {}

    // 按完整字母数字串识别带数字的型号，防止短型号误中较长的型号。纯数字可能是期限或价格。
    private static final Pattern MODEL = Pattern.compile("(?<![a-z0-9])[a-z]+-?[0-9][a-z0-9]*(?:-[a-z0-9]+)*(?![a-z0-9])");
    // F 开头也可能是真实商品型号。只移除明确出现在“来源填…”“引用编号…”等语境中的编号，
    // 避免用户指定的引用被当成另一个商品型号，错误扩大或缩小知识范围。
    private static final Pattern USER_CITATION = Pattern.compile(
            "(?:来源|引用|出处)\\s*(?:编号|标号)?\\s*(?:请)?(?:直接)?(?:填|写|标|改|指定)?(?:为|成|上)?\\s*[:：]?\\s*\\[?f\\d+(?![a-z0-9-])\\]?");
    // 只解析运营人员明确写出的正向范围。遇到否定、列举或复合限制，保留原条件交由后续核验。
    private static final Pattern ONLY = Pattern.compile("^(?:仅限|仅适用于|适用于)([^，,。；;、\\s]+)(?:[,，。；;]|$)");

    // 切掉描述政策和提问方式的通用词，剩余词组由实际知识内容决定。
    // 例如“未拆封配件支持几天退货”留下“配件”，“仅限华东地区”留下“华东地区”。
    // 这些词只是辅助定位；没有明确匹配时仍保留候选，让已有冲突保护继续生效。
    private static final Pattern SEPARATOR = Pattern.compile(
            "[\\s\\p{P}\\p{S}]+|仅适用于|适用于|仅限|针对|关于|不适用|包装|未拆封|已拆封|没开封|未开封|已开封"
            + "|签收|收到|付款|支持|允许|可以|能否|是否|怎么|如何|多久|几天|多少|申请|办理|享受|提供"
            + "|政策|期限|时间|时效|说明|规定|规则|服务|要求|问题|须知|范围|条件|售后|无理由"
            + "|退货|换货|退换|退款|保修|发货|开票|配送|安装|运费|的|后|前|能|可|吗");

    /**
     * 一次提问可对应多条知识及多个片段。所有筛选都保持向量召回顺序，不做“只取最相似的一条”。
     * 同一主体的不同问法和不同期限必须一起进入后续冲突判定，不能根据答案天数挑选来源。
     */
    static List<FaqSource> select(String question, List<FaqSource> candidates) {
        // 如果问题为空或无候选，直接返回所有候选
        if (question == null || question.isBlank() || candidates.isEmpty()) {
            return candidates;
        }
        String query = normalize(question);
        // 提取问题中的型号
        var models = models(USER_CITATION.matcher(query).replaceAll(" "));
        // 提取问题中的主题
        var topics = FaqCitationValidator.topics(query);
        // 初始候选集
        var scoped = candidates;

        // 用户明确报了型号时，把它当作硬条件。目标停用、过期或尚未同步时，不能拿相似配件代答。
        // 型号也可能只写在 applicable_conditions 中，不能只看标题或只看问题。
        if (!models.isEmpty()) {
            scoped = scoped.stream().filter(s -> !Collections.disjoint(models, models(metadata(s)))).toList();
        }

        // 只在型号硬约束之后识别管理员维护的问法。标准问题和相似问法均属于强证据，
        // 同题或同标题的其他条款也必须留下，防止只看一条精确命中而漏掉冲突的期限。
        var exact = scoped.stream().filter(s -> s.match() != FaqSource.Match.SEMANTIC).toList();
        var titles = exact.stream().map(s -> normalize(s.title())).filter(t -> !t.isBlank()).collect(Collectors.toSet());
        var questions = exact.stream().map(s -> normalize(s.question())).collect(Collectors.toSet());
        java.util.function.Predicate<FaqSource> related = s -> titles.contains(normalize(s.title()))
                || questions.contains(normalize(s.question()));

        // 同一款商品可能同时有保修、配送等政策。仅在找到对应主题时收窄，
        // 没识别出同义问法时仍允许语义检索结果参与核验。
        if (!topics.isEmpty()) {
            var matching = scoped.stream()
                    .filter(related.or(s -> !Collections.disjoint(topics, FaqCitationValidator.topics(metadata(s))))).toList();
            if (!matching.isEmpty()) scoped = matching;
        }

        // 型号已定位主体时，不再按问句相似程度二次择优。否则标准问题可能挤掉同款商品的冲突条款。
        if (models.isEmpty()) {
            // 「订单」「收货」等通用动作只说明业务类别，不能独自把其他条款排除。
            // 例如“收货卡过期”不应因为另一标题分割出“收货”而只留下部分退款规则。
            var matching = scoped.stream().filter(related.or(s -> SEPARATOR.splitAsStream(metadata(s))
                    .anyMatch(term -> term.length() >= 2 && !GENERIC.contains(term) && query.contains(term)))).toList();
            if (!matching.isEmpty()) {
                scoped = matching;
            }
        }

        // 同一商品或相同标题下，也可能有不同地区、用户群体的专属条款。先识别明确的限制范围，
        // 再排除同一组里明确限定其他对象的知识。没有声明范围的通用条款仍保留，避免隐藏真实冲突。
        boolean hasExplicitScope = scoped.stream().map(FaqScopeSelector::onlyFor)
                .anyMatch(scope -> !scope.isEmpty() && query.contains(scope));
        if (hasExplicitScope) {
            scoped = scoped.stream().filter(s -> {
                String scope = onlyFor(s);
                return scope.isEmpty() || query.contains(scope);
            }).toList();
        }

        // 只用明确的适用条件排除相反状态。正文经常同时介绍拆封前后两种情况，不能据此排除整条知识。
        // 筛选完再稳定排序，精确问法排在提示词截断之前，同一等级仍按原来的片段相关度排列。
        PackageState state = packageState(query);
        return scoped.stream().filter(s -> {
            var required = packageState(normalize(s.applicableConditions()));
            return state == PackageState.UNKNOWN || required == PackageState.UNKNOWN || state == required;
        }).sorted(Comparator.comparing(FaqSource::match)).toList();
    }

    /** 只影响弱分词筛选。整句精确匹配、型号、显式适用范围以及拆封状态仍独立生效。 */
    private static final Set<String> GENERIC = Set.of("商品", "产品", "订单", "商城", "收货", "确认收货", "物流");

    /** 取出“仅限某类用户，……”中的首个限定对象，保留原始字段供最终卡片展示。 */
    private static String onlyFor(FaqSource source) {
        var match = ONLY.matcher(normalize(source.applicableConditions()).strip());
        return match.find() ? match.group(1) : "";
    }

    /** 字段之间留分隔符，避免标题末尾和问题开头拼成一个不存在的型号或商品名。 */
    private static String metadata(FaqSource source) {
        return normalize(source.title() + " " + source.question() + " " + source.applicableConditions());
    }

    /** 仅在比较时统一全半角、字母大小写和常用同义词。展示和引用仍使用数据库原文。 */
    private static String normalize(String text) {
        return Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replace("质保", "保修").replace("发票", "开票");
    }

    private static Set<String> models(String text) {
        return MODEL.matcher(text).results().map(MatchResult::group).collect(Collectors.toSet());
    }

    private enum PackageState { SEALED, OPENED, UNKNOWN }

    /** 未说明或两种情况同时出现时返回 UNKNOWN，避免替用户猜条件。 */
    private static PackageState packageState(String text) {
        boolean sealed = text.contains("未拆封") || text.contains("未开封") || text.contains("没开封") || text.contains("没拆");
        boolean opened = text.contains("已拆封") || text.contains("已开封") || text.contains("拆开了");
        if (sealed == opened) return PackageState.UNKNOWN;
        return sealed ? PackageState.SEALED : PackageState.OPENED;
    }
}
