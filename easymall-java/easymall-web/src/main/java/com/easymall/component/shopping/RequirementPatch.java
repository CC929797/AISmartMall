package com.easymall.component.shopping;

import com.easymall.component.shopping.RequirementExtractor.CatalogSkuPhrase;
import com.easymall.component.shopping.RequirementExtractor.ProposedFields;
import com.easymall.component.shopping.ShoppingSessionState.Query;
import com.easymall.entity.query.ShoppingSkuPhraseQuery.Term;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.easymall.component.shopping.RequirementExtractor.normalized;
import static com.easymall.component.shopping.RequirementExtractor.normalizedPropertyName;

/**
 * 一轮追问显式提交的需求改动。字段没出现在追问里时，继续使用原值。
 * 「再加上 XL」新增规格，「尺码改成 XL」替换旧尺码，「取消品牌限制」才清掉品牌。
 */
public record RequirementPatch(Mode mode, ShoppingRequirement values, Set<String> removed,
                               List<String> dimensions, boolean replaceProduct) {
    private static final Pattern ADD = Pattern.compile("^(?:再)?(?:加上|加个|增加|补充|同时要求|还要)");
    private static final Pattern REMOVE = Pattern.compile("(?:取消|去掉|不限|不限制|不要求|不再要求)[\\s]*(?<field>[\\p{IsHan}a-z]{1,16}?)(?:的?限制|(?=[，,、。；;！!]|$))");
    // 接续判断与字段提取必须认可相同的修改动词。冒号和等号只用于解析，避免普通带标点的问句被当成追问。
    static final String ASSIGN_VERB = "(?:改成|改到|换成|改为|换为|设为|设置成|调整为|调整到|设成)";
    private static final Pattern ASSIGN = Pattern.compile("^(?:把|将|再|想)?\\s*(?<field>[\\p{IsHan}a-z]{1,16}?)(?:" + ASSIGN_VERB + "|[:：=])\\s*(?<value>[^，,、。；;！!？?]+)");
    private static final Pattern NEW_MODEL = Pattern.compile("换(?:一|另[一]?)台|换(?:一|另[一]?)件|换另一款|换个型号");
    private static final Pattern PRICE_EDIT = Pattern.compile("(?:把|将)?(预算|预算上限|预算下限|价格)\\s*(?:调整为|调整到|改成|改为|改到|换成|设为|设成)\\s*");

    public enum Mode { ADD, REPLACE }

    /** 导购查询已去掉指代前缀。用上一轮品类帮助独立的 XL、颜色等短句解析成规格。 */
    public static RequirementPatch read(String input, Query previous) {
        String text = RequirementExtractor.specificationWithoutReference(normalized(input)).replaceFirst("[。！!？?]+$", "");
        var remove = REMOVE.matcher(text);
        var removed = new LinkedHashSet<String>();
        while (remove.find()) {
            removed.add(normalizedPropertyName(remove.group("field")));
        }
        // 衣服的「尺寸」常指尺码。只有当前有尺码、没有独立尺寸或长度时才这样解释，
        // 避免把床垫长宽、鱼竿长度和服装尺码全局合并成同一个属性。
        var active = previous.requirement();
        if (removed.contains("尺寸") && active.attributes().stream().anyMatch(item -> "尺码".equals(item.property()))
                && active.attributes().stream().noneMatch(item -> "尺寸".equals(item.property()))
                && active.measurements().stream().noneMatch(item -> item.dimension() == ShoppingRequirement.Dimension.LENGTH)
                && (previous.phrase() == null || previous.phrase().dimensionPatterns().isEmpty())) {
            removed.add("尺码");
        }
        // 去掉取消语句再提取数值，避免「取消 5000 元预算」被当成本轮新预算。
        String updates = remove.replaceAll(" ").strip().replaceFirst("^太贵了?[，,、\\s]*", "");
        updates = PRICE_EDIT.matcher(updates).replaceAll(match -> "预算下限".equals(match.group(1)) ? "不低于" : "预算");
        String category = previous.requirement().category();
        if (category == null && previous.phrase() != null && !previous.phrase().terms().isEmpty()) {
            category = previous.phrase().terms().getFirst().subject();
        }
        var dimensions = new ArrayList<String>();
        String dimensionText = updates.replaceFirst("^(?:(?:把|将)?(?:尺寸|长宽))?\\s*(?:调整为|调整到|改成|改为|换成|换为|再加上|加上|要|给我)\\s*", "");
        String withoutDimensions = SkuDimensions.takeExplicitPairs(dimensionText, dimensions);
        if (!dimensions.isEmpty()) {
            updates = withoutDimensions;
        }
        var assignment = ASSIGN.matcher(updates.replaceFirst("^(?:再)?(?:加上|增加|补充|还要)\\s*", ""));
        ProposedFields proposed = null;
        if (assignment.find()) {
            String field = normalizedPropertyName(assignment.group("field"));
            String value = assignment.group("value").strip();
            // 品牌和用途是商品级条件。其他自定义名字按 SKU 的属性名和值提交，交给事实服务回查。
            proposed = switch (field) {
                case "品牌" -> new ProposedFields(null, value, null, null, null, null, null, null);
                case "型号" -> new ProposedFields(null, null, value, null, null, null, null, null);
                case "用途" -> new ProposedFields(null, null, null, value, null, null, null, null);
                default -> Set.of("预算", "价格", "预算上限", "预算下限", "库存", "有货").contains(field)
                        ? null : new ProposedFields(null, null, null, null, null, field, value, null);
            };
            // 数值规格让标签紧贴数字，复用原提取器的单位判断。例如「内存改成32GB」按「内存32GB」解析。
            if (!RequirementExtractor.measurements(value, field).isEmpty()) {
                updates = field + " " + value + assignment.replaceFirst("").strip();
            }
        }
        if (category != null && RequirementExtractor.knownCategory(updates) == null) {
            // 给孤立的颜色或尺码补商品语境，如「加上红色」可按「红色的口红」提取。
            updates = updates.isBlank() ? category : updates + (updates.endsWith("的") ? "" : "的") + category;
        }
        var values = RequirementExtractor.extract(updates, proposed, null);
        return new RequirementPatch(ADD.matcher(text).find() ? Mode.ADD : Mode.REPLACE, values,
                Set.copyOf(removed), List.copyOf(dimensions), NEW_MODEL.matcher(text).find());
    }

    /** 判断追问有没有可执行的改动。只识别出商品词时，继续请用户说明希望改变什么。 */
    public boolean changesConditions() {
        return !removed.isEmpty() || !dimensions.isEmpty() || replaceProduct || values.hasSkuConstraints()
                || values.brand() != null || values.model() != null || values.purpose() != null
                || !values.preferences().isEmpty() || values.clarification() != null;
    }

    /**
     * 合并条件时按属性名或物理量维度定位旧值。上下预算分别更新，改变上限时保留原下限。
     * 同款接续由已校验的 SKU 引用限制商品。用户明确「换一台」时放开旧型号和商品范围。
     */
    public Query apply(Query old, String sameProductId) {
        var base = old.requirement();
        boolean clearPrice = removed.contains("预算") || removed.contains("价格");
        // 取消预算只放开价格边界。用户仍在比较同一批商品的规格，不能因为最高价变成 null 就只剩默认款。
        // 保留这个展示选择供「按原条件重新找」使用。新导购由提取器另建需求，不会继承上一类商品的展示方式。
        boolean keepSkuVariants = base.keepSkuVariants() || clearPrice
                || removed.contains("预算上限") || removed.contains("预算下限");
        BigDecimal min = clearPrice || removed.contains("预算下限") ? null : first(values.minPrice(), base.minPrice());
        BigDecimal max = clearPrice || removed.contains("预算上限") ? null : first(values.maxPrice(), base.maxPrice());
        // 追加价格条件时取交集，只有明确更改预算才可以放宽原来的边界。
        if (mode == Mode.ADD) {
            min = min == null || base.minPrice() == null ? min : min.max(base.minPrice());
            max = max == null || base.maxPrice() == null ? max : max.min(base.maxPrice());
        }
        // 同款由会话层用实际卡片确定。原提取器没有这个上下文时会给出追问标记，已定位时可以继续。
        String clarification = sameProductId != null && RequirementExtractor.PRODUCT_TARGET_QUESTION.equals(values.clarification())
                ? null : values.clarification();
        if (clarification == null && min != null && max != null && min.compareTo(max) > 0) {
            clarification = "新的预算上限低于原来的预算下限。请告诉我完整的预算区间，或说取消预算下限。";
        }
        var measurements = base.measurements().stream().filter(this::keepMeasurement);
        var attributes = base.attributes().stream().filter(item -> !removed.contains(item.property()))
                .filter(item -> mode == Mode.ADD || values.attributes().stream().noneMatch(update -> update.property().equals(item.property())));
        var updated = new ShoppingRequirement(min, max,
                !removed.contains("库存") && !removed.contains("有货") && (values.inStock() || base.inStock()),
                base.category(), removed.contains("品牌") ? null : first(values.brand(), base.brand()),
                removed.contains("型号") ? null : first(values.model(), replaceProduct ? null : base.model()),
                sameProductId != null ? sameProductId : replaceProduct ? null : base.referencedProductId(),
                Stream.concat(measurements, values.measurements().stream()).distinct().toList(),
                Stream.concat(attributes, values.attributes().stream()).distinct().toList(),
                removed.contains("用途") ? null : first(values.purpose(), base.purpose()), mergePreferences(base),
                base.preferLowerPrice() || values.preferLowerPrice(), clarification, null, keepSkuVariants);
        CatalogSkuPhrase phrase = updatePhrase(old.phrase(), updated);
        return new Query(updated, phrase, old.recallText(),
                clearPrice || removed.contains("预算上限") || values.hasPriceConstraint() ? null : old.cheaperThan(),
                removed.contains("重量") || values.measurements().stream().anyMatch(item -> item.dimension() == ShoppingRequirement.Dimension.WEIGHT)
                        ? null : old.lighterThan());
    }

    /** 长宽作为一组替换，保留已确认的款名和其他附加文字。若首次增加长宽，则建立一个只校验整组尺寸的目录查询。 */
    private CatalogSkuPhrase updatePhrase(CatalogSkuPhrase prior, ShoppingRequirement updated) {
        if (prior == null) {
            if (dimensions.isEmpty()) {
                return null;
            }
            var term = new Term("", "",
                    updated.category() == null ? "" : updated.category());
            return new CatalogSkuPhrase(List.of(term), List.of(), dimensions, updated, false, false);
        }
        boolean clearSize = removed.contains("长宽") || removed.contains("尺寸");
        List<String> pairs = clearSize ? List.of() : dimensions.isEmpty() ? prior.dimensionPatterns()
                : mode == Mode.ADD ? Stream.concat(prior.dimensionPatterns().stream(), dimensions.stream()).distinct().toList() : dimensions;
        // 首轮可能由目录直接确认「2.7米 / 鲫鱼竿」，此时长度只在片段中，结构化 measurements 里没有它。
        // 取消或替换长度时只清空旧片段，保留「鲫鱼竿」作为商品范围。新长度、预算、库存由 updated 在同一 SKU 上复核。
        boolean clearStyle = removed.contains("款式") || removed.contains("款名");
        var terms = prior.terms().stream().map(term -> clearStyle || !keepFragment(term)
                ? new Term("", "", term.subject()) : term).distinct().toList();
        // 多属性问句里的数值也可能位于附加片段。附加片段没有独立商品范围，失效时直接移除。
        var required = prior.requiredAttributes().stream().filter(this::keepFragment).toList();
        return new CatalogSkuPhrase(terms, required, pairs, updated, prior.quoted(), prior.spoken());
    }

    /** 只把完整的数值规格视为可替换条件。含「22cm厚偏硬」的长款名仍按整段匹配，不能误删款名。 */
    private boolean keepFragment(Term term) {
        return !RequirementExtractor.isBareMeasurement(term.fragment())
                || RequirementExtractor.measurements(term.fragment(), null).stream().allMatch(this::keepMeasurement);
    }

    /** 两种存储位置遵守相同的更新规则。仅改预算或追加条件时保留原规格，明确替换时只移除同维度的旧值。 */
    private boolean keepMeasurement(ShoppingRequirement.Measurement item) {
        return !removesMeasurement(item.dimension()) && (mode == Mode.ADD
                || values.measurements().stream().noneMatch(update -> updatesDimension(item, update)));
    }

    private List<String> mergePreferences(ShoppingRequirement base) {
        var active = removed.contains("偏好") ? Stream.<String>empty()
                : base.preferences().stream().filter(term -> !removed.contains(term));
        return Stream.concat(active, values.preferences().stream()).distinct().toList();
    }

    private boolean removesMeasurement(ShoppingRequirement.Dimension dimension) {
        return switch (dimension) {
            case LENGTH -> removed.contains("长度") || removed.contains("尺寸");
            case WEIGHT -> removed.contains("重量");
            case MEMORY -> removed.contains("内存") || removed.contains("运行内存");
            case STORAGE -> removed.contains("硬盘") || removed.contains("存储");
            case CAPACITY -> removed.contains("容量");
        };
    }

    /** 原来只说「16GB」，现在明确改为「32GB 内存」时，旧的无类型容量不应继续卡住内存。 */
    private static boolean updatesDimension(ShoppingRequirement.Measurement old, ShoppingRequirement.Measurement update) {
        return old.dimension() == update.dimension() || old.dimension() == ShoppingRequirement.Dimension.CAPACITY
                && Set.of(ShoppingRequirement.Dimension.MEMORY, ShoppingRequirement.Dimension.STORAGE).contains(update.dimension());
    }

    private static <T> T first(T supplied, T fallback) {
        return supplied == null ? fallback : supplied;
    }
}
