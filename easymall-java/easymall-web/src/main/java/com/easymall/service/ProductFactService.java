package com.easymall.service;

import com.easymall.component.shopping.RequirementExtractor;
import com.easymall.component.shopping.RequirementExtractor.CatalogSkuPhrase;
import com.easymall.component.shopping.ShoppingRequirement;
import com.easymall.component.shopping.ShoppingSessionState.SkuReference;
import com.easymall.component.shopping.ShoppingRequirement.Attribute;
import com.easymall.component.shopping.ShoppingRequirement.Dimension;
import com.easymall.component.shopping.ShoppingRequirement.Measurement;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.po.ProductPropertyValue;
import com.easymall.entity.po.ProductSku;
import com.easymall.entity.po.SysCategory;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.entity.query.ProductPropertyValueQuery;
import com.easymall.entity.query.ProductSkuQuery;
import com.easymall.entity.query.ShoppingSkuPhraseQuery;
import com.easymall.entity.query.ShoppingSkuQuery;
import com.easymall.entity.query.SimplePage;
import com.easymall.entity.query.SysCategoryQuery;
import com.easymall.mappers.ProductPropertyValueMapper;
import com.easymall.service.ProductSearchService.SkuKey;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.easymall.component.shopping.RequirementExtractor.normalized;
import static com.easymall.component.shopping.RequirementExtractor.normalizedAttributeValue;
import static com.easymall.component.shopping.RequirementExtractor.normalizedPropertyName;

/**
 * 为 AI 导购批量查询商品、SKU 和规格属性，并根据用户需求确定可以展示的规格。
 * 检索阶段提供已通过可见性检查的商品 ID，本服务在 MySQL 中复核在售状态，
 * 用同一条 SKU 的价格、库存和属性完成硬条件判断，再从合格规格中选出每件商品的推荐项。
 * 查询结果供聊天卡片展示，价格和库存表示查询时的状态。
 */
@Service
public class ProductFactService {
    private static final List<String> LAPTOP_NAMES = List.of("笔记本电脑", "笔记本", "laptop");
    // 「服装鞋帽」还包括鞋靴箱包。「衣服」「服装」仅映射到下面这些服装分类名称。
    private static final List<String> CLOTHING_CATEGORY_NAMES = List.of("女装", "男装", "童装");
    // 每个分类限量读取候选，给发布状态和 SKU 校验预留一定筛选空间。
    private static final int CATALOG_CANDIDATES_PER_CATEGORY = 10;
    // 规格查询先按实际绑定值筛选，再限制候选商品数，留出发布状态和二次校验的余量。
    private static final int CATALOG_SKU_CANDIDATES = 50;
    private static final Pattern LEADING_ASCII_WORD = Pattern.compile("^[a-z0-9]");
    private static final Pattern TRAILING_ASCII_WORD = Pattern.compile("[a-z0-9]$");
    // 偏好的口语表达可对应商品资料中的同义写法。卡片仍会引用实际找到的词。
    private static final Map<String, List<String>> PREFERENCE_ALIASES = Map.of(
            "轻便", List.of("轻薄", "便携"),
            "剪视频", List.of("视频剪辑"),
            "独显", List.of("独立显卡"),
            "独立显卡", List.of("独显"));

    private final ProductInfoService productInfoService;
    private final ProductSkuService productSkuService;
    private final ProductPropertyValueMapper<ProductPropertyValue, ProductPropertyValueQuery> propertyValueMapper;
    private final SysCategoryService sysCategoryService;

    public ProductFactService(ProductInfoService productInfoService, ProductSkuService productSkuService,
                              ProductPropertyValueMapper<ProductPropertyValue, ProductPropertyValueQuery> propertyValueMapper,
                              SysCategoryService sysCategoryService) {
        this.productInfoService = productInfoService;
        this.productSkuService = productSkuService;
        this.propertyValueMapper = propertyValueMapper;
        this.sysCategoryService = sysCategoryService;
    }

    /**
     * 在只读事务中批量加载候选的商品、SKU 和属性。按传入顺序组装结果，
     * 避免数据库返回顺序覆盖召回排名，也避免为每件商品分别查询规格。
     *
     * @param candidateIds 已通过检索可见性检查、按召回顺序去重的商品 ID
     * @param requirement 已提取的本轮需求，包含硬条件和排序偏好
     * @return 按候选顺序排列的结果，每件合格商品最多返回一个 SKU
     */
    @Transactional(readOnly = true)
    public List<ProductMatch> match(List<String> candidateIds, ShoppingRequirement requirement) {
        // 目录和旧版向量路径继续每件商品取一个 SKU，按候选商品顺序返回。
        var firstByProduct = new LinkedHashMap<String, ProductMatch>();
        matchSkus(candidateIds, requirement).forEach(match -> firstByProduct.putIfAbsent(match.card().productId(), match));
        return List.copyOf(firstByProduct.values());
    }

    /**
     * 批量校验候选商品的全部 SKU，混合召回可保留向量明确命中的规格参与融合。
     * 结果按候选商品顺序排列，同一商品中按用途依据、库存及规格顺序排列。
     * 读取商品、SKU 和属性共用一次只读事务，卡片引用这次查询得到的实际数据。
     */
    @Transactional(readOnly = true)
    public List<ProductMatch> matchSkus(List<String> candidateIds, ShoppingRequirement requirement) {
        return readSkuFacts(candidateIds, requirement, Set.of());
    }

    /** 复用商品、规格、属性的批量读取。锁定历史引用时只组装对应 SKU，并允许展示尚未登记的价格。 */
    private List<ProductMatch> readSkuFacts(List<String> candidateIds, ShoppingRequirement requirement, Set<SkuReference> references) {
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        // 记录读取商品、SKU 和属性的时间，用于后续的缓存判断。
        String factsReadAt = Instant.now().toString();
        ProductInfoQuery productQuery = new ProductInfoQuery();
        productQuery.setProductIdList(candidateIds);
        productQuery.setStatus(ProductStatusEnum.ON_SALE.getStatus());
        // 获取到查询用户想要商品的分类ID
        Set<String> categoryIds = catalogCategories(requirement.category());
        // 过滤掉下架商品，按召回顺序保留商品ID和商品
        Map<String, ProductInfo> onSale = productInfoService.findListByParam(productQuery).stream()
                .filter(product -> matchesTarget(product, requirement, categoryIds))
                .collect(Collectors.toMap(ProductInfo::getProductId, Function.identity()));
        if (onSale.isEmpty()) {
            return List.of();
        }
        // 过滤掉无用的商品，按召回顺序保留商品 ID
        List<String> ids = candidateIds.stream().filter(onSale::containsKey).toList();
        // 获取商品的 SKU 信息
        ProductSkuQuery skuQuery = new ProductSkuQuery();
        skuQuery.setProductIdList(ids);
        Map<String, List<ProductSku>> variants = productSkuService.findListByParam(skuQuery).stream()
                .filter(sku -> references.isEmpty() || references.contains(new SkuReference(sku.getProductId(), sku.getPropertyValueIdHash())))
                .collect(Collectors.groupingBy(ProductSku::getProductId));
        // 获取商品的属性值信息
        ProductPropertyValueQuery propertyQuery = new ProductPropertyValueQuery();
        propertyQuery.setProductIdList(ids);
        // 属性值 ID 按所属商品查找，确保 SKU 使用的是本商品的属性值。
        Map<String, Map<String, ProductPropertyValue>> labels = propertyValueMapper.selectList(propertyQuery).stream()
                .collect(Collectors.groupingBy(ProductPropertyValue::getProductId,
                        Collectors.toMap(ProductPropertyValue::getPropertyValueId, Function.identity())));

        // 每件商品保留已通过硬条件的 SKU，交给召回服务按各路命中的规格排序。
        return ids.stream().flatMap(id -> recommendations(onSale.get(id), variants.getOrDefault(id, List.of()),
                        labels.getOrDefault(id, Map.of()), requirement, factsReadAt, references.isEmpty()))
                .toList();
    }

    /**
     * 查看或比较历史候选时，仅返回引用里的精确规格。旧 SKU 被删除、商品下架或索引失效时，
     * 该引用在结果中缺失。调用方保留原序号并提示失效，同一商品的其他 SKU 无法替代它。
     */
    @Transactional(readOnly = true)
    public Map<SkuReference, RecommendationResult> readReferences(List<SkuReference> references,
                                                                 Function<List<String>, List<String>> publishedProducts) {
        var requested = Set.copyOf(references);
        var published = publishedProducts.apply(references.stream().map(SkuReference::productId).distinct().toList());
        // 状态检查始终使用当前目录。历史上的预算或库存要求不应掩盖现在读到的涨价或缺货信息。
        return readSkuFacts(published, ShoppingRequirement.forCategory(null), requested).stream().map(ProductMatch::card)
                .collect(Collectors.toMap(SkuReference::of, Function.identity()));
    }

    /**
     * 判断已提取的品类是否需要映射到多项商城服装分类。
     *
     * @param category 购物需求中的品类词，可为空
     * @return 品类词为「衣服」或「服装」时返回 true
     */
    public static boolean isClothingAlias(String category) {
        return "衣服".equals(category) || "服装".equals(category);
    }

    /**
     * 根据实际商城分类读取在售候选，商品标题只写「毛衣」也能由「女装」分类查出。
     * 分开查询直接分类和父分类，兼容「女装」这样的子分类以及「服装鞋帽」这样的一级分类。
     *
     * @param category 需要等值匹配的分类名，或支持的分类别名
     * @return 分类未命中时为空 Optional。分类存在但没有在售商品时，返回装有空列表的 Optional
     */
    @Transactional(readOnly = true)
    public Optional<List<String>> catalogCandidateIds(String category) {
        Set<String> categoryIds = catalogCategories(category);
        if (categoryIds.isEmpty()) {
            return Optional.empty();
        }
        List<String> ids = categoryIds.stream().flatMap(categoryId -> {
            ProductInfoQuery query = new ProductInfoQuery();
            query.setCategoryId(categoryId);
            query.setStatus(ProductStatusEnum.ON_SALE.getStatus());
            // 用固定顺序读取每个分类的首批候选。具体推荐结果由后续的 SKU 校验和排序决定。
            query.setOrderBy("p.product_id asc");
            query.setSimplePage(new SimplePage(0, CATALOG_CANDIDATES_PER_CATEGORY));
            List<ProductInfo> direct = productInfoService.findListByParam(query);
            if (direct.size() == CATALOG_CANDIDATES_PER_CATEGORY) {
                return direct.stream().map(ProductInfo::getProductId);
            }
            // 一级分类下的商品可能只在 p_category_id 中引用该分类。用剩余名额补入这些候选。
            query.setCategoryId(null);
            query.setpCategoryId(categoryId);
            query.setSimplePage(new SimplePage(0, CATALOG_CANDIDATES_PER_CATEGORY - direct.size()));
            return Stream.concat(direct.stream(), productInfoService.findListByParam(query).stream()).map(ProductInfo::getProductId);
        }).distinct().toList();

        return Optional.of(ids);
    }

    /**
     * 已确认商品范围的连续追问可以在召回无结果时查实际目录。系统里存在同名分类时直接用分类；
     * 用户说的品类比分类更细时，用商品标题找到首批在售候选，再由调用方检查发布状态和具体 SKU。
     * 已有的服装口语别名继续要求能映射到真实目录，避免把商品标题里的营销文字当分类。
     */
    @Transactional(readOnly = true)
    public List<String> continuationCandidateIds(String category) {
        if (category == null || category.isBlank()) {
            return List.of();
        }
        var catalog = catalogCandidateIds(category);
        if (catalog.isPresent() || isClothingAlias(category)) {
            return catalog.orElseGet(List::of);
        }
        // 笔记本、手提电脑等既有别名分别在标题中查找。每次只拿有界的一批，最终仍严格校验预算和库存。
        var names = LAPTOP_NAMES.contains(category) ? LAPTOP_NAMES.stream().sorted().toList() : List.of(category);
        return names.stream().flatMap(name -> {
            ProductInfoQuery query = new ProductInfoQuery();
            query.setStatus(ProductStatusEnum.ON_SALE.getStatus());
            query.setProductNameFuzzy(name);
            query.setOrderBy("p.product_id asc");
            query.setSimplePage(new SimplePage(0, CATALOG_CANDIDATES_PER_CATEGORY));
            return productInfoService.findListByParam(query).stream().map(ProductInfo::getProductId);
        }).distinct().limit(CATALOG_CANDIDATES_PER_CATEGORY).toList();
    }

    /**
     * 根据实际的商品分类或标题缩小范围，再按 SKU 绑定的属性值查候选。分类和规格同时存在时，先筛选再限量。
     */
    @Transactional(readOnly = true)
    public List<String> catalogSkuCandidateIds(ShoppingRequirement requirement) {
        if (requirement.attributes().isEmpty()) {
            return List.of();
        }
        String category = requirement.category();
        Set<String> categoryIds = catalogCategories(category);
        if (categoryIds.isEmpty() && isClothingAlias(category)) {
            return List.of();
        }
        // 找到商城分类时按分类 ID 限定商品。「口红」之类品类词未对应到目录分类时，可以用商品标题限定。
        List<String> titleTerms = category == null || !categoryIds.isEmpty() ? List.of()
                : LAPTOP_NAMES.contains(category) ? LAPTOP_NAMES : List.of(category);
        var attributes = requirement.attributes().stream().map(ProductFactService::catalogAttribute).toList();
        // SQL 此处只返回合格候选的商品 ID。调用方稍后复核发布状态，批量读取实时 SKU 并选取实际可展示的规格。
        return propertyValueMapper.selectShoppingProductIds(new ShoppingSkuQuery(ProductStatusEnum.ON_SALE.getStatus(),
                categoryIds, titleTerms, attributes, requirement.minPrice(), requirement.maxPrice(), requirement.inStock(),
                CATALOG_SKU_CANDIDATES));
    }

    /**
     * 验证属性片段和商品词的候选分界，并在同一个只读事务中回查实际 SKU。
     * 例如「粉红棕 / 口红」命中 #01 后，以商品 ID 和 SKU 哈希定位 #01 规格，再核对实时规格、价格和库存。
     * 有多个口语属性或整组尺寸时，直接用这条 SKU 的规格列表逐项复核，价格与库存也套用同一条 SKU 的条件。
     *
     * @param phrase 候选分界及预算、库存等要求
     * @param publishedProducts 将候选商品 ID 过滤为索引版本已发布商品的回调
     * @return 最优有效分界下的所有已核验 SKU，同一商品命中不同尺寸时各自保留
     */
    @Transactional(readOnly = true)
    public CatalogMatch matchCatalogPhrase(CatalogSkuPhrase phrase, Function<List<String>, List<String>> publishedProducts) {
        var constraints = phrase.constraints();
        var query = new ShoppingSkuPhraseQuery(phrase.terms(), phrase.requiredAttributes(), phrase.dimensionPatterns(),
                ProductStatusEnum.ON_SALE.getStatus(),
                constraints.minPrice(), constraints.maxPrice(), constraints.inStock(), CATALOG_SKU_CANDIDATES);
        // SQL 先核对真实绑定关系，并依次按完整属性值、商品词及片段长度等证据给候选排序。
        var hits = propertyValueMapper.selectShoppingPhraseMatches(query);
        if (hits.isEmpty()) {
            return new CatalogMatch(List.of(), phrase);
        }
        // 发布状态以商品为单位批量检查，最终匹配以 SKU 为单位。用双键索引，避免同商品的默认 SKU 替换命中规格。
        var published = publishedProducts.apply(hits.stream().map(ShoppingSkuPhraseQuery.Match::productId).distinct().toList());
        Map<SkuKey, ProductMatch> bySku = matchSkus(published, constraints).stream().collect(Collectors.toMap(
                match -> new SkuKey(match.card().productId(), match.card().propertyValueIdHash()), Function.identity()));
        // 尺寸规则在循环外编译一次。SQL 初筛和这里的 Java 复核共用同一组规则。
        var dimensions = phrase.dimensionPatterns().stream().map(Pattern::compile).toList();
        var eligible = new LinkedHashSet<ProductMatch>();
        ShoppingSkuPhraseQuery.Match best = null;
        for (var hit : hits) {
            var match = bySku.get(new SkuKey(hit.productId(), hit.skuHash()));
            // SQL 命中是候选。最终还须找到通过实时价格、库存校验的同一 SKU，并用 Java 复核它实际绑定的属性文字。
            if (match == null) {
                continue;
            }
            var specs = match.card().specifications();
            // 仅指定整组尺寸时主文本片段为空。只要给了附加条件，每条附加文字和每组长宽都必须通过。
            // 长和宽由一个规则同时匹配一个 spec.value()，不能分别从尺寸和厚度等不同属性里取数。
            if ((!hit.fragment().isEmpty() && !matchesPhraseFragment(specs, hit.fragment()))
                    || !phrase.requiredAttributes().stream().allMatch(attribute -> matchesPhraseFragment(specs, attribute.fragment()))
                    || !dimensions.stream().allMatch(pair -> specs.stream().anyMatch(spec -> pair.matcher(normalized(spec.value())).find()))) {
                continue;
            }
            if (best == null) {
                // 由于候选已经排序，第一条通过复核的记录对应本轮采用的分界。
                best = hit;
            }
            // 保留该分界下的多个 SKU，例如同款床垫的不同尺寸。不要混入用更短片段或不同商品词命中的结果。
            if (hit.fragment().equals(best.fragment()) && hit.subject().equals(best.subject())) {
                eligible.add(match);
            }
        }
        if (best == null) {
            return new CatalogMatch(List.of(), phrase);
        }
        // 会话接续只保留真正通过复核的分界。例如后续改预算时，原来被淘汰的其他拆词不会抢占结果。
        var confirmed = best;
        var terms = phrase.terms().stream().filter(term -> term.fragment().equals(confirmed.fragment())
                && term.subject().equals(confirmed.subject())).distinct().toList();

        return new CatalogMatch(List.copyOf(eligible), new CatalogSkuPhrase(terms, phrase.requiredAttributes(),
                phrase.dimensionPatterns(), constraints, phrase.quoted(), phrase.spoken()));
    }

    /** 目录结果同时携带已验证的文字分界，供下一轮重新核对同一份组合规格。 */
    public record CatalogMatch(List<ProductMatch> matches, CatalogSkuPhrase phrase) {}

    /**
     * 常规属性允许连续文字片段。英文或数字位于片段边缘时，按词边界区分 7CM 和 17CM 等规格。
     * 尺码用完整值核对，因此 XL 不会命中 XXL。
     */
    private static boolean matchesPhraseFragment(List<Specification> specs, String fragment) {
        String left = LEADING_ASCII_WORD.matcher(fragment).find() ? "(?<![a-z0-9])" : "";
        String right = TRAILING_ASCII_WORD.matcher(fragment).find() ? "(?![a-z0-9])" : "";
        // 用户输入按字面匹配。Pattern.quote 会保留「+」「*」「?」等字符的原义，边界检查只加在英文或数字一侧。
        Pattern literal = Pattern.compile(left + Pattern.quote(fragment) + right);
        String size = normalizedAttributeValue("尺码", fragment);
        return specs.stream().anyMatch(spec -> "尺码".equals(normalizedPropertyName(spec.name()))
                ? normalizedAttributeValue("尺码", spec.value()).equals(size)
                : literal.matcher(normalized(spec.value())).find());
    }

    /**
     * SQL 候选同时容纳商城历史别名及常见的尺码后缀，出卡前仍用 Java 的完整规格规则复核。
     */
    private static ShoppingSkuQuery.Attribute catalogAttribute(Attribute attribute) {
        String property = attribute.property();
        List<String> names = switch (property) {
            case "" -> List.of();
            case "颜色" -> List.of("颜色", "颜色分类");
            case "尺码" -> List.of("尺码", "鞋码", "服装尺码", "衣服尺码", "码数");
            default -> List.of(property);
        };
        String value = attribute.value();
        if (!"尺码".equals(property) || attribute.fragment()) {
            return new ShoppingSkuQuery.Attribute(names, List.of(attribute.fragment() ? value : value.replace(" ", "")),
                    attribute.fragment());
        }
        var values = new ArrayList<>(List.of(value, value + "码"));
        if (value.matches("[2-8]xl")) {
            String alternate = "x".repeat(Character.digit(value.charAt(0), 10)) + "l";
            values.add(alternate);
            values.add(alternate + "码");
        }
        return new ShoppingSkuQuery.Attribute(names, values, false);
    }

    /**
     * 将品类词转换成数据库里的分类 ID。「衣服」按女装、男装、童装分别查找，
     * 其他品类按原分类名称查询。保留平铺结果和查找顺序，方便后续逐个分类补充候选。
     *
     * @param category 需求中识别出的品类，可为空
     * @return 找到的分类 ID，未指定品类或未命中分类时返回空集合
     */
    private Set<String> catalogCategories(String category) {
        if (category == null) {
            return Set.of();
        }
        List<String> names = isClothingAlias(category) ? CLOTHING_CATEGORY_NAMES : List.of(category);
        return names.stream().flatMap(name -> {
            var query = new SysCategoryQuery();
            query.setCategoryName(name);
            query.setConvert2Tree(false);
            return sysCategoryService.findListByParam(query).stream().map(SysCategory::getCategoryId);
        }).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 先处理商品级条件，型号和品牌还可能来自 SKU 属性，因此在规格阶段检查。
     */
    private static boolean matchesTarget(ProductInfo product, ShoppingRequirement requirement, Set<String> categoryIds) {
        if (!Objects.equals(product.getStatus(), ProductStatusEnum.ON_SALE.getStatus())) {
            return false;
        }
        String name = normalized(product.getProductName());
        return (requirement.referencedProductId() == null || requirement.referencedProductId().equals(product.getProductId()))
                && matchesCategory(product, requirement.category(), name, categoryIds);
    }

    /**
     * 检查候选商品是否属于指定品类。解析到分类 ID 时，对照商品的直接分类和父分类。
     * 「衣服」「服装」依赖目录分类。其他品类未解析到分类 ID 时，可回退到商品标题，
     * 例如没有名为「毛衣」的分类时，标题中的「毛衣」仍可提供匹配依据。
     */
    private static boolean matchesCategory(ProductInfo product, String category, String name, Set<String> categoryIds) {
        if (category == null) {
            return true;
        }
        if (!categoryIds.isEmpty()) {
            return categoryIds.contains(product.getCategoryId()) || categoryIds.contains(product.getpCategoryId());
        }
        if (isClothingAlias(category)) {
            return false;
        }
        // 用户说的品类可能比商城分类细，例如「笔记本」归在「电脑办公」。此时用商品标题匹配。
        return LAPTOP_NAMES.contains(category) ? LAPTOP_NAMES.stream().anyMatch(name::contains) : name.contains(category);
    }

    /**
     * 逐条筛选 SKU。价格、库存、型号和规格均通过后，优先选有更多用途或偏好依据的 SKU。
     * 依据数相同时优先有库存的规格，有预算上限或偏好低价时接着按价格排序，
     * 最后按商城规格顺序和 SKU 标识确定结果。
     */
    private static Stream<ProductMatch> recommendations(ProductInfo product, List<ProductSku> variants,
                                               Map<String, ProductPropertyValue> labels, ShoppingRequirement requirement,
                                               String factsReadAt, boolean requirePrice) {
        // 将有货的 SKU 排在缺货或库存未知的 SKU 前面。这个比较器按是否有货分组。
        Comparator<ProductSku> order = Comparator.comparing(sku -> sku.getStock() == null || sku.getStock() <= 0);
        // 如果有价格限制或偏好低价，则按价格排序
        if (requirement.maxPrice() != null || requirement.preferLowerPrice()) {
            order = order.thenComparing(ProductSku::getPrice);
        }
        // 按商城规格顺序和 SKU 标识确定结果
        order = order.thenComparing(ProductSku::getSort, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ProductSku::getPropertyValueIdHash);
        // 获取到用户输入需求的目的和偏好
        List<String> requestedEvidence = Stream.concat(Stream.ofNullable(requirement.purpose()), requirement.preferences().stream())
                .distinct().toList();
        // 价格和库存都在同一条 SKU 上核对。例如一条规格低价但缺货，不能借用另一条规格的库存。
        return variants.stream().filter(sku -> !requirePrice || validPrice(sku.getPrice(), requirement))
                // 用户明确要求有货时，库存必须大于零。零库存和未知库存均无法通过这一关。
                .filter(sku -> !requirement.inStock() || (sku.getStock() != null && sku.getStock() > 0))
                .filter(sku -> sku.getPropertyValueIdHash() != null && !sku.getPropertyValueIdHash().isBlank())
                .sorted(order)
                .map(sku -> toRecommendation(product, sku, specifications(sku, labels), requirement, factsReadAt, requestedEvidence))
                .filter(Objects::nonNull)
                // Stream 的稳定排序会保留同分时前面确定的库存、价格和商城规格顺序。
                .sorted(Comparator.comparingInt(ProductMatch::supportedPreferences).reversed());
    }

    /**
     * 按 SKU 实价检查闭区间。需求提取阶段已把严格大小关系转换到以分为单位的边界。
     */
    private static boolean validPrice(BigDecimal price, ShoppingRequirement requirement) {
        return price != null && price.signum() >= 0
                && (requirement.minPrice() == null || price.compareTo(requirement.minPrice()) >= 0)
                && (requirement.maxPrice() == null || price.compareTo(requirement.maxPrice()) <= 0);
    }

    /**
     * SKU 保存的是用连字符分隔的属性值 ID，展示时还原为属性名和值。
     * 未找到或值为空的属性会被略过，后续要求该属性时便没有可用事实通过校验。
     */
    private static List<Specification> specifications(ProductSku sku, Map<String, ProductPropertyValue> labels) {
        if (sku.getPropertyValueIds() == null || sku.getPropertyValueIds().isBlank()) {
            return List.of();
        }
        return Arrays.stream(sku.getPropertyValueIds().split("-")).map(labels::get).filter(Objects::nonNull)
                .filter(property -> !normalized(property.getPropertyValue()).isEmpty())
                .map(property -> new Specification(property.getPropertyName(), property.getPropertyValue())).toList();
    }

    /**
     * 检查价格和库存之外的限制，并用当前商品及 SKU 数据组装卡片。返回 {@code null} 表示这条 SKU
     * 未满足硬条件。用途和偏好依据仅影响选择和文案，理由取自当前商品名称、描述或该条 SKU 的规格值。
     */
    private static ProductMatch toRecommendation(ProductInfo product, ProductSku sku, List<Specification> specs,
                                                  ShoppingRequirement requirement, String factsReadAt,
                                                  List<String> requestedEvidence) {
        // 获取商品名称
        String name = normalized(product.getProductName());
        // 检查型号
        if (requirement.model() != null && !containsModel(name, requirement.model())
                && specs.stream().noneMatch(spec -> normalized(spec.name()).contains("型号")
                        && containsModel(normalized(spec.value()), requirement.model()))) {
            return null;
        }
        // 检查品牌
        if (requirement.brand() != null && !name.contains(requirement.brand())
                && !matchesAttribute(specs, new Attribute("品牌", requirement.brand()))) {
            return null;
        }
        // specs 来自当前 SKU 关联的属性值 ID。每条需求都要在这份规格中找到依据。
        // 例如商品同时有绿色 2XL 和红色 XL，两条规格都不能满足「绿色 XL」。
        if (!requirement.attributes().stream().allMatch(attribute -> matchesAttribute(specs, attribute))) {
            return null;
        }
        // 检查规格
        if (!requirement.measurements().isEmpty()) {
            List<Measurement> actual = specs.stream().flatMap(spec -> measuredSpecifications(spec, name).stream()).toList();
            // 每项要求都要在这一条 SKU 的属性中找到依据，例如 32GB 内存和 1TB 硬盘要同时成立。
            if (!requirement.measurements().stream().allMatch(wanted -> actual.stream()
                    .anyMatch(fact -> matchesDimension(wanted.dimension(), fact.dimension())
                            && wanted.comparison().matches(fact.value(), wanted.value())))) {
                return null;
            }
        }
        // 相对重量只查当前 SKU 上可识别的净重或商品自身重量。文案里的「轻便」与承重均不作为证明。
        if (requirement.verifiedWeightBelow() != null) {
            BigDecimal grams = verifiedWeightGrams(specs);
            if (grams == null || grams.compareTo(requirement.verifiedWeightBelow()) >= 0) {
                return null;
            }
        }
        // 如果出现价格、库存或尺寸、属性匹配等硬条件，则添加理由
        List<String> reasons = new ArrayList<>();
        if (requirement.minPrice() != null || requirement.maxPrice() != null) {
            reasons.add("所选规格符合预算");
        }
        if (requirement.inStock()) {
            reasons.add("所选规格有货");
        }
        if (!requirement.measurements().isEmpty() || !requirement.attributes().isEmpty()) {
            reasons.add("符合指定规格");
        }
        if (requirement.verifiedWeightBelow() != null) {
            reasons.add("该规格的登记重量低于参照款");
        }
        String description = normalized(product.getProductDesc());
        List<String> supported = requestedEvidence.stream()
                .flatMap(term -> Stream.concat(Stream.of(term), PREFERENCE_ALIASES.getOrDefault(term, List.of()).stream())
                        .filter(word -> name.contains(word) || description.contains(word)
                                || specs.stream().anyMatch(spec -> normalized(spec.value()).contains(word)))
                        .findFirst().stream())
                .distinct().toList();
        if (!supported.isEmpty()) {
            reasons.add("商品资料注明「" + String.join("、", supported) + "」");
        }
        BigDecimal skuPrice = sku.getPrice();
        // 查看或比较已展示的规格时，后来缺失或异常的价格按未提供显示。
        if (skuPrice != null && skuPrice.signum() < 0) {
            skuPrice = null;
        }
        var card = new RecommendationResult(product.getProductId(), product.getProductName(), product.getCover(),
                product.getTotalSale(), sku.getPropertyValueIdHash(), skuPrice, skuPrice, sku.getStock(), specs, factsReadAt,
                List.copyOf(reasons));
        return new ProductMatch(card, supported.size());
    }

    /**
     * 在当前 SKU 关联的属性中核对名称和值。款名片段可以命中完整的口红色号，尺码等完整值仍精确比较。
     */
    private static boolean matchesAttribute(List<Specification> specs, Attribute attribute) {
        return specs.stream().filter(spec -> attribute.property().isEmpty()
                        || normalizedPropertyName(spec.name()).equals(attribute.property()))
                .map(spec -> normalizedAttributeValue(attribute.property(), spec.value()))
                .anyMatch(actual -> attribute.fragment() ? actual.contains(attribute.value()) : actual.equals(attribute.value()));
    }

    /**
     * 按型号边界匹配，例如指定 Dev14 时，Dev140 与 Dev14-Pro 不会命中这一条件。
     */
    private static boolean containsModel(String text, String model) {
        return Pattern.compile("(?<![a-z0-9-])" + Pattern.quote(model) + "(?![a-z0-9-])").matcher(text).find();
    }

    /**
     * 只提容量时可匹配内存或存储，明确提到内存或硬盘时要求属性维度一致。
     */
    private static boolean matchesDimension(Dimension wanted, Dimension actual) {
        return wanted == actual || (wanted == Dimension.CAPACITY && (actual == Dimension.MEMORY || actual == Dimension.STORAGE));
    }

    /**
     * 使用与用户需求相同的单位解析已有规格，并兼容部分笔记本历史数据的组合规格。
     */
    private static List<Measurement> measuredSpecifications(Specification spec, String productName) {
        List<Measurement> parsed = RequirementExtractor.measurements(spec.value(), spec.name());
        // 历史笔记本规格有「16GB / 512GB」形式，按已知的内存 / 硬盘顺序读取两项。
        if (LAPTOP_NAMES.stream().anyMatch(productName::contains) && spec.value().split("/", -1).length == 2
                && parsed.size() == 2 && parsed.stream().allMatch(item -> item.dimension() == Dimension.CAPACITY)) {
            return List.of(new Measurement(Dimension.MEMORY, parsed.get(0).value(), parsed.get(0).comparison()),
                    new Measurement(Dimension.STORAGE, parsed.get(1).value(), parsed.get(1).comparison()));
        }
        return parsed;
    }

    private static final Pattern WEIGHT_LABEL = Pattern.compile("(?:商品|整机|机身|产品|单品|自身|竿身)?(?:重量|净重|自重|重)");
    private static final Pattern WEIGHT_VALUE = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*(公斤|千克|kg|斤|克|g)(?![a-z0-9])");
    private static final Pattern INLINE_WEIGHT = Pattern.compile("(?:净重|自重|仅重)\\s*[:：]?\\s*" + WEIGHT_VALUE.pattern());

    /**
     * 只从 SKU 实际绑定的重量属性，或组合规格里明确标注的净重、自重、仅重提取克数。
     * 例如鱼竿的「3.6 米仅重 21 克」可用。缺值、承重、包装重量、多个互相冲突的重量按未提供处理。
     */
    public static BigDecimal verifiedWeightGrams(List<Specification> specs) {
        var weights = new LinkedHashSet<BigDecimal>();
        for (Specification spec : specs) {
            String name = normalized(spec.name());
            String value = normalized(spec.value());
            if (name.matches(".*(?:承重|包装|含包装|毛重).*") || value.matches(".*(?:承重|包装|含包装|毛重).*")) {
                continue;
            }
            var measured = WEIGHT_VALUE.matcher(value);
            if (WEIGHT_LABEL.matcher(name).matches() && measured.matches()) {
                weights.add(grams(measured));
            } else {
                var marked = INLINE_WEIGHT.matcher(value);
                while (marked.find()) {
                    weights.add(grams(marked));
                }
            }
        }
        return weights.size() == 1 && weights.getFirst().signum() > 0 ? weights.getFirst() : null;
    }

    /** 统一正数重量的单位和小数精度，保证 1kg 与 1000g 属于同一条事实。 */
    private static BigDecimal grams(java.util.regex.Matcher measurement) {
        BigDecimal number = new BigDecimal(measurement.group(1));
        BigDecimal normalizedWeight = switch (measurement.group(2)) {
            case "公斤", "千克", "kg" -> number.movePointRight(3);
            case "斤" -> number.multiply(BigDecimal.valueOf(500));
            default -> number;
        };
        BigDecimal trimmed = normalizedWeight.stripTrailingZeros();
        return trimmed.scale() < 0 ? trimmed.setScale(0) : trimmed;
    }

    /**
     * 从 SKU 关联的商品属性中读取的原始名称和值，供卡片展示。
     */
    public record Specification(String name, String value) {}

    /**
     * 通过硬条件校验的卡片，以及其中有商品资料支持的用途和偏好数量，供导购编排选择。
     * @param card 推荐卡片
     * @param supportedPreferences 有商品资料支持的用途和偏好数量
     */
    public record ProductMatch(RecommendationResult card, int supportedPreferences) {}

    /**
     * 商品推荐卡片的数据契约。商品 ID 与 SKU 哈希共同标识规格，详情页用它们定位对应选项。
     * {@code price} 和 {@code stock} 来自这条 SKU，空库存表示目录未提供库存数。
     * {@code factsReadAt} 用 ISO 8601 表示本次查询的时间，{@code reasons} 来自已核对的事实。
     * @param productId 商品 ID
     * @param productName 商品名称
     * @param cover 封面图片
     * @param totalSale 总销售量
     * @param propertyValueIdHash SKU 哈希
     * @param price 价格
     * @param minPrice 旧购物端读取的价格字段，使用相同的推荐 SKU 价格
     * @param stock 库存
     * @param specifications 规格
     * @param factsReadAt 校验时间
     * @param reasons 校验理由
     */
    public record RecommendationResult(String productId, String productName, String cover, Integer totalSale,
                                       String propertyValueIdHash, BigDecimal price, BigDecimal minPrice, Integer stock,
                                       List<Specification> specifications, String factsReadAt, List<String> reasons) {}
}
