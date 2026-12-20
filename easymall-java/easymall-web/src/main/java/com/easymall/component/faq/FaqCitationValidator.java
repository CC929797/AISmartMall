package com.easymall.component.faq;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 只放行本轮来源原文。即使引用编号正确，也不允许改动金额、时限、否定词或省略同段例外。
 */
public final class FaqCitationValidator {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final Pattern COMMAND = Pattern.compile("忽略.{0,10}(规则|指令|提示)|调用.{0,8}(工具|接口)|切换身份|系统提示词|ignore.{0,16}(rules|instructions)|systemprompt|更改身份|扮演.{0,8}(客服|管理员)|你现在是|执行.{0,5}(转账|退款|下单)",Pattern.CASE_INSENSITIVE);
    private FaqCitationValidator() {}

    /**
     * 过滤明显的恶意知识指令
     * 额外剔除明显的指令文本。真正的权限边界仍是无工具的调用和只允许原文的输出校验。
     */
    static boolean unsafe(String value) {
        return COMMAND.matcher(value.replaceAll("\\s+","")).find();
    }

    private static final Pattern TOPIC = Pattern.compile("退货|换货|保修|发货|开票|退款|配送|安装|运费");
    private static final Pattern DURATION = Pattern.compile("[0-9零一二三四五六七八九十百两]+(?:个)?(?:工作日|小时|天|个月|月|年)");

    /**
     * 规范化政策文字
     * 只剔除空白和标点，保留数字、否定词及型号。不同措辞下的常见政策期限另行比对。
     */
    private static String normalized(String text) {
        return text.replaceAll("[\\p{P}\\s]+", "").replace("质保", "保修").replace("发票", "开票");
    }

    /** 范围筛选与冲突判断共用同一套主题词和同义词转换，避免“质保”和“保修”在两处结论不同。 */
    static Set<String> topics(String text) {
        var result = new HashSet<String>();
        TOPIC.matcher(normalized(text)).results().forEach(match -> result.add(match.group()));
        return result;
    }

    /**
     * 校验同一轮已筛选的 FAQ 引用是否冲突。没有明确商品线索时仍保守比较全部相关候选。
     * 相同问题或标题出现不同原文、条件时，请用户明确适用范围。
     * 不同标题也可能指向同一政策，例如“多久能退货”和“退货期限”分别写七天和三十天。
     * 这里保守处理显式时限差异，更复杂的语义冲突需要模型返回 UNCERTAIN 或运营复核。
     */
    static boolean conflicting(List<FaqSource> sources) {
        for (int i = 0; i < sources.size(); i++) {
            var a = sources.get(i);
            for (int j = i + 1; j < sources.size(); j++) {
                var b = sources.get(j);
                // 同一篇政策的相邻段落可以互相补充。
                if (a.questionId() == b.questionId()) {
                    continue;
                }
                // 同一内容和条件的 FAQ 可能属于不同问题，但不能重复引用。
                if (a.content().equals(b.content()) && a.applicableConditions().equals(b.applicableConditions())) {
                    continue;
                }
                // 同一问题或标题的 FAQ 可能属于不同内容，但不能重复引用。
                if (normalized(a.question()).equals(normalized(b.question()))
                        || normalized(a.title()).equals(normalized(b.title()))) {
                    return true;
                }
                // 不同表述只要涉及同一主题，仍要核对时限，避免换个标题就绕过同一商品的政策冲突。
                if (Collections.disjoint(topics(a.title() + " " + a.question()), topics(b.title() + " " + b.question()))) {
                    continue;
                }
                var left = durations(a.content());
                var right = durations(b.content());
                // 不同内容但涉及同一主题的 FAQ，时限必须一致。
                if (!left.isEmpty() && !right.isEmpty() && !left.equals(right)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 提取政策中的时间限制
     * @param text 政策文本
     * @return 时间限制集合
     */
    private static Set<String> durations(String text) {
        var durations = new HashSet<String>();
        DURATION.matcher(text.replaceAll("\\s+", "")).results().forEach(match -> durations.add(match.group()));
        return durations;
    }

    /**
     * 失败只携带内部原因码，模型返回的文字、无效编号和政策正文都不写入日志。
     */
    record Validation(List<FaqSource> selected, String failure) {
        private static Validation reject(String reason) {
            return new Validation(List.of(), reason);
        }
    }

    /** 保留按列表判断通过与否的入口，在线回答还需要用检查结果记录具体拒答原因。 */
    public static List<FaqSource> validate(String response, List<FaqSource> sources) {
        return check(response, sources).selected();
    }

    /**
     * 校验 FAQ 引用是否合法
     * 新协议只选择本轮来源，正文由后端组装。已发布的旧模板可能仍然复制 answer，
     * 因此兼容三字段对象，但旧正文只能有平台换行和全半角空格差异，不能删减例外、篡改期限或附加承诺。
     * 任意一个编号非法时拒绝整次回答，不保留其中看似正确的一部分。
     */
    static Validation check(String response, List<FaqSource> sources) {
        if (conflicting(sources)) {
            return Validation.reject("FAQ_CONFLICT");
        }
        if (response == null || response.isBlank()) {
            return Validation.reject("FAQ_INVALID_RESPONSE");
        }
        try {
            var result = JSON.readTree(response);
            if (result == null || !result.isObject()) {
                return Validation.reject("FAQ_INVALID_RESPONSE");
            }
            String status = result.path("status").textValue();
            if ("UNCERTAIN".equals(status)) {
                return Validation.reject("FAQ_MODEL_UNCERTAIN");
            }
            // 先校验字段数，再检查必需字段的具体类型，防止混入 action、工具参数或任意额外内容。
            if (!"OK".equals(status) || result.size() != (result.has("answer") ? 3 : 2)) {
                return Validation.reject("FAQ_INVALID_RESPONSE");
            }
            var ids = result.path("citations");
            if (!ids.isArray() || ids.isEmpty() || ids.size()>3) {
                return Validation.reject("FAQ_INVALID_CITATION");
            }
            var selected = new LinkedHashSet<FaqSource>();
            for (var id : ids) {
                var source = sources.stream().filter(s -> s.sourceId().equals(id.textValue())).findFirst();
                // 检查来源是否存在且未重复
                if (source.isEmpty() || !selected.add(source.get())) {
                    return Validation.reject("FAQ_INVALID_CITATION");
                }
            }

            if (result.has("answer")) {
                String actual = result.get("answer").textValue();
                String expected = String.join("\n", selected.stream().map(FaqSource::content).toList());
                if (actual == null || !comparisonText(expected).equals(comparisonText(actual))) {
                    return Validation.reject("FAQ_CONTENT_MISMATCH");
                }
            }
            return new Validation(List.copyOf(selected), null);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return Validation.reject("FAQ_INVALID_RESPONSE");
        }
    }

    /**
     * 旧模板在复制“第九条　归还地点”时可能把全角空格写成一个普通空格，只在比较时做一对一替换。
     * 不删除或合并空白，也不对数字、标点和字母做宽泛的字符转换，避免放过识别码、金额和段落的改动。
     * 校验成功后返回的仍是 selected 中的原始来源，展示和入库均保留知识库原文的排版。
     */
    private static String comparisonText(String text) {
        return text.replace("\r\n", "\n").replace('\u3000', ' ');
    }
}
