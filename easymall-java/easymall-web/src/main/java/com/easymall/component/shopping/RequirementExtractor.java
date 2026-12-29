package com.easymall.component.shopping;

import com.easymall.component.shopping.ShoppingRequirement.Attribute;
import com.easymall.component.shopping.ShoppingRequirement.Comparison;
import com.easymall.component.shopping.ShoppingRequirement.Dimension;
import com.easymall.component.shopping.ShoppingRequirement.Measurement;
import com.easymall.entity.query.ShoppingSkuPhraseQuery;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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
    // 连同预算后紧跟的「的」一起识别，清理「20 块钱以下的鱼竿」时可以直接留下商品词。
    private static final Pattern PRICE_SUFFIX = Pattern.compile(AMOUNT + "\\s*(" + AFTER + ")(?:\\s*的)?");
    private static final Pattern BUDGET = Pattern.compile("预算(?:上限|为|是)?\\s*[:：]?\\s*" + AMOUNT);
    private static final Pattern INVALID_NEGATIVE = Pattern.compile("(?:预算(?:为|是)?|价格|" + BEFORE + ")\\s*[:：]?\\s*-\\s*\\d");
    private static final Pattern UNREAD_BUDGET = Pattern.compile("预算(?:上限|为|是)?\\s*[:：]?\\s*[负零一二两三四五六七八九十百千万元]|[零一二两三四五六七八九十百千万]+元\\s*(?:" + AFTER + ")");
    // 提取库存条件和清理检索问句共用这组库存词。「有货」前的断言避免把「没有货」识别成肯定表达。
    private static final String STOCK_TERMS = "(?<!没)(?:有货|有库存)|现货|在库|库存\\s*(?:大于\\s*0|充足)";
    private static final Pattern STOCK = Pattern.compile(STOCK_TERMS);
    // 清理时连同「当前」「必须」、尾部的「的」或分隔符一起去掉。例如「有货的牛肉」会留下「牛肉」。
    private static final Pattern STOCK_QUALIFIER = Pattern.compile("(?:当前|现在|必须)?\\s*(?:" + STOCK_TERMS + ")\\s*(?:的|[、，,])?");
    // 「现货都行」等表达也会命中库存词，优先尊重用户放宽库存条件的意思。
    private static final Pattern OPTIONAL_STOCK = Pattern.compile("(?:不要求|不必|无需)(?:有货|有库存|现货)|(?:有货|有库存|现货)都行|有货没货都|有无库存都|(?:没有库存|缺货)也(?:行|可以)");
    private static final Pattern SAME_TARGET = Pattern.compile("还是(?:刚才|上[一轮次]|原来)?(?:那款|这款|同款)|(?:刚才|原来|上[一轮次])(?:那款|这款)|同一款");
    private static final String PRICE_REACTION = "太贵了?|(?:再)?便宜(?:一点|点)|再便宜";
    private static final String CHANGE_ACTION = "想换成|换成|换一[台件条支款个套双]?|改成";
    private static final Pattern PRICE_CHANGE = Pattern.compile(PRICE_REACTION + "|" + CHANGE_ACTION);
    // 调整预算时，品类可能已拼在句首，例如「鱼竿，太贵了我想要25元以下的」。只清理句首或分句开头的议价措辞。
    private static final Pattern BUDGET_CHANGE_WORDING = Pattern.compile("(?:^|(?<=[，,、。！？!?]))\\s*(?:"
            + "(?:" + PRICE_REACTION + ")\\s*[，,、]?\\s*(?:我?(?:想要|想找|想买|" + CHANGE_ACTION + "))?"
            + "|我?(?:" + CHANGE_ACTION + "))");
    private static final Pattern TARGET_REPLY = Pattern.compile("^(?:就叫|叫做|叫|名字是|名称是|型号是|我指的是|说的是)\\s*[:：]?\\s*(.+)$");
    private static final Pattern MODEL_TOKEN = Pattern.compile("(?<![a-z0-9-])(?=[a-z0-9-]*[a-z])(?=[a-z0-9-]*\\d)[a-z][a-z0-9-]{1,27}(?![a-z0-9-])");
    private static final Pattern TECH_PURPOSE = Pattern.compile("(?:适合|用于|用来)?(?:写|开发)\\s*([a-z][a-z+#.]{1,15})|([a-z][a-z+#.]{1,15})\\s*(?:开发|编程|代码)");
    private static final Pattern QUANTITY = Pattern.compile("(?<![a-z0-9.])(\\d{1,7}(?:\\.\\d{1,3})?)\\s*(tb|gb|mb|千克|公斤|kg|克|g|毫米|mm|厘米|cm|米|m)(?![a-z0-9])");
    private static final Pattern DIMENSION_LABEL = Pattern.compile("(?:运行内存|内存|ram|硬盘|存储(?:容量)?|rom|ssd|重量|长度)");
    // 只接受完整的规格追问。不能让「明星同款耳机」「这款16GB内存条适合哪台电脑」绑定上次的商品。
    private static final Pattern SAME_SPEC = Pattern.compile("^(?:就)?(?:这款|同款)[\\s,、]*(?:有|换成|改成)?\\s*"
            + "(?<spec>" + QUANTITY.pattern() + "\\s*" + DIMENSION_LABEL.pattern() + "?)(?:的)?(?:吗)?[。!?]*$");
    private static final Pattern BEFORE_QUANTITY = Pattern.compile("(" + BEFORE + ")\\s*$");
    private static final Pattern AFTER_QUANTITY = Pattern.compile("^\\s*(" + AFTER + ")");
    private static final Pattern EXPLICIT_SHOE_SIZE = Pattern.compile("(?:鞋码|尺码)\\s*(?:为|是)?\\s*[:：]?\\s*(\\d{1,3}(?:\\.\\d+)?)\\s*码");
    // 字母尺码支持 S、M、L、XL，也支持 XXL、2XL 等加大码写法。
    private static final String LETTER_SIZE = "(?:x{0,3}s|m|l|[2-9]xl|x{1,8}l)";
    // 前后边界排除英文字母、数字和连字符，避免从 2XL、XXL 或其他型号中截取出 XL。
    private static final String LETTER_SIZE_TOKEN = "(?<![a-z0-9-])(" + LETTER_SIZE + ")(?![a-z0-9-])";
    private static final String SIZE_LABEL = "(?:服装|衣服)?(?:尺码|码数)\\s*(?:为|是)?\\s*[:：]?\\s*";
    // 品类尚不明确时，需要有「尺码 XL」或「XL 码」这样的提示，才能把字母当成尺码。
    private static final Pattern EXPLICIT_LETTER_SIZE = Pattern.compile(SIZE_LABEL + LETTER_SIZE_TOKEN + "|" + LETTER_SIZE_TOKEN + "\\s*码");
    // 已识别为服装时，可以直接读出「XL 的毛衣」中的 XL。清理检索词时也用此规则去掉跟随的「码」和「的」。
    private static final Pattern CLOTHING_LETTER_SIZE = Pattern.compile("(?:" + SIZE_LABEL + ")?" + LETTER_SIZE_TOKEN + "\\s*码?\\s*的?", Pattern.CASE_INSENSITIVE);
    // 用于统一一个完整的尺码属性值，例如目录里的「41」与用户说的「41 码」。
    private static final Pattern SIZE_VALUE = Pattern.compile("(\\d{1,3}(?:\\.\\d+)?|" + LETTER_SIZE + ")\\s*码?");
    // 「我想要女装」和「帮我找一下女装」都应只留下「女装」，再交给商城按完整分类名查询。
    private static final Pattern SHOPPING_VERB = Pattern.compile("^(?:请)?(?:帮我)?(?:我)?(?:只找|想买|想找|想要|要买|要|找|买|推荐)(?:\\s*一下)?");
    private static final Pattern NON_SHOPPING_SUBJECT = Pattern.compile("订单|退款|售后|取消|物流|快递|发票");
    private static final Pattern OPTIONAL_OR_EXCLUDED_COLOR = Pattern.compile("最好|优先|不要|不想要|不需要|除了|排除|或者|或");
    // 只将短的款名、色号文字作为目录片段。数字、字母尺码、容量等仍交给原有的精确规则。
    private static final String CATALOG_VALUE = "(?:(?![零一二两三四五六七八九十百千万])\\p{IsHan}){3,24}";
    private static final String CATALOG_SUBJECT = "(?<subject>\\p{IsHan}{2,16})";
    private static final Pattern LABELED_CATALOG_VALUE = Pattern.compile("^(?<property>\\p{IsHan}{2,30}?)(?:为|是|[:=])\\s*"
            + "(?<value>" + CATALOG_VALUE + "?)(?:的" + CATALOG_SUBJECT + ")?$");
    private static final Pattern STYLE_CATALOG_VALUE = Pattern.compile("^(?<value>\\p{IsHan}{2,15}?款)(?:的?" + CATALOG_SUBJECT + ")?$");
    private static final Pattern DESCRIPTIVE_CATALOG_VALUE = Pattern.compile("^(?<value>" + CATALOG_VALUE + "?)的" + CATALOG_SUBJECT + "$");
    private static final Pattern BARE_CATALOG_VALUE = Pattern.compile(CATALOG_VALUE);
    private static final Pattern PURPOSE_CUE = Pattern.compile("适合|用于|用来|作为|专用|能不能|有没有|怎么样|是什么|为什么");
    private static final String COLOR = "((?:深|浅)?(?:红|白|黑|蓝|绿|灰|紫|黄|米|棕|橙|粉|银|金)色)";
    private static final Pattern BASIC_COLOR = Pattern.compile(COLOR);
    private static final Pattern LEADING_SPOKEN_COLOR = Pattern.compile("^" + COLOR + "(?:\\s*的)?\\s*(?=.{2})");
    // 这些词用于识别服装语境。「毛衣」等具体品类排在「衣服」等宽泛词前，分类 ID 稍后从商城目录查询。
    private static final List<String> CLOTHING_TYPES = List.of("服装鞋帽", "毛衣", "针织衫", "卫衣", "衬衫", "上衣", "外套", "裤子", "裙子", "女装", "男装", "童装", "衣服", "服装");
    private static final List<String> TYPES = List.of("笔记本电脑", "笔记本", "鼠标", "手机", "耳机", "鱼竿", "自行车", "运动鞋");
    // 「钓鱼的竿」「溪钓的竿」和目录常见标题「鱼竿」指向同一品类。用途仍保留在检索正文中。
    private static final Pattern FISHING_ROD = Pattern.compile("(?:钓鱼|钓鱼用|垂钓|溪钓)\\s*的?\\s*竿");
    private static final List<String> FEATURES = List.of("无线", "静音", "低噪", "轻便", "轻薄", "便携",
            "出差", "剪视频", "视频剪辑", "独显", "独立显卡");
    // 对应 product_property_value 的属性名和属性值字段长度。
    private static final int PROPERTY_NAME_LIMIT = 30;
    private static final int PROPERTY_VALUE_LIMIT = 100;
    // 商品词可以是品类或一段标题。上限用于限定尝试的分界数，属性片段按目录字段长度处理。
    private static final int CATALOG_TITLE_TERM_LIMIT = 100;
    private static final Pattern CATALOG_QUOTE = Pattern.compile("[【「“\"]");
    // 顿号、逗号和「和」「还要」可连接多个规格。「深灰色带静音弹簧」也可由颜色末尾和「带」确定分界。
    // 加号保留为规格原文的一部分，例如「布袋弹簧+3E棕」。
    private static final Pattern SPOKEN_SKU_SEPARATOR = Pattern.compile(
            "\\s*(?:[、,，。；;]+|并且|而且|以及|同时要|还要|又要|还(?=带|配有|配备)|和|且|(?<=[色码])(?=带|配有|配备|采用))\\s*");
    private static final Pattern SPOKEN_SKU_PREFIX = Pattern.compile("^(?:既要|要带|带有|配有|配备|采用|带|要)\\s*(?=.{2})");
    private static final Pattern PRODUCT_COUNTER = Pattern.compile("^(?:一|1)\\s*[张件条个台双套支把只款]\\s*(?=.{2})");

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
        // 预算已由代码记录。模型字段仍须有原话依据，但不能再拿预算片段充当型号、用途或 SKU 规格值。
        String semanticText = price.hasBounds() ? withoutBudgetWording(text) : text;
        // 解析数值规格 eg. 32G 15cm 等商品规格
        List<Measurement> measurements = measurements(text, null);
        // 把明确的品类和修饰语分开，例如「静音无线鼠标」提取品类「鼠标」，其余词进入偏好。
        String category = knownCategory(text);
        if (category == null) {
            category = explicit(proposed == null ? null : proposed.category(), semanticText);
            if (category != null && inStock) {
                // 模型可能把「有货的牛肉」整体填进 category。提取出「牛肉」供后续匹配分类或商品标题。
                // 如果模型只填了「有货」，清理后就没有可用的品类，保留空值继续处理其他条件。
                category = withoutStockQualifier(category);
                if (category.isEmpty()) {
                    category = null;
                }
            }
        }
        // 先从原话提取尺码。即使模型只返回了「颜色=绿色」，也能保留用户另行指定的 XL。
        String size = requestedSize(text, category);
        // 提取型号
        String model = explicit(proposed == null ? null : proposed.model(), semanticText);
        // 如果尺码为null，则将modelSize设为空字符串，反之则将model设为空字符串
        String modelSize = size == null ? "" : normalizedAttributeValue("尺码", model);
        // 模型可能把预算、容量或 XL 等尺码填成型号。排除这些值后再识别 Dev14 等真实型号。
        if (model == null || !measurements(model, null).isEmpty() || model.matches("[0-9.,]+") && !text.contains("型号")
                || size != null && (size.equals(modelSize) || modelSize.matches(LETTER_SIZE))) {
            model = null;
            Matcher modelToken = MODEL_TOKEN.matcher(text);
            if (modelToken.find()) {
                model = modelToken.group();
            }
        }
        // 提取用途
        String purpose = explicit(proposed == null ? null : proposed.purpose(), semanticText);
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
        // 按规范化后的属性名去重。「尺码=XL」和「颜色=绿色」分别占一项。
        // 原话解析出的尺码先入表，后续模型字段只补充尚未收集的属性。
        Map<String, Attribute> attributes = new LinkedHashMap<>();
        boolean incompleteAttribute = false;
        if (size != null) {
            attributes.put("尺码", new Attribute("尺码", size));
        }
        if (proposed != null) {
            String value = explicit(proposed.value(), semanticText, PROPERTY_VALUE_LIMIT);
            // 「三刀头」可由模型归到「刀头数量」。属性名须在后续 SKU 回查中找到实际属性。
            String property = normalizedPropertyName(proposed.property());
            // 已识别出尺码且模型属性值也符合尺码写法时，将「尺寸=XL 码」归为「尺码」。
            // 这样能复用已按原话保存的尺码。像「尺寸=270 厘米」仍按长度规则处理。
            if (size != null && List.of("尺寸", "大小", "规格").contains(property) && SIZE_VALUE.matcher(normalized(value)).matches()) {
                property = "尺码";
            }
            // 如果模型返回「库存状态=有货」，已有 inStock 承接这项要求，实际库存稍后由 ProductFactService 核对。
            // 跳过这类 Attribute 可以避免再去 SKU 的规格表里找一条「库存状态=有货」。
            boolean inventoryAlreadyChecked = inStock && isStockQualifier(value)
                    && List.of("库存", "库存状态", "是否有货", "有货").contains(property);
            // 价格是 SKU 自身的字段，「价格=25元以下」无需再去商品规格表里找一条同名属性。
            boolean priceAlreadyChecked = price.hasBounds() && List.of("价格", "价位", "预算", "价格区间", "预算上限").contains(property);
            // 跳过价格、库存和已用测量规则表达的重复条件，其余属性仍按 SKU 的实际属性值核对。
            if (!attributes.containsKey(property) && !inventoryAlreadyChecked && !priceAlreadyChecked
                    && !usesMeasurementRule(property, measurements)) {
                // 如果属性名和属性值都存在且符合长度限制，则创建属性对象
                if (!property.isEmpty() && property.length() <= PROPERTY_NAME_LIMIT && value != null) {
                    // 自然语言里单独说出的色号或款名可能只是目录长标签的一部分。普通颜色和其他结构化规格仍等值校验。
                    boolean fragment = List.of("颜色", "色号", "款式").contains(property)
                            && BARE_CATALOG_VALUE.matcher(value).matches() && !BASIC_COLOR.matcher(value).matches();
                    attributes.put(property, new Attribute(property, normalizedAttributeValue(property, value), fragment));
                } else {
                    incompleteAttribute = value != null || explicit(proposed.property(), semanticText) != null;
                }
            }
        }
        // 普通品类缺少属性时，尝试从紧邻品类的颜色词补出颜色。服装允许颜色和品类之间还有尺码等词。
        // 对「绿色的 XL 码的衣服」，即使已提取 XL，也继续检查有无颜色条件。有明确的颜色属性时沿用该属性。
        boolean clothing = category != null && CLOTHING_TYPES.contains(category);
        // 如果没有属性且是普通品类或服装，则尝试从原话中提取颜色
        boolean needsColor = attributes.isEmpty() || clothing && attributes.keySet().stream().noneMatch(property -> property.contains("颜色"));
        if (needsColor && clarification == null && category != null && !OPTIONAL_OR_EXCLUDED_COLOR.matcher(text).find()) {
            String colorPattern = clothing ? COLOR : COLOR + "\\s*的?\\s*" + Pattern.quote(category);
            Matcher color = Pattern.compile(colorPattern).matcher(text);
            if (color.find()) {
                attributes.put("颜色", new Attribute("颜色", color.group(1)));
            }
        }
        if (clarification == null && attributes.isEmpty() && incompleteAttribute) {
            clarification = "请补充规格名称和具体要求，例如「颜色为银色」。";
        }
        // 模型可能把 XL 码误报为不支持。如果该值经过规范化已匹配任一属性，继续按已识别的条件查询。
        String unsupported = explicit(proposed == null ? null : proposed.unsupportedSpec(), semanticText);
        if (clarification == null && unsupported != null
                && attributes.values().stream().noneMatch(attribute -> normalizedAttributeValue(attribute.property(), unsupported).equals(attribute.value()))
                && !recognizedCondition(unsupported)) {
            clarification = "当前无法按这个规格确认商品。你可以补充型号，或改用商城已有的规格条件。";
        }

        return new ShoppingRequirement(price.min, price.max, inStock, category,
                explicit(proposed == null ? null : proposed.brand(), semanticText), model, referencedProduct,
                measurements, List.copyOf(attributes.values()), purpose, preferences(semanticText, proposed),
                text.matches(".*(?:越便宜越好|价格从低到高|优先便宜|更便宜|再便宜).*"), clarification);
    }

    /**
     * 生成向量召回和相关性筛选使用的问句。「帮我找有货的牛肉」会变成「帮我找牛肉」，
     * 服装问句中的字母尺码也可清理。已提取的库存和尺码保留在购物需求里，由 MySQL 的 SKU 数据校验。
     *
     * @param question 本轮用于导购的问句，可能已补入会话上下文
     * @param requirement 从原话提取的硬条件
     * @return 清理后的检索问句。清理后无词可用时，返回原问句
     */
    public static String productSearchQuery(String question, ShoppingRequirement requirement) {
        String searchQuery = requirement.inStock() ? withoutStockQualifier(question) : question;
        // 确认购物需求里已保存字母尺码后，才从召回文本中删去这段词。
        // 「绿色的 XL 码的衣服」会用「绿色的 衣服」召回，原来的 XL 仍交给事实服务检查。
        if (requirement.category() != null && CLOTHING_TYPES.contains(requirement.category())
                && requirement.attributes().stream().anyMatch(attribute -> "尺码".equals(attribute.property()) && attribute.value().matches(LETTER_SIZE))) {
            searchQuery = CLOTHING_LETTER_SIZE.matcher(searchQuery).replaceAll("").strip();
        }
        return searchQuery.isEmpty() ? question : searchQuery;
    }

    /**
     * 为召回保留原话中的商品描述和用途，去掉已经解析为硬条件的预算和库存表达。
     * 例如「帮我找 35 元以内有货的鲫鱼竿」仍保留更具体的「鲫鱼竿」，供两路召回使用。
     */
    public static String retrievalText(String question, ShoppingRequirement requirement) {
        String text = normalized(productSearchQuery(question, requirement));
        if (requirement.hasPriceConstraint()) {
            text = withoutBudgetWording(text);
        }
        return SHOPPING_VERB.matcher(text.strip()).replaceFirst("").replaceAll("[\\s，,、。！？!?]+", " ").strip();
    }

    /** 只在已经提取到预算时清理相应表达，保留具体商品、型号和未被预算覆盖的规格词。 */
    private static String withoutBudgetWording(String text) {
        text = BUDGET_CHANGE_WORDING.matcher(text).replaceAll(" ");
        // 区间须符合预算解析规则，避免误删商品型号中用连字符连接的数字。
        text = PRICE_RANGE.matcher(text).replaceAll(match -> match.group(1) != null || match.group().matches(".*[元块千万].*")
                ? " " : Matcher.quoteReplacement(match.group()));
        text = PRICE_PREFIX.matcher(text).replaceAll(" ");
        text = PRICE_SUFFIX.matcher(text).replaceAll(" ");
        return BUDGET.matcher(text).replaceAll(" ");
    }

    /**
     * 从规范化后的问句识别尺码。运动鞋继续支持「尺码为 41 码」的数字写法。
     * 服装语境允许「XL 毛衣」或「XL 的毛衣」等省略写法，其他品类要求有明确的尺码提示。
     *
     * @param text 已统一大小写和全半角的用户问句
     * @param category 当前提取出的品类，未识别时可为空
     * @return 供 SKU 校验使用的尺码值，规则未命中时返回 null
     */
    private static String requestedSize(String text, String category) {
        Matcher shoeSize = EXPLICIT_SHOE_SIZE.matcher(text);
        if ("运动鞋".equals(category) && shoeSize.find()) {
            return shoeSize.group(1);
        }
        Pattern sizePattern = category != null && CLOTHING_TYPES.contains(category) ? CLOTHING_LETTER_SIZE : EXPLICIT_LETTER_SIZE;
        Matcher size = sizePattern.matcher(text);
        if (!size.find()) {
            return null;
        }
        // 明确尺码规则有两种写法。「尺码 XL」取第一个分组，「XL 码」取第二个分组。
        return normalizedAttributeValue("尺码", size.group(1) == null ? size.group(2) : size.group(1));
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
                && knownCategory(text) != null;
    }

    /**
     * 取出明确选购动作之后的完整文本，供商城分类做等值查询。「找女装」和「我想要女装」都得到「女装」。
     * 识别到预算、库存或数值规格等要求时，继续走普通导购。
     */
    public static String catalogBrowseName(String input) {
        String text = normalized(input).replaceFirst("[。.!！?？]+$", "").strip();
        Matcher action = SHOPPING_VERB.matcher(text);
        if (NON_SHOPPING_SUBJECT.matcher(text).find() || !action.find()) {
            return null;
        }
        String name = text.substring(action.end()).strip();
        return name.isEmpty() || recognizedCondition(name) ? null : name;
    }

    /**
     * 根据明确的问法提取可以直接查询目录的规格条件。例如「颜色分类为冷杉红栗的口红」已给出属性名、值和商品词。
     * 「红茶冻的口红」没有给出属性名，只有找到实际绑定该片段的 SKU 时才采用这次推断。
     * {@link #catalogSkuPhrase(String)} 另负责「红茶冻口红」这类需要由目录数据验证分界的问法。
     *
     * @param input 本轮用于导购的原话
     * @return 可交给目录核对的规格请求，当前规则无法确定时返回 null
     */
    public static CatalogSkuRequest catalogSkuRequest(String input) {
        String text = normalized(input).replaceFirst("[。.!！?？]+$", "").strip();
        boolean hasAction = SHOPPING_VERB.matcher(text).find();
        if ((!hasAction && !STYLE_CATALOG_VALUE.matcher(text).matches())
                || NON_SHOPPING_SUBJECT.matcher(text).find() || OPTIONAL_OR_EXCLUDED_COLOR.matcher(text).find()
                || PURPOSE_CUE.matcher(text).find()) {
            return null;
        }
        // 复用预算、库存和尺码提取规则。含有型号、数值规格或偏好时，保留给后续更完整的查询路径处理。
        ShoppingRequirement base = extract(text, null, null);
        if (base.clarification() != null || !base.measurements().isEmpty() || base.model() != null || !base.preferences().isEmpty()) {
            return null;
        }
        String phrase = retrievalText(text, base);
        if (!base.attributes().isEmpty()) {
            // 「我要 XL 码的女装」清理尺码后只剩完整分类名。保留原尺码用于同一条 SKU 的等值核对。
            return phrase.equals(base.category()) ? new CatalogSkuRequest(base, false) : null;
        }
        Matcher labeled = LABELED_CATALOG_VALUE.matcher(phrase);
        if (labeled.matches()) {
            // 用户明确说了属性名，后续只在该属性及其等效名称下查值。
            String property = normalizedPropertyName(labeled.group("property"));
            return new CatalogSkuRequest(base.withCatalogAttribute(labeled.group("subject"),
                    new Attribute(property, normalizedAttributeValue(property, labeled.group("value")), !"尺码".equals(property))), true);
        }
        Matcher style = STYLE_CATALOG_VALUE.matcher(phrase);
        if (style.matches() && !phrase.equals(base.category())) {
            return new CatalogSkuRequest(base.withCatalogAttribute(style.group("subject"),
                    new Attribute("", style.group("value"), true)), true);
        }
        Matcher descriptive = DESCRIPTIVE_CATALOG_VALUE.matcher(phrase);
        if (descriptive.matches()) {
            return new CatalogSkuRequest(base.withCatalogAttribute(descriptive.group("subject"),
                    new Attribute("", descriptive.group("value"), true)), false);
        }
        if (base.category() == null && BARE_CATALOG_VALUE.matcher(phrase).matches()) {
            return new CatalogSkuRequest(base.withCatalogAttribute(null, new Attribute("", phrase, true)), false);
        }
        return null;
    }

    /**
     * 规则从原话中提取出的目录规格请求。
     *
     * @param requirement 商品词、要查的属性值以及预算和库存等约束
     * @param explicit 用户是否明确给了款名或属性。为 true 时，目录没有合格规格也可以直接回空卡片
     */
    public record CatalogSkuRequest(ShoppingRequirement requirement, boolean explicit) {}

    /**
     * 把原话拆成商品词、文本规格、整组尺寸、预算与库存条件，交给商城目录核对。
     * 「120×190cm尊享款床垫」先取出整组尺寸，再用目录确认「尊享款 / 床垫」这个分界。
     * 并列的多个规格，例如「深灰色、带静音弹簧」，会成为同一条 SKU 必须同时满足的条件。
     *
     * @param input 用户原话，可带选购动作、引号及额外预算或库存条件
     * @return 可提交给目录的候选分界和条件，无法构造有效候选时返回 null
     */
    public static CatalogSkuPhrase catalogSkuPhrase(String input) {
        // 统一英文大小写和全半角，再去掉「我想要」等开头的选购动作，保留中间的规格符号。
        String text = normalized(input).replaceFirst("[。.!！?？]+$", "").strip();
        String body = SHOPPING_VERB.matcher(text).replaceFirst("").strip();
        if (body.isEmpty()) {
            return null;
        }
        var quotedValues = new ArrayList<String>();
        // 先取出引号里的每条规格，再从剩余文字解析尺寸、预算和库存。长标签内的「22cm」仍是该标签的文字。
        String outside = takeCatalogQuotedValues(body, quotedValues);
        if (NON_SHOPPING_SUBJECT.matcher(outside).find() || OPTIONAL_OR_EXCLUDED_COLOR.matcher(outside).find()) {
            return null;
        }
        var dimensionPatterns = new ArrayList<String>();
        var fragments = new ArrayList<String>();
        for (String quoted : quotedValues) {
            // 「【120×190cm】」整段符合长宽写法，进入尺寸条件。「【22cm厚偏硬】」保留整段文字，按 SKU 属性片段核对。
            String dimensionPattern = SkuDimensions.wholeValuePattern(quoted);
            if (dimensionPattern == null) {
                fragments.add(quoted);
            } else {
                dimensionPatterns.add(dimensionPattern);
            }
        }
        // 再识别引号外的长宽。例如「120×190cm【尊享款】床垫」的尺寸来自外部，款式仍使用括号里的原文。
        outside = SkuDimensions.takeExplicitPairs(outside, dimensionPatterns);
        PriceBounds price = prices(outside);
        if (price.clarification() != null) {
            return null;
        }
        boolean inStock = STOCK.matcher(outside).find() && !OPTIONAL_STOCK.matcher(outside).find();
        // 已识别的硬条件保存在 constraints 中，去掉它们留下的逗号和空格，免得把「床垫，」拿去和标题比较。
        String phrase = price.hasBounds() ? withoutBudgetWording(outside) : outside;
        if (inStock) {
            // 清理「还要有货」一类写法时连同「还要」一起取走，避免把它留在商品标题条件里。
            phrase = withoutStockQualifier(phrase.replaceAll("(?:还要|并且要|而且要|需要|还有|还|要)\\s*(?=(?:" + STOCK_TERMS + "))", ""));
        }
        phrase = phrase.replaceFirst("[\\s、,，。!?]+$", "").strip();
        ShoppingRequirement constraints = new ShoppingRequirement(price.min, price.max, inStock, null, null, null,
                null, List.of(), List.of(), null, List.of(),
                outside.matches(".*(?:越便宜越好|价格从低到高|优先便宜|更便宜|再便宜).*"), null);
        var terms = new LinkedHashSet<ShoppingSkuPhraseQuery.Term>();
        var requiredAttributes = new ArrayList<ShoppingSkuPhraseQuery.Term>();
        boolean quoted = !quotedValues.isEmpty();
        if (quoted) {
            // 第一条文本规格供 SQL 排序，后续引号都是同一条 SKU 必须满足的条件。
            String subject = catalogSubject(phrase.replaceFirst("^(?:(?:的|和|且|以及)[\\s、,，+]+)+", ""));
            if (quotedValues.stream().anyMatch(value -> value.isEmpty() || value.codePointCount(0, value.length()) > PROPERTY_VALUE_LIMIT)
                    || subject.codePointCount(0, subject.length()) > CATALOG_TITLE_TERM_LIMIT) {
                return null;
            }
            // 引号里只有尺寸时，主文本片段留空，继续用商品词和整组尺寸查 SKU。
            terms.add(catalogTerm(fragments.isEmpty() ? "" : fragments.getFirst(), subject));
            fragments.stream().skip(1).map(fragment -> catalogTerm(fragment, "")).forEach(requiredAttributes::add);
        } else {
            // 「深灰色、带静音弹簧的床垫」和「床垫，深灰色，还要带静音弹簧」都可形成同一 SKU 的多个条件。
            var spokenRequest = spokenCatalogAttributes(phrase);
            if (spokenRequest != null) {
                return new CatalogSkuPhrase(spokenRequest.terms(), spokenRequest.requiredAttributes(),
                        dimensionPatterns.stream().distinct().toList(), constraints, false, spokenRequest.hasExplicitAttributes());
            }
            // 以 Unicode 码点拆分，避免把需要两个 Java char 的字符拆开。长度上限也限制待验证的分界数量。
            int[] chars = phrase.codePoints().toArray();
            if (chars.length < 2 || chars.length > PROPERTY_VALUE_LIMIT + CATALOG_TITLE_TERM_LIMIT
                    || dimensionPatterns.isEmpty() && phrase.equals(knownCategory(phrase))) {
                return null;
            }
            if (chars.length <= PROPERTY_VALUE_LIMIT && dimensionPatterns.isEmpty()) {
                // 整段当作属性片段也可能成立，例如用户只输入「粉红棕」，此时没有商品词限制。
                terms.add(catalogTerm(phrase, ""));
            }
            // 连写的「尊享款床垫」不要求用「的」隔开。每个切分位置的左边是属性片段，右边是商品词。
            // 从较长的属性片段向较短的片段尝试，实际采用哪一组由目录里确实绑定的 SKU 及商品归属确定。
            for (int i = Math.min(chars.length - 2, PROPERTY_VALUE_LIMIT); i >= 2; i--) {
                // 不在英文型号或数字中间切开，例如「J56P」和「22cm」。
                if (asciiWord(chars[i - 1]) && asciiWord(chars[i])) {
                    continue;
                }
                String subject = catalogSubject(new String(chars, i, chars.length - i));
                int subjectLength = subject.codePointCount(0, subject.length());
                String fragment = new String(chars, 0, i).strip().replaceFirst("[、,，]+$", "");
                if (subjectLength >= 2 && subjectLength <= CATALOG_TITLE_TERM_LIMIT
                        && fragment.codePointCount(0, fragment.length()) >= 2) {
                    terms.add(catalogTerm(fragment, subject));
                }
            }
            // 「120×190cm 的床垫」只指定了整组尺寸，商品词可直接作为查询范围。
            if (!dimensionPatterns.isEmpty() && chars.length <= CATALOG_TITLE_TERM_LIMIT && !phrase.contains("的")) {
                terms.add(catalogTerm("", phrase));
            }
        }
        return terms.isEmpty() ? null : new CatalogSkuPhrase(List.copyOf(terms), List.copyOf(requiredAttributes),
                dimensionPatterns.stream().distinct().toList(), constraints, quoted, false);
    }

    /**
     * 从口语识别并列规格及其商品词，支持「深灰色、带静音弹簧的床垫」和「床垫，深灰色，还要带静音弹簧」。
     * 有明确修饰语时可以按硬条件直查。猜测出的分界要等目录证实，避免把一般商品描述误判成两条规格。
     *
     * @param phrase 已提取预算、库存和整组尺寸的剩余文字
     * @return 可尝试的商品归属和必须一起匹配的属性，无法识别时返回 null
     */
    private static SpokenCatalogAttributes spokenCatalogAttributes(String phrase) {
        if (PURPOSE_CUE.matcher(phrase).find()) {
            // 「适合老人睡」等是用途描述，交给常规导购理解其含义。
            return null;
        }
        phrase = PRODUCT_COUNTER.matcher(phrase).replaceFirst("");
        int subjectStart = phrase.lastIndexOf('的');
        if (subjectStart >= 0) {
            // 先尝试「属性一和属性二的商品」。只有最后的商品词独立成段时，才把前面的词当成并列规格。
            String subject = phrase.substring(subjectStart + 1).strip();
            String description = phrase.substring(0, subjectStart);
            List<String> attributes = spokenClauses(description);
            if (attributes.size() >= 2 && !SPOKEN_SKU_SEPARATOR.matcher(subject).find()) {
                return spokenCatalogAttributes(subject, attributes);
            }
            Matcher leadingColor = LEADING_SPOKEN_COLOR.matcher(description);
            if (attributes.size() == 1 && leadingColor.find() && !SPOKEN_SKU_SEPARATOR.matcher(subject).find()) {
                // 连写的「深灰色静音弹簧」先试目录。若仅是「红色外壳」等普通描述而无目录证据，仍可进入意图识别。
                var inferred = spokenCatalogAttributes(subject, List.of(leadingColor.group(1), description.substring(leadingColor.end())));
                return inferred == null ? null : new SpokenCatalogAttributes(inferred.terms(), inferred.requiredAttributes(), false);
            }
        }
        List<String> clauses = spokenClauses(phrase);
        if (clauses.size() < 3) {
            return null;
        }
        boolean firstIsAttribute = hasSpokenAttributeCue(clauses.getFirst());
        boolean lastIsAttribute = hasSpokenAttributeCue(clauses.getLast());
        // 没用「的」时，依据两端的修饰语判断商品的位置，例如「床垫，深灰色，带静音弹簧」把床垫放在前面。
        if (!firstIsAttribute && lastIsAttribute) {
            return spokenCatalogAttributes(clauses.getFirst(), clauses.subList(1, clauses.size()));
        }
        if (firstIsAttribute && !lastIsAttribute) {
            return spokenCatalogAttributes(clauses.getLast(), clauses.subList(0, clauses.size() - 1));
        }
        if (!firstIsAttribute && !lastIsAttribute) {
            // 首尾都是普通词时，让它们轮流充当商品词。两种解释共用中间条件，由同一次目录查询确认。
            List<String> middle = clauses.subList(1, clauses.size() - 1);
            var firstProduct = spokenCatalogAttributes(clauses.getFirst(), Stream.concat(Stream.of(clauses.getLast()), middle.stream()).toList());
            var lastProduct = spokenCatalogAttributes(clauses.getLast(), clauses.subList(0, clauses.size() - 1));
            if (firstProduct == null || lastProduct == null) {
                return firstProduct == null ? lastProduct : firstProduct;
            }
            // 两端交换只改变主片段和商品词。附加条件相同时，两个分界才可以用一组附加条件同时交给 SQL。
            if (firstProduct.requiredAttributes().equals(lastProduct.requiredAttributes())) {
                return new SpokenCatalogAttributes(List.of(firstProduct.terms().getFirst(), lastProduct.terms().getFirst()),
                        firstProduct.requiredAttributes(), firstProduct.hasExplicitAttributes() || lastProduct.hasExplicitAttributes());
            }
        }
        return null;
    }

    /** 按并列词和停顿拆句，过滤删除预算、库存后残留的空段。 */
    private static List<String> spokenClauses(String text) {
        return SPOKEN_SKU_SEPARATOR.splitAsStream(text).map(String::strip).filter(clause -> !clause.isEmpty()).toList();
    }

    /**
     * 封装一种口语解释。去掉「一张」这类量词和「带」这类动作词，保留用户说出的属性内容。
     * 第一条规格用于匹配和排序，其余规格作为独立的必选条件交给同一条 SKU 检查。
     */
    private static SpokenCatalogAttributes spokenCatalogAttributes(String subject, List<String> attributes) {
        String product = PRODUCT_COUNTER.matcher(subject).replaceFirst("");
        List<String> fragments = attributes.stream().map(attribute -> SPOKEN_SKU_PREFIX.matcher(attribute).replaceFirst(""))
                .distinct().toList();
        if (product.length() < 2 || product.length() > CATALOG_TITLE_TERM_LIMIT || fragments.size() < 2
                || fragments.stream().anyMatch(fragment -> fragment.isEmpty() || fragment.length() > PROPERTY_VALUE_LIMIT)) {
            return null;
        }
        // 单纯的服装颜色和尺码已有按属性名与标准值核对的路径，继续用原规则判定颜色等值。
        if (CLOTHING_TYPES.contains(product) && fragments.stream().allMatch(fragment ->
                BASIC_COLOR.matcher(fragment).matches() || SIZE_VALUE.matcher(fragment).matches())) {
            return null;
        }
        // 明确的颜色、尺码或「带」等修饰语可作为硬条件。单凭分词得到的片段仍须目录确认，避免拦截一般用途问法。
        boolean explicit = attributes.stream().anyMatch(RequirementExtractor::hasSpokenAttributeCue);
        var primary = catalogTerm(fragments.getFirst(), product);
        var additional = fragments.stream().skip(1).map(fragment -> catalogTerm(fragment, "")).toList();
        return new SpokenCatalogAttributes(List.of(primary), additional, explicit);
    }

    /** 颜色、尺码或「带」「配有」等前缀可以说明这段话在指定规格。 */
    private static boolean hasSpokenAttributeCue(String clause) {
        return SPOKEN_SKU_PREFIX.matcher(clause).find() || BASIC_COLOR.matcher(clause).matches()
                || SIZE_VALUE.matcher(clause).matches();
    }

    /** 每个 term 是一种可验证的分界。requiredAttributes 对所有候选分界都必须成立。 */
    private record SpokenCatalogAttributes(List<ShoppingSkuPhraseQuery.Term> terms,
                                           List<ShoppingSkuPhraseQuery.Term> requiredAttributes, boolean hasExplicitAttributes) {}

    private static String takeCatalogQuotedValues(String body, List<String> values) {
        Matcher opening = CATALOG_QUOTE.matcher(body);
        if (!opening.find()) {
            return body;
        }
        // 规格可从句首开始，也可写在「120×190cm 的」之后。非规格前缀内的「【HOT】」仍是原标签文字。
        String prefix = SkuDimensions.takeExplicitPairs(body.substring(0, opening.start()), new ArrayList<>());
        if (!catalogSubject(prefix).isEmpty()) {
            return body;
        }
        var outside = new StringBuilder();
        int next = 0;
        do {
            int start = opening.start();
            int end = catalogQuoteEnd(body, start);
            if (end < 0) {
                values.clear();
                return body;
            }
            // 引号内的每个规格单独保存。在原句中留一个空格，防止引号两侧的文字连成新的商品词或数字。
            outside.append(body, next, start).append(' ');
            values.add(body.substring(start + 1, end).strip());
            next = end + 1;
        } while (opening.find(next));
        return outside.append(body, next, body.length()).toString();
    }

    /** 成对读取每组引号，标签内的「【HOT】」不会提前结束外层规格。 */
    private static int catalogQuoteEnd(String text, int start) {
        char open = text.charAt(start);
        char close = switch (open) {
            case '【' -> '】';
            case '「' -> '」';
            case '“' -> '”';
            default -> '"';
        };
        int depth = 1;
        for (int i = start + 1; i < text.length(); i++) {
            char symbol = text.charAt(i);
            if (symbol == close && --depth == 0) {
                return i;
            }
            if (open != close && symbol == open) {
                depth++;
            }
        }
        return -1;
    }

    /** 去掉属性和商品之间的连接词，例如「的口红」或「+ 口红」都提取为「口红」。 */
    private static String catalogSubject(String text) {
        return text.strip().replaceFirst("^[\\s、,，+]*(?:的\\s*)?", "").strip();
    }

    /** 保留目录片段，同时记录可能的标准尺码，供 SQL 对尺码类属性使用等值匹配。 */
    private static ShoppingSkuPhraseQuery.Term catalogTerm(String fragment, String subject) {
        String size = SIZE_VALUE.matcher(fragment).matches() ? normalizedAttributeValue("尺码", fragment) : "";
        return new ShoppingSkuPhraseQuery.Term(fragment, size, subject);
    }

    private static boolean asciiWord(int codePoint) {
        return codePoint >= 'a' && codePoint <= 'z' || codePoint >= '0' && codePoint <= '9';
    }

    /**
     * 根据原话构造的目录片段请求，等待实际的商品和 SKU 数据确认。
     *
     * @param terms 一个或多个待验证的属性片段与商品词组合
     * @param requiredAttributes 主片段之外也必须匹配的明确属性
     * @param dimensionPatterns 必须在 SKU 属性中匹配的整组尺寸，长宽按单位等效校验
     * @param constraints 从引号外或无引号原话中独立提取的预算、库存和低价排序条件
     * @param quoted 是否已用括号或引号标出规格边界。为 true 时，无合格 SKU 可以直接回空卡片
     * @param spoken 是否用颜色、尺码或明确修饰语表达了口语中的并列规格
     */
    public record CatalogSkuPhrase(List<ShoppingSkuPhraseQuery.Term> terms, List<ShoppingSkuPhraseQuery.Term> requiredAttributes,
                                   List<String> dimensionPatterns, ShoppingRequirement constraints, boolean quoted, boolean spoken) {
        /** 有明确规格时可直接确定查询结果，查不到同一条合格 SKU 就返回空卡片。 */
        public boolean hasFixedSkuConditions() {
            return quoted || spoken || !dimensionPatterns.isEmpty();
        }

        /**
         * 在已验证的规格分界上应用新的硬条件。单独改预算时，主片段、附加片段和整组长宽都继续参与校验。
         */
        public CatalogSkuPhrase withConstraints(ShoppingRequirement updated) {
            return new CatalogSkuPhrase(terms, requiredAttributes, dimensionPatterns, updated, quoted, spoken);
        }
    }

    /**
     * 从用户文本中查找本地规则认识的商品品类，供条件提取、意图异常兜底和会话追问使用。
     * 实际匹配按词表顺序返回首个命中项。例如同时出现「毛衣」和「衣服」时优先保留「毛衣」。
     *
     * @param input 本轮问句或上一轮的购物问句
     * @return 命中的品类词，没有命中时返回 null
     */
    static String knownCategory(String input) {
        String text = normalized(input);
        return Stream.concat(TYPES.stream(), CLOTHING_TYPES.stream()).filter(text::contains).findFirst()
                .orElseGet(() -> FISHING_ROD.matcher(text).find() ? "鱼竿" : null);
    }

    /**
     * 判断输入是否明确指代某款商品。
     * @param input 输入文本
     * @return 是否明确指代某款商品
     */
    public static boolean refersToSameProduct(String input) {
        String text = normalized(input);
        return (SAME_TARGET.matcher(text).find() || SAME_SPEC.matcher(text).matches())
                && !NON_SHOPPING_SUBJECT.matcher(text).find();
    }

    /** 同款换成 32GB 时只把规格交给条件解析器，避免把「同款」误当成要赋值的属性名。 */
    static String specificationWithoutReference(String text) {
        var match = SAME_SPEC.matcher(normalized(text));
        return match.matches() ? match.group("spec").strip() : text;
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
        return TYPES.contains(text) || CLOTHING_TYPES.contains(text) || MODEL_TOKEN.matcher(text).matches() ? text : null;
    }

    /**
     * 回答商品信息问题。
     * @param target 商品名称或型号
     * @param pendingQuestion 剩余问题
     * @return 回答内容
     */
    static String answerTargetQuestion(String target, String pendingQuestion) {
        String pending = SAME_TARGET.matcher(specificationWithoutReference(pendingQuestion)).replaceAll("").strip();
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
        return price.hasBounds() || STOCK.matcher(text).find()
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
        if (!bounds.hasBounds()) {
            Matcher budget = BUDGET.matcher(text);
            while (budget.find()) {
                bounds.apply(price(budget, 1), Comparison.AT_MOST);
            }
        }
        // 标记价格无效 「预算 -500 元」或「预算五千」等无效价格
        bounds.invalid |= INVALID_NEGATIVE.matcher(text).find()
                || (!bounds.hasBounds() && UNREAD_BUDGET.matcher(text).find());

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

        boolean hasBounds() {
            return min != null || max != null;
        }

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
     * 统一用户需求与目录规格里的属性名称。例如「颜色分类」归为「颜色」，「服装尺码」归为「尺码」。
     * 自定义属性名保持规范化后的写法，便于按照同名的 SKU 属性核对。
     */
    public static String normalizedPropertyName(String text) {
        String name = normalized(text);
        return switch (name) {
            case "颜色分类" -> "颜色";
            case "鞋码", "服装尺码", "衣服尺码", "码数" -> "尺码";
            default -> name;
        };
    }

    /**
     * 将用户填写的属性值和数据库记录转换成可比较的写法。
     * 尺码去掉末尾的「码」，并统一加大码写法。例如「XL 码」与「xl」相同，「XXL」与「2XL」相同。
     * 「XL」与「2XL」会保留为两个不同的值，卡片仍展示目录里的原始规格。
     *
     * @param property 规范化后的属性名
     * @param text 用户原话中的属性值或数据库里的规格值
     * @return 用于精确匹配的属性值
     */
    public static String normalizedAttributeValue(String property, String text) {
        String value = normalized(text);
        if ("尺码".equals(property)) {
            Matcher matcher = SIZE_VALUE.matcher(value);
            if (matcher.matches()) {
                String size = matcher.group(1);
                // 连续的 x 个数就是加大码倍数，减去末尾一个 l 即可得到该数值。例如 xxxl 归一为 3xl。
                return size.matches("x{2,8}l") ? (size.length() - 1) + "xl" : size;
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
