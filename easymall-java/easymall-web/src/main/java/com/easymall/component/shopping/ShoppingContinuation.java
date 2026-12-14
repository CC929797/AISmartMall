package com.easymall.component.shopping;

import com.easymall.component.shopping.ShoppingSessionState.CandidateList;
import com.easymall.component.shopping.ShoppingSessionState.SkuReference;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static com.easymall.component.shopping.RequirementExtractor.normalized;

/**
 * 识别用户是否正在操作当前会话的推荐结果。这里仅解析动作和展示位置，商品的当前状态由 MySQL 验证。
 * 无法唯一确定位置时返回追问。代码只接受这条会话实际展示过的 SKU，不从模型文字推断商品 ID。
 * @param kind 本轮导购动作类型
 * @param text 用户输入
 * @param references 用户明确指向的历史 SKU
 * @param cheaper 是否要求更便宜
 * @param lighter 是否要求更轻巧
 * @param sameProduct 是否要求同款商品
 * @param clarification 需要向用户追问的内容
 */
public record ShoppingContinuation(Kind kind, String text, List<SkuReference> references,
                                   boolean cheaper, boolean lighter, boolean sameProduct, String clarification) {
    private static final Pattern ORDINAL = Pattern.compile("第\\s*([0-9]{1,3}|[零〇一二两三四五六七八九十])\\s*(?:款|个|件|台|条|项|张)");
    // 查看和比较共用同一套批次词。前缀要消费完整的「最新一批」，否则「一批」会挡在「第」前面，
    // 整句就可能落入新商品搜索，把「第二款」误当款名，并用空的搜索结果覆盖本来要查看的列表。
    private static final Pattern OLD_LIST = Pattern.compile("原(?:来)?(?:那一?批|那一?组|的|(?=第))|上一批|上一轮(?:批|结果|列表)?");
    private static final Pattern NEW_LIST = Pattern.compile("最新(?:一?批|一?轮|列表|结果)?|这一?批|这一?轮|当前|本轮");
    private static final Pattern POSITION_START = Pattern.compile("^(?:(?:我想|我要|就|还是|帮我|请|给我|选|要|看(?:看|一下)?|查(?:看|一下)?|问(?:问|一下)?|了解(?:一下)?|刚才的?|(?:"
            + OLD_LIST + "|" + NEW_LIST + ")的?)[\\s，,、]*)*第");
    // 「比较轻的笔记本」里的「比较」修饰轻巧程度。只有出现对比动作的语境，才进入候选比较。
    private static final Pattern COMPARE = Pattern.compile("^(?:帮我|请|我想|我要)?\\s*(?:对比|比较(?=\\s*(?:一下|下|第|这|那|前两|两个|两款|最新|上一批|上一轮|原|当前|本轮|[。？?]|$)))"
            + "|(?:款|件|个|两款|这两款).*(?:有什么区别|有何区别|哪个好|哪款好|比一下|对比一下|怎么选)[？?。]?$");
    // 带字段名的赋值和 RequirementPatch 共用动词，让「尺码改为L」与「尺码改成L」都在原分类里修改。
    private static final Pattern EDIT = Pattern.compile("^(?:太贵|换(?:成|个|一[台款件]|另一[台款件]|到)|改(?:成|为|到)|再找|再筛|再加|加上|增加|补充|同时要求|还要|取消|去掉|不限|不限制|不要求|把|将|预算|价格改|库存改|[^，,、。]{1,16}" + RequirementPatch.ASSIGN_VERB + ")");
    private static final Pattern CHEAPER = Pattern.compile("再便宜|更便宜|换(?:成|个|一款)?便宜(?:一点|点|的)|便宜(?:一点|点)(?:的)?");
    private static final Pattern LIGHTER = Pattern.compile("再轻(?:一点|点|些)|更轻(?:一点|点|的)?|轻(?:一点|点|些)(?:的)?|换(?:成|个|一款)?轻的");
    private static final Pattern REPEAT = Pattern.compile("^(?:按(?:原|这些|刚才的)条件)?\\s*(?:重新(?:搜|查|找|推荐)|重搜|再找一(?:批|遍)|再搜一遍)[。！!？?]*$");
    private static final Pattern OTHER_BUSINESS = Pattern.compile("订单|物流|退款|发票|售后|快递");
    private static final String NEED_LIST = "请先让我推荐一批商品，再告诉我想看第几款。";
    private static final String AMBIGUOUS_LIST = "这段对话里有不同的推荐列表。请说明是「最新一批第几款」还是「上一批第几款」。";

    public enum Kind { VIEW, COMPARE, EDIT, CLARIFY }

    /**
     * 顺序为比较、明确序号、相对要求、普通条件改动。独立找商品仍交给原有意图和目录查询。
     * 与现有商品主题无关的问句保持独立，例如看完鱼竿后「找 XL 女装」会开始新的导购。
     */
    public static ShoppingContinuation resolve(String input, ShoppingSessionState state) {
        String text = normalized(input);
        if (OTHER_BUSINESS.matcher(text).find()) {
            return null;
        }
        // 获取上一轮推荐列表的序号
        var positions = ORDINAL.matcher(text).results().map(match -> ordinal(match.group(1))).toList();
        if (COMPARE.matcher(text).find()) {
            if (state == null) {
                return clarify(NEED_LIST);
            }
            if (positions.isEmpty() && text.contains("前两款")) {
                positions = List.of(1, 2);
            }
            if (positions.isEmpty() && text.contains("两款")) {
                CandidateList list = OLD_LIST.matcher(text).find() ? state.previous() : state.latest();
                if (list != null && list.positions().size() == 2) {
                    positions = List.of(1, 2);
                }
            }
            if (positions.size() != 2) {
                return clarify("请告诉我想比较哪两款，例如「比较最新一批的第一款和第二款」。");
            }
            return locate(state, text, positions, Kind.COMPARE, "", false, false);
        }
        boolean cheaper = CHEAPER.matcher(text).find();
        boolean lighter = LIGHTER.matcher(text).find();
        boolean same = RequirementExtractor.refersToSameProduct(text);
        if (!positions.isEmpty() && (POSITION_START.matcher(text).find() || same)) {
            if (state == null) {
                return clarify(NEED_LIST);
            }
            if (positions.size() != 1) {
                return clarify("请告诉我想查看哪一款，或说要比较哪两款。");
            }
            String tail = text.substring(ORDINAL.matcher(text).results().findFirst().orElseThrow().end())
                    .replaceFirst("^[\\s，,、的]+", "");
            boolean edit = EDIT.matcher(tail).find() || cheaper || lighter || RequirementExtractor.isBareMeasurement(tail);
            return locate(state, text, positions, edit ? Kind.EDIT : Kind.VIEW, tail, cheaper, lighter);
        }
        if (state == null) {
            return null;
        }
        String oldCategory = state.query().requirement().category();
        String newCategory = RequirementExtractor.knownCategory(text);
        if (!same && oldCategory != null && newCategory != null && !oldCategory.equals(newCategory)) {
            // 换了类目时使用新的搜索，不把上一个商品的 SKU 规格附加到新类目。
            return null;
        }
        boolean edit = same || cheaper || lighter || EDIT.matcher(text).find() || REPEAT.matcher(text).matches()
                || RequirementExtractor.isBareMeasurement(text);

        return edit ? new ShoppingContinuation(Kind.EDIT, text, List.of(), cheaper, lighter, same, null) : null;
    }

    /**
     * 裸序号优先在最新列表解释。上一批有不同的同序号候选时，要求明确列表版本。
     */
    private static ShoppingContinuation locate(ShoppingSessionState state, String text, List<Integer> positions,
                                               Kind kind, String tail, boolean cheaper, boolean lighter) {
        boolean old = OLD_LIST.matcher(text).find();
        boolean latest = NEW_LIST.matcher(text).find();
        var target = slots(old ? state.previous() : state.latest(), positions);
        if (old && latest) {
            if (kind != Kind.COMPARE) {
                return clarify(AMBIGUOUS_LIST);
            }
            target = mixedComparison(state, text);
            if (target.isEmpty()) {
                return clarify("请在每个序号前面标明列表，例如「比较上一批第一款和最新一批第二款」。");
            }
        }
        if (!old && !latest) {
            var previous = slots(state.previous(), positions);
            if (!previous.isEmpty() && !previous.equals(target)) {
                return clarify(AMBIGUOUS_LIST);
            }
        }
        if (target.isEmpty()) {
            return clarify("这个推荐列表里没有你说的序号。请核对卡片位置，或让我重新搜索。");
        }
        if (kind == Kind.COMPARE && target.getFirst().equals(target.getLast())) {
            return clarify("这两个位置指向同一条规格，请另选一款进行比较。");
        }
        return new ShoppingContinuation(kind, tail, target, cheaper, lighter, kind == Kind.EDIT, null);
    }

    /** 用户逐项标明列表时分别解释序号，「上一批第一款」和「最新一批第一款」也可以是两条不同 SKU。 */
    private static List<SkuReference> mixedComparison(ShoppingSessionState state, String text) {
        var positions = ORDINAL.matcher(text).results().toList();
        if (positions.size() != 2) {
            return List.of();
        }
        var result = new java.util.ArrayList<SkuReference>(2);
        int start = 0;
        for (var position : positions) {
            String scope = text.substring(start, position.start());
            boolean old = OLD_LIST.matcher(scope + "第").find();
            boolean latest = NEW_LIST.matcher(scope).find();
            if (old == latest) {
                return List.of();
            }
            var slot = slots(old ? state.previous() : state.latest(), List.of(ordinal(position.group(1))));
            if (slot.isEmpty()) {
                return List.of();
            }
            result.add(slot.getFirst());
            start = position.end();
        }
        return List.copyOf(result);
    }

    /** 校验序号范围后按原始位置取值，绝不先删除失效项再数第几款。 */
    private static List<SkuReference> slots(CandidateList list, List<Integer> positions) {
        if (list == null || positions.stream().anyMatch(index -> index < 1 || index > list.positions().size())) {
            return List.of();
        }
        return positions.stream().map(index -> list.positions().get(index - 1)).toList();
    }

    private static int ordinal(String digit) {
        String chinese = "零一二三四五六七八九十";
        return switch (digit) {
            case "两" -> 2;
            case "〇" -> 0;
            default -> digit.length() == 1 && chinese.indexOf(digit) >= 0 ? chinese.indexOf(digit) : Integer.parseInt(digit);
        };
    }

    /** 相对条件先用已选规格。没有选中项时，仅有一个实际展示 SKU 才具备唯一参照。 */
    public SkuReference referenceForRelative(ShoppingSessionState state) {
        if (!references.isEmpty()) {
            return references.getFirst();
        }
        if (state.selected() != null) {
            return state.selected();
        }
        return state.latest().positions().size() == 1 ? state.latest().positions().getFirst() : null;
    }

    /**
     * 同款改规格可以仅定位到商品。若前一批多张卡实际上是同一商品，可按其商品 ID 在可用规格中继续筛选。
     * 该回退只用于同款换规格。更轻、再便宜和查看某个位置必须定位到一条精确 SKU。
     */
    public String singleProduct(ShoppingSessionState state) {
        var referencesToUse = references.isEmpty() ? state.latest().positions() : references;
        var ids = referencesToUse.stream().map(SkuReference::productId).distinct().toList();
        return ids.size() == 1 ? ids.getFirst() : null;
    }

    public boolean repeats() {
        return REPEAT.matcher(text).matches();
    }

    private static ShoppingContinuation clarify(String text) {
        return new ShoppingContinuation(Kind.CLARIFY, "", List.of(), false, false, false, text);
    }
}
