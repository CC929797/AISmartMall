package com.easymall.component.shopping;

import com.easymall.component.shopping.ShoppingRequirement.Attribute;
import com.easymall.component.shopping.ShoppingRequirement.Comparison;
import com.easymall.component.shopping.ShoppingRequirement.Dimension;
import com.easymall.component.shopping.ShoppingRequirement.Measurement;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从本轮用户输入提取结构化的导购需求。预算、库存和数值规格由代码按规则解析。
 * 模型可以补充品牌、型号、用途等语义字段，提取器会用用户原话核对这些值。
 * 同款指代只读取会话历史中的商品引用，后续由导购服务结合当前召回候选和商品状态再次校验。
 */
public final class RequirementExtractor {
    public static final String PRODUCT_TARGET_QUESTION = "你指的是哪款商品？可以告诉我商品名称或型号。";
    // SKU 价格精确到分，严格上下限可以换算成相邻一分的闭区间边界。
    private static final BigDecimal CENT = new BigDecimal("0.01");
    private static final BigDecimal MAX_PRICE = new BigDecimal("99999999.99");
    private static final String NUMBER = "(?:\\d{1,3}(?:,\\d{3})+|\\d{1,8})(?:\\.\\d{1,2})?";
    // 金额支持千分位、两位小数和千、万倍率。尾部限制用于排除紧邻数字的规格单位，例如 32GB 中的 GB。
    private static final String AMOUNT = "(" + NUMBER + ")\\s*([千万]?)\\s*(?:元|块(?:钱)?)?(?![a-z0-9.千万元块克公斤厘毫米])";
    private static final String UPPER = "不超过|不高于|至多|最多|最高|小于|低于|不到";
    private static final String LOWER = "不少于|不低于|至少|最低|大于|高于|超过";
    private static final String BEFORE = UPPER + "|" + LOWER;
    private static final String AFTER = "以内|以下|以上|起步|起";
    private static final Pattern PRICE_RANGE = Pattern.compile("(预算|价格)?\\s*" + AMOUNT + "\\s*(?:到|至|[-~～])\\s*" + AMOUNT);
    private static final Pattern PRICE_PREFIX = Pattern.compile("(?<!不)(" + BEFORE + ")\\s*" + AMOUNT);
    private static final Pattern PRICE_SUFFIX = Pattern.compile(AMOUNT + "\\s*(" + AFTER + ")");
    private static final Pattern BUDGET = Pattern.compile("预算(?:上限|为|是)?\\s*[:：]?\\s*" + AMOUNT);
    private static final Pattern INVALID_NEGATIVE = Pattern.compile("(?:预算(?:为|是)?|价格|" + BEFORE + ")\\s*[:：]?\\s*-\\s*\\d");
    private static final Pattern UNREAD_BUDGET = Pattern.compile("预算(?:上限|为|是)?\\s*[:：]?\\s*[负零一二两三四五六七八九十百千万元]|[零一二两三四五六七八九十百千万]+元\\s*(?:" + AFTER + ")");
    // 提取库存条件和清理检索问句共用这组库存词。「有货」前的断言避免把「没有货」识别成肯定表达。
    private static final String STOCK_TERMS = "(?<!没)有货|现货|在库|库存\\s*(?:大于\\s*0|充足)";
    private static final Pattern STOCK = Pattern.compile(STOCK_TERMS);
    // 清理时连同「当前」「必须」、尾部的「的」或分隔符一起去掉。例如「有货的牛肉」会留下「牛肉」。
    private static final Pattern STOCK_QUALIFIER = Pattern.compile("(?:当前|现在|必须)?\\s*(?:" + STOCK_TERMS + ")\\s*(?:的|[、，,])?");
    // 「现货都行」等表达也会命中库存词，优先尊重用户放宽库存条件的意思。
    private static final Pattern OPTIONAL_STOCK = Pattern.compile("不要求(?:有货|现货)|(?:有货|现货)都行|有货没货都|缺货也(?:行|可以)");
    private static final Pattern SAME_TARGET = Pattern.compile("还是(?:刚才|上[一轮次]|原来)?(?:那款|这款|同款)|(?:刚才|原来|上[一轮次])(?:那款|这款)|同一款");
    private static final Pattern PRICE_CHANGE = Pattern.compile("太贵|便宜点|再便宜|换成|换一|改成");
    private static final Pattern TARGET_REPLY = Pattern.compile("^(?:就叫|叫做|叫|名字是|名称是|型号是|我指的是|说的是)\\s*[:：]?\\s*(.+)$");
    private static final Pattern MODEL_TOKEN = Pattern.compile("(?<![a-z0-9-])(?=[a-z0-9-]*[a-z])(?=[a-z0-9-]*\\d)[a-z][a-z0-9-]{1,27}(?![a-z0-9-])");
    private static final Pattern TECH_PURPOSE = Pattern.compile("(?:适合|用于|用来)?(?:写|开发)\\s*([a-z][a-z+#.]{1,15})|([a-z][a-z+#.]{1,15})\\s*(?:开发|编程|代码)");
    private static final Pattern QUANTITY = Pattern.compile("(?<![a-z0-9.])(\\d{1,7}(?:\\.\\d{1,3})?)\\s*(tb|gb|mb|千克|公斤|kg|克|g|毫米|mm|厘米|cm|米|m)(?![a-z0-9])");
    private static final Pattern DIMENSION_LABEL = Pattern.compile("(?:运行内存|内存|ram|硬盘|存储(?:容量)?|rom|ssd|重量|长度)");
    private static final Pattern BEFORE_QUANTITY = Pattern.compile("(" + BEFORE + ")\\s*$");
    private static final Pattern AFTER_QUANTITY = Pattern.compile("^\\s*(" + AFTER + ")");
    private static final Pattern EXPLICIT_SHOE_SIZE = Pattern.compile("(?:鞋码|尺码)\\s*(?:为|是)?\\s*[:：]?\\s*(\\d{1,3}(?:\\.\\d+)?)\\s*码");
    private static final Pattern SHOE_SIZE_VALUE = Pattern.compile("(\\d{1,3}(?:\\.\\d+)?)\\s*码");
    private static final Pattern SHOPPING_VERB = Pattern.compile("^(?:请)?(?:帮我)?(?:我)?(?:只找|想买|想找|要买|找|买|推荐)");
    private static final Pattern NON_SHOPPING_SUBJECT = Pattern.compile("订单|退款|售后|取消|物流|快递|发票");
    private static final Pattern OPTIONAL_OR_EXCLUDED_COLOR = Pattern.compile("最好|优先|不要|不想要|不需要|除了|排除|或者|或");
    private static final String COLOR = "((?:深|浅)?(?:红|白|黑|蓝|绿|灰|紫|黄|米|棕|橙|粉|银|金)色)";
    private static final List<String> TYPES = List.of("笔记本电脑", "笔记本", "鼠标", "手机", "耳机", "鱼竿", "自行车", "运动鞋");
    private static final List<String> FEATURES = List.of("无线", "静音", "低噪", "轻便", "轻薄", "便携");
    // 对应 product_property_value 的属性名和属性值字段长度。
    private static final int PROPERTY_NAME_LIMIT = 30;
    private static final int PROPERTY_VALUE_LIMIT = 100;

    private RequirementExtractor() {}

    /**
     * 从本轮输入生成购物需求。先解析能由代码确定的条件，再接收有原话依据的语义字段。
     * 遇到矛盾预算、指代不明确或当前无法处理的规格时，返回带追问文案的需求。
     *
     * @param input 本轮用户输入
     * @param proposed 意图模型从本轮补充的字段，模型未返回商品需求时可为空
     * @param referencedProduct 当前轮确认可引用的历史商品 ID，可为空
     * @return 可供商品筛选的需求，或携带需要向用户澄清的内容
     */
    public static ShoppingRequirement extract(String input, ProposedFields proposed, String referencedProduct) {
        // 规格和属性值统一处理用户问题的大小写和空格
        String text = normalized(input);
        // 从用户原话确定库存条件。true 表示后续必须找到库存大于零的 SKU，false 表示库存没有被设为硬条件。
        boolean inStock = STOCK.matcher(text).find() && !OPTIONAL_STOCK.matcher(text).find();
        // 解析价格范围和单边价格
        PriceBounds price = prices(text);
        // 解析数值规格 eg. 32G 15cm 等商品规格
        List<Measurement> measurements = measurements(text, null);
        // 把明确的品类和修饰语分开，例如「静音无线鼠标」提取品类「鼠标」，其余词进入偏好。
        String category = knownCategory(text);
        if (category == null) {
            category = explicit(proposed == null ? null : proposed.category(), text);
            if (category != null && inStock) {
                // 模型可能把「有货的牛肉」整体填进 category。提取出「牛肉」供后续匹配分类或商品标题。
                // 如果模型只填了「有货」，清理后就没有可用的品类，保留空值继续处理其他条件。
                category = withoutStockQualifier(category);
                if (category.isEmpty()) {
                    category = null;
                }
            }
        }
        // 提取型号
        String model = explicit(proposed == null ? null : proposed.model(), text);
        // 模型可能把预算或容量错填为型号。清除这类值，再尝试从原话识别 Dev14 等字母数字型号。
        if (model == null || !measurements(model, null).isEmpty() || model.matches("[0-9.,]+") && !text.contains("型号")) {
            model = null;
            Matcher modelToken = MODEL_TOKEN.matcher(text);
            if (modelToken.find()) {
                model = modelToken.group();
            }
        }
        // 提取用途
        String purpose = explicit(proposed == null ? null : proposed.purpose(), text);
        // 例如「适合写 Java 代码」保留 Java 作为用途关键词，方便和目录里的「Java 开发」匹配。
        Matcher technical = TECH_PURPOSE.matcher(text);
        if (technical.find()) {
            purpose = technical.group(1) == null ? technical.group(2) : technical.group(1);
        }
        // 如果模型把「有货」填成用途，将它清掉。库存已记录在 inStock，真正的用途仍保留给相关性判断。
        if (inStock && isStockQualifier(purpose)) {
            purpose = null;
        }
        // 再次检查是否需要澄清(再次检查预算是否存在)
        String clarification = price.clarification();
        if (clarification == null && refersToSameProduct(text) && referencedProduct == null) {
            clarification = PRODUCT_TARGET_QUESTION;
        }
        Attribute attribute = null;
        boolean incompleteAttribute = false;
        // 「尺码为 41 码」已经明确指明了属性，即使模型漏填也能核对目录里的尺码。
        Matcher shoeSize = EXPLICIT_SHOE_SIZE.matcher(text);
        if ("运动鞋".equals(category) && shoeSize.find()) {
            attribute = new Attribute("尺码", shoeSize.group(1));
        }
        if (proposed != null) {
            String value = explicit(proposed.value(), text, PROPERTY_VALUE_LIMIT);
            // 「三刀头」可由模型归到「刀头数量」。属性名须在后续 SKU 回查中找到实际属性。
            String property = normalizedPropertyName(proposed.property());
            // 如果模型返回「库存状态=有货」，已有 inStock 承接这项要求，实际库存稍后由 ProductFactService 核对。
            // 跳过这类 Attribute 可以避免再去 SKU 的规格表里找一条「库存状态=有货」。
            boolean inventoryAlreadyChecked = inStock && isStockQualifier(value)
                    && List.of("库存", "库存状态", "是否有货", "有货").contains(property);

            if (attribute == null && !inventoryAlreadyChecked && !usesMeasurementRule(property, measurements)) {
                // 如果属性名和属性值都存在且符合长度限制，则创建属性对象
                if (!property.isEmpty() && property.length() <= PROPERTY_NAME_LIMIT && value != null) {
                    attribute = new Attribute(property, normalizedAttributeValue(property, value));
                } else {
                    incompleteAttribute = value != null || explicit(proposed.property(), text) != null;
                }
            }
        }
        // 尝试从用户原话中提取颜色
        if (attribute == null && clarification == null && category != null && !OPTIONAL_OR_EXCLUDED_COLOR.matcher(text).find()) {
            Matcher color = Pattern.compile(COLOR + "\\s*的?\\s*" + Pattern.quote(category)).matcher(text);
            if (color.find()) {
                attribute = new Attribute("颜色", color.group(1));
            }
        }
        if (clarification == null && attribute == null && incompleteAttribute) {
            clarification = "请补充规格名称和具体要求，例如「颜色为银色」。";
        }
        // 模型偶尔会把可解析的条件误报为不支持。保留已从用户原话确认的条件。
        String unsupported = explicit(proposed == null ? null : proposed.unsupportedSpec(), text);
        if (clarification == null && unsupported != null
                && (attribute == null || !normalizedAttributeValue(attribute.property(), unsupported).equals(attribute.value()))
                && !recognizedCondition(unsupported)) {
            clarification = "当前无法按这个规格确认商品。你可以补充型号，或改用商城已有的规格条件。";
        }

        return new ShoppingRequirement(price.min, price.max, inStock, category,
                explicit(proposed == null ? null : proposed.brand(), text), model, referencedProduct,
                measurements, attribute, purpose, preferences(text, proposed),
                text.matches(".*(?:越便宜越好|价格从低到高|优先便宜|更便宜|再便宜).*"), clarification);
    }

    /**
     * 生成向量召回和相关性筛选使用的问句。「帮我找有货的牛肉」会变成「帮我找牛肉」，
     * 已经提取的库存要求仍保存在购物需求里，后续按 MySQL 的 SKU 库存校验。
     *
     * @param question 本轮用于导购的问句，可能已补入会话上下文
     * @param inStock 从原话中识别出的库存硬条件
     * @return 清理后的检索问句。库存没有被设为硬条件或清理后无词可用时，返回原问句
     */
    public static String productSearchQuery(String question, boolean inStock) {
        if (!inStock) {
            return question;
        }
        String searchQuery = withoutStockQualifier(question);
        return searchQuery.isEmpty() ? question : searchQuery;
    }

    /**
     * 删除文本中与库存有关的限定词。品类、问句和模型生成的检索关键词使用同一套清理规则。
     *
     * @param text 需要清理的文本，须为非 null
     * @return 保留其他词语的文本，清理后可能为空字符串
     */
    public static String withoutStockQualifier(String text) {
        return STOCK_QUALIFIER.matcher(text).replaceAll("").strip();
    }

    /**
     * 判断整个字段是否只表达库存要求。「当前有货」会命中，「当前有货的牛肉」仍含商品词。
     *
     * @param text 模型给出的用途或属性值，可为空
     * @return 文本整体符合库存限定词规则时为 true
     */
    private static boolean isStockQualifier(String text) {
        return text != null && STOCK_QUALIFIER.matcher(text).matches();
    }

    /**
     * 意图模型返回的候选语义字段。品牌、型号、用途、偏好和规格值需在原话中找到依据。
     * {@code property} 可以是商城自定义的属性名，最终由商品事实服务按 SKU 核对。
     * {@code unsupportedSpec} 提示可能需要澄清的规格片段。
     * @param category 品类
     * @param brand 品牌
     * @param model 型号
     * @param purpose 用途
     * @param preference 偏好
     * @param property 属性
     * @param value 属性值
     * @param unsupportedSpec 不支持的规格
     */
    public record ProposedFields(String category, String brand, String model, String purpose, String preference,
                                 String property, String value, String unsupportedSpec) {}

    /**
     * 意图格式异常时，仅将含明确选购动作和已知品类的请求降级到只读商品检索。
     */
    public static boolean isExplicitProductSearch(String input) {
        String text = normalized(input);
        return SHOPPING_VERB.matcher(text).find() && !NON_SHOPPING_SUBJECT.matcher(text).find()
                && TYPES.stream().anyMatch(text::contains);
    }

    /**
     * 从商品名中提取已知品类。
     * @param input 输入文本
     * @return 已知品类，或 null
     */
    static String knownCategory(String input) {
        String text = normalized(input);
        return TYPES.stream().filter(text::contains).findFirst().orElse(null);
    }

    /**
     * 判断输入是否明确指代某款商品。
     * @param input 输入文本
     * @return 是否明确指代某款商品
     */
    public static boolean refersToSameProduct(String input) {
        String text = normalized(input);
        return SAME_TARGET.matcher(text).find() && !NON_SHOPPING_SUBJECT.matcher(text).find();
    }

    /**
     * 判断输入是否仅包含数值规格。
     * @param input 输入文本
     * @return 是否仅包含数值规格
     */
    static boolean isBareMeasurement(String input) {
        String text = normalized(input).replaceFirst("^(?:换成|给我|我要|要)\\s*", "")
                .replaceFirst("(?:的规格|的)?[。.!！?？]?\\s*$", "").strip();
        return QUANTITY.matcher(text).matches() && !measurements(text, null).isEmpty();
    }

    /**
     * 判断输入是否包含预算变化。
     * @param input 输入文本
     * @return 是否包含预算变化
     */
    static boolean changesBudget(String input) {
        String text = normalized(input);
        return !NON_SHOPPING_SUBJECT.matcher(text).find() && PRICE_CHANGE.matcher(text).find() && prices(text).max != null;
    }

    /**
     * 在助手追问商品身份之后，识别简短回复中的名称或型号。
     * @param input 输入文本
     * @return 商品名称或型号，或 null
     */
    /** 在助手追问商品身份之后，识别简短回复中的名称或型号。 */
    static String targetReply(String input) {
        String text = normalized(input).replaceFirst("[。！!]+$", "").strip();
        if (text.length() > 80 || NON_SHOPPING_SUBJECT.matcher(text).find()) {
            return null;
        }
        Matcher named = TARGET_REPLY.matcher(text);
        if (named.matches()) {
            return named.group(1).strip();
        }
        return TYPES.contains(text) || MODEL_TOKEN.matcher(text).matches() ? text : null;
    }

    /**
     * 回答商品信息问题。
     * @param target 商品名称或型号
     * @param pendingQuestion 剩余问题
     * @return 回答内容
     */
    static String answerTargetQuestion(String target, String pendingQuestion) {
        String pending = SAME_TARGET.matcher(pendingQuestion).replaceAll("").strip();
        return normalized(pending).startsWith(target) ? pending : target + "，" + pending;
    }

    /**
     * 已识别的数值要求走单位校验。目录也可能把长度录在组合规格里。
     */
    private static boolean usesMeasurementRule(String property, List<Measurement> measurements) {
        Dimension dimension = switch (property) {
            case "长度", "尺寸" -> Dimension.LENGTH;
            case "重量" -> Dimension.WEIGHT;
            case "内存", "运行内存" -> Dimension.MEMORY;
            case "硬盘", "存储", "存储容量" -> Dimension.STORAGE;
            case "容量" -> Dimension.CAPACITY;
            default -> null;
        };
        return dimension != null && measurements.stream().anyMatch(measurement -> measurement.dimension() == dimension);
    }

    /**
     * 合并模型与规则识别出的偏好，去掉重复项及「不要求静音」这类明确取消的偏好。
     */
    private static List<String> preferences(String text, ProposedFields fields) {
        List<String> preferences = new ArrayList<>();
        String proposed = explicit(fields == null ? null : fields.preference(), text);
        if (proposed != null && !recognizedCondition(proposed)) {
            preferences.add(proposed);
        }
        FEATURES.stream().filter(text::contains).forEach(preferences::add);
        return preferences.stream().filter(feature -> !text.matches(".*(?:不用|无需|不要求|不需要)\\s*"
                + Pattern.quote(feature) + ".*")).distinct().toList();
    }

    private static boolean recognizedCondition(String text) {
        PriceBounds price = prices(text);
        return price.min != null || price.max != null || STOCK.matcher(text).find()
                || SAME_TARGET.matcher(text).find() || !measurements(text, null).isEmpty();
    }

    /**
     * 提取显式区间和上下限。只有未识别到边界时，才把「预算 5000」视为最高价。
     */
    private static PriceBounds prices(String text) {
        // 初始化价格范围
        PriceBounds bounds = new PriceBounds();
        // 利用PRICE_RANGE正则匹配价格区间
        Matcher range = PRICE_RANGE.matcher(text);
        // 遍历所有匹配的价格区间
        while (range.find()) {
            // 区间需要有预算关键字或货币相关单位，避免把普通的数字区间当作价格。
            if (range.group(1) != null || range.group().matches(".*[元块千万].*")) {
                bounds.apply(price(range, 2), Comparison.AT_LEAST);
                bounds.apply(price(range, 4), Comparison.AT_MOST);
            }
        }
        // 利用PRICE_PREFIX正则匹配价格前缀(eg. 不超过 5000 元」「高于 3000 元」)的前缀
        Matcher prefix = PRICE_PREFIX.matcher(text);
        // 匹配价格前缀
        while (prefix.find()) {
            bounds.apply(price(prefix, 2), comparison(prefix.group(1)));
        }
        // 利用PRICE_SUFFIX正则匹配价格后缀(eg. 5000 元以内」「3000 元以上」)的后缀
        Matcher suffix = PRICE_SUFFIX.matcher(text);
        // 匹配价格后缀
        while (suffix.find()) {
            bounds.apply(price(suffix, 1), comparison(suffix.group(3)));
        }
        // 如果没有明确的价格区间，则匹配预算，进行预算兜底
        if (bounds.min == null && bounds.max == null) {
            Matcher budget = BUDGET.matcher(text);
            while (budget.find()) {
                bounds.apply(price(budget, 1), Comparison.AT_MOST);
            }
        }
        // 标记价格无效 「预算 -500 元」或「预算五千」等无效价格
        bounds.invalid |= INVALID_NEGATIVE.matcher(text).find()
                || (bounds.min == null && bounds.max == null && UNREAD_BUDGET.matcher(text).find());

        return bounds;
    }

    private static BigDecimal price(Matcher matcher, int group) {
        BigDecimal amount = new BigDecimal(matcher.group(group).replace(",", ""));
        return switch (matcher.group(group + 1)) {
            case "千" -> amount.movePointRight(3);
            case "万" -> amount.movePointRight(4);
            default -> amount;
        };
    }

    /**
     * 累积本轮解析到的全部价格限制，交集为空或数值无效时要求用户确认。
     */
    private static final class PriceBounds {
        private BigDecimal min;
        private BigDecimal max;
        private boolean invalid;

        // 应用价格限制
        void apply(BigDecimal amount, Comparison comparison) {
            invalid |= amount.signum() < 0 || amount.compareTo(MAX_PRICE) > 0;
            // 多个下限取最大值，多个上限取最小值。例如「高于 3000 元」的下限为 3000.01 元。
            switch (comparison) {
                case AT_LEAST, MORE_THAN -> {
                    BigDecimal limit = comparison == Comparison.MORE_THAN ? amount.add(CENT) : amount;
                    min = min == null ? limit : min.max(limit);
                }
                case AT_MOST, LESS_THAN -> {
                    BigDecimal limit = comparison == Comparison.LESS_THAN ? amount.subtract(CENT) : amount;
                    max = max == null ? limit : max.min(limit);
                }
                case EXACT -> throw new IllegalArgumentException("预期存在价格边界");
            }
        }

        String clarification() {
            return invalid || (max != null && max.signum() < 0) || (min != null && min.compareTo(MAX_PRICE) > 0)
                    || (min != null && max != null && min.compareTo(max) > 0)
                    ? "请确认预算范围，例如 5000 元以内，或 3000 至 5000 元。" : null;
        }
    }

    /**
     * 解析用户需求或商品目录中的数字规格。容量统一为 GB，长度统一为毫米，重量统一为克，
     * 例如「2.7 米」与「270 厘米」得到相同数值。商品属性名可直接说明维度，用户原话则结合数字附近的词语判断。
     *
     * @param input 含有数值与单位的用户原话或目录规格值
     * @param property 目录属性名。解析用户原话时传入 {@code null}，从数字附近识别「内存」等标签
     * @return 按输入顺序排列的可识别规格
     */
    public static List<Measurement> measurements(String input, String property) {
        // 解析用户输入的数字规格，统一为 GB、毫米、克
        String text = normalized(input);
        String label = normalized(property);
        // 利用QUANTITY正则匹配数字规格
        Matcher matcher = QUANTITY.matcher(text);
        List<Measurement> result = new ArrayList<>();
        // 查找所有匹配的数字规格
        while (matcher.find()) {
            String unit = matcher.group(2);
            String before = text.substring(Math.max(0, matcher.start() - 12), matcher.start());
            String after = text.substring(matcher.end(), Math.min(text.length(), matcher.end() + 8));
            String adjacentLabel = label.isEmpty() ? measurementLabel(before, after) : label;
            Dimension dimension = dimension(unit, adjacentLabel);
            if (dimension == null) {
                continue;
            }
            // 提取规格的数值
            BigDecimal number = new BigDecimal(matcher.group(1));
            // 根据单位转换为统一的数值
            BigDecimal value = switch (unit) {
                case "tb" -> number.multiply(BigDecimal.valueOf(1024));
                case "mb" -> number.divide(BigDecimal.valueOf(1024));
                case "千克", "公斤", "kg", "米", "m" -> number.movePointRight(3);
                case "厘米", "cm" -> number.movePointRight(1);
                default -> number;
            };
            // 「至少 32 GB」和「32 GB 以上」表达同一个下限。前后均无比较词时按指定数值匹配。
            // 获取前缀和后缀的比较词
            Matcher preceding = BEFORE_QUANTITY.matcher(before);
            Matcher following = AFTER_QUANTITY.matcher(after);
            // 确定比较关系
            Comparison comparison = preceding.find() ? comparison(preceding.group(1))
                    : following.find() ? comparison(following.group(1)) : Comparison.EXACT;
            // 添加解析到的单位、数值、比较关系
            result.add(new Measurement(dimension, value, comparison));
        }

        return result;
    }

    private static String measurementLabel(String before, String after) {
        Matcher labelAfter = DIMENSION_LABEL.matcher(after.stripLeading());
        if (labelAfter.lookingAt()) {
            return labelAfter.group();
        }
        Matcher labelBefore = DIMENSION_LABEL.matcher(before.replaceFirst("(?:\\s|[:：为]|" + BEFORE + ")+$", ""));
        while (labelBefore.find()) {
            if (labelBefore.end() == labelBefore.regionEnd()) {
                return labelBefore.group();
            }
        }
        return "";
    }

    /** 单位 g 可能是克或口语中的 GB，只有明确的属性标签能决定它的含义。 */
    private static Dimension dimension(String unit, String label) {
        return switch (unit) {
            case "gb", "tb", "mb" -> capacityDimension(label);
            case "g" -> label.matches(".*(?:内存|ram|硬盘|存储|rom|ssd|容量).*") ? capacityDimension(label)
                    : label.contains("重量") ? Dimension.WEIGHT : null;
            case "kg", "克", "千克", "公斤" -> Dimension.WEIGHT;
            default -> Dimension.LENGTH;
        };
    }

    private static Dimension capacityDimension(String label) {
        if (label.matches(".*(?:内存|ram).*")) {
            return Dimension.MEMORY;
        }
        return label.matches(".*(?:硬盘|存储|rom|ssd).*") ? Dimension.STORAGE : Dimension.CAPACITY;
    }

    private static Comparison comparison(String marker) {
        return switch (marker) {
            case "不少于", "不低于", "至少", "最低", "以上", "起步", "起" -> Comparison.AT_LEAST;
            case "大于", "高于", "超过" -> Comparison.MORE_THAN;
            case "小于", "低于", "不到" -> Comparison.LESS_THAN;
            default -> Comparison.AT_MOST;
        };
    }

    /**
     * 统一全角字符、首尾空白和英文大小写，用于原话核对和商品属性比较。
     */
    public static String normalized(String text) {
        return text == null ? "" : Normalizer.normalize(text, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
    }

    /**
     * 将常见的颜色和鞋码叫法映射到商城属性名。
     */
    public static String normalizedPropertyName(String text) {
        String name = normalized(text);
        return switch (name) {
            case "颜色分类" -> "颜色";
            case "鞋码" -> "尺码";
            default -> name;
        };
    }

    /** 统一尺码的目录写法，例如「41 码」与「41」使用同一个值。 */
    public static String normalizedAttributeValue(String property, String text) {
        String value = normalized(text);
        if ("尺码".equals(property)) {
            Matcher matcher = SHOE_SIZE_VALUE.matcher(value);
            if (matcher.matches()) {
                return matcher.group(1);
            }
        }
        return value;
    }

    /**
     * 仅接收能在规范化后的本轮原话中找到的简短片段，防止模型补入用户未提出的限制。
     */
    private static String explicit(String fragment, String input) {
        return explicit(fragment, input, 64);
    }

    private static String explicit(String fragment, String input, int limit) {
        String value = normalized(fragment);
        return !value.isEmpty() && value.length() <= limit && input.contains(value) ? value : null;
    }
}
