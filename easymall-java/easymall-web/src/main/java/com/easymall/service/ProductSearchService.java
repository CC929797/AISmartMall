package com.easymall.service;

import com.easymall.commonent.EsSearchComponent;
import com.easymall.component.shopping.RequirementExtractor;
import com.easymall.component.shopping.ShoppingFollowUp;
import com.easymall.component.shopping.ShoppingRequirement;
import com.easymall.configuration.ShoppingSearchProperties;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.service.ProductFactService.ProductMatch;
import com.easymall.service.ProductFactService.RecommendationResult;
import com.easymall.task.RagDataTask;
import com.easymall.observation.AiTrace;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.easymall.component.shopping.RequirementExtractor.normalized;

/** 组织商品的混合召回与排序。目录直查和旧版向量路径由对话入口选择。 */
@Slf4j
@Service
public class ProductSearchService {
    private final EsSearchComponent esSearchComponent;
    private final VectorStore vectorStore;
    private final RagDataTask ragDataTask;
    private final ProductFactService productFactService;
    private final ShoppingSearchProperties shoppingSearchProperties;

    public ProductSearchService(EsSearchComponent esSearchComponent, @Lazy VectorStore vectorStore, RagDataTask ragDataTask,
                                ProductFactService productFactService, ShoppingSearchProperties shoppingSearchProperties) {
        this.esSearchComponent = esSearchComponent;
        this.vectorStore = vectorStore;
        this.ragDataTask = ragDataTask;
        this.productFactService = productFactService;
        this.shoppingSearchProperties = shoppingSearchProperties;
    }

    /**
     * 从两种索引取得有序命中。关键词索引按名称相关性匹配，向量索引按语义匹配。
     * 两路使用各自的发布版本校验。调用方在同一检索阶段限定总耗时。
     */
    public Recall recall(ShoppingRequirement requirement, ShoppingFollowUp followUp, String modelKeyword) {
        if (followUp.productId() != null) {
            // 已确定是上一轮的哪件商品，可以直接查此商品的 SKU。
            return new Recall(List.of(), List.of(), null, null);
        }
        //获取上一轮的问题
        String question = followUp.question();
        //为混合召回保留原话中的商品描述和用途，去掉已经解析为硬条件的预算和库存表达
        String cleaned = RequirementExtractor.retrievalText(question, requirement);
        //对上一轮问题统一全角字符、首尾空白和英文大小写，用于原话核对和商品属性比较。
        String text = normalized(question);
        //对模型返回的商品关键词统一全角字符、首尾空白和英文大小写，用于关键词匹配和向量问句生成。
        String groundedKeyword = normalized(modelKeyword);

        // 设置关键词集合
        Set<String> keywords = new LinkedHashSet<>();
        // 从硬条件中提取商品型号和品牌，并添加到关键词集合中
        addTerm(keywords, requirement.model());
        addTerm(keywords, requirement.brand());
        // 如果模型返回的商品关键词不为空且在上一轮问题中出现，则添加到关键词集合中
        boolean explicitKeyword = !groundedKeyword.isBlank() && text.contains(groundedKeyword);
        if (explicitKeyword) {
            addTerm(keywords, RequirementExtractor.retrievalText(groundedKeyword, requirement));
        }
        // 从硬条件商品需求中提取商品品类，并添加到关键词集合中
        addTerm(keywords, requirement.category());
        if (keywords.isEmpty()) {
            addTerm(keywords, cleaned);
        }
        // 用原话提取的品类、型号、用途和偏好组成向量问句。实际预算和库存始终由 SKU 核对。
        Set<String> semantic = new LinkedHashSet<>(keywords);
        // 从硬条件中提取商品用途，并添加到向量问句集合中
        addTerm(semantic, requirement.purpose());
        // 从硬条件中提取商品偏好，并添加到向量问句集合中
        requirement.preferences().forEach(preference -> addTerm(semantic, preference));
        if (followUp.kind() != ShoppingFollowUp.Kind.PRICE_CHANGE || semantic.isEmpty()) {
            // 品类词可能比原话宽。例如提取出「鱼竿」时，用户可能实际说的是「鲫鱼竿」。
            addTerm(semantic, cleaned);
        }

        String vectorQuery = String.join(" ", semantic);
        //仅返回 MySQL 当前可售且版本已发布的商品
        Lane<String> keyword = attempt("keyword", () -> esSearchComponent.retrieveForShopping(List.copyOf(keywords), shoppingSearchProperties.getKeywordTopK()));
        //仅返回向量索引中与向量问句最相似的若干商品，并提取skuHash，组成SkuKey
        Lane<SkuKey> vector = attempt("vector", () -> vectorQuery.isBlank() ? List.of() : vectorRecall(vectorQuery));

        //把关键词召回的命中商品 ID 列表和向量召回的命中商品 SKU 列表封装到Recall
        return new Recall(keyword.hits(), vector.hits(), keyword.error(), vector.error());
    }

    /**
     * 向量召回
     * @param query 向量查询的条件
     * @return 召回结果
     */
    private List<SkuKey> vectorRecall(String query) {
        // 构建向量检索请求
        var request = SearchRequest.builder().query(query)
                .filterExpression("dataType=='" + RagDataTypeEnum.PRODUCT.getType() + "'")
                .similarityThreshold(shoppingSearchProperties.getVectorThreshold()).topK(shoppingSearchProperties.getVectorTopK()).build();
        // 相似检索向量数据库当中商品数据文档并提取商品SKU
        return ragDataTask.visibleDocuments(vectorStore.similaritySearch(request), RagDataTypeEnum.PRODUCT)
                .stream().map(ProductSearchService::reference).filter(Objects::nonNull).distinct().toList();
    }

    /**
     * 从文档中提取商品 SKU
     * @param document 文档
     * @return 商品 SKU
     */
    private static SkuKey reference(Document document) {
        Object id = document.getMetadata().get("productId");
        if (!(id instanceof String productId) || productId.isBlank()) {
            return null;
        }
        Object hash = document.getMetadata().get("skuHash");
        return new SkuKey(productId, hash instanceof String skuHash && !skuHash.isBlank() ? skuHash : null);
    }

    /**
     * 对两路命中涉及的商品批量读取事实，统一为商品 ID 与 SKU 标识后再融合排序。
     * 回答卡片完整使用已核验的 SKU，从同一批事实取得价格、库存、规格和理由。
     */
    public SearchResult rank(Recall recall, ShoppingRequirement requirement, ShoppingFollowUp followUp) {
        //获取到上一步向量数据库关键词召回的命中商品 ID 列表
        Set<String> candidateIds = new LinkedHashSet<>(recall.keywordProducts());
        //获取到上一步向量数据库向量召回的命中商品 SKU 列表，并获取到sku相关商品的ID,添加到candidateIds中(因为是LinkedHashSet有去重，所以重复没事，也可以说是扩大商品候选范围)
        recall.vectorHits().forEach(hit -> candidateIds.add(hit.productId()));
        //如果上一轮有明确指定商品，则获取上一轮的候选商品ID列表，否则获取上一轮的候选商品ID列表
        List<String> prior = followUp.productId() == null ? followUp.priorCandidates() : List.of(followUp.productId());
        //过滤掉上一轮AI回答的商品id集合中不在现在召回的商品id集合中的商品id
        List<String> additionalPrior = prior.stream().filter(id -> !candidateIds.contains(id)).toList();
        //查看上一轮回答的商品是否在向量数据库当中发布，如果已经发布则添加到candidateIds中
        candidateIds.addAll(ragDataTask.publishedProductReferences(additionalPrior));

        //批量校验向量数据库当中召回的商品，并结合requirement需求，去校验商品，然后再校验SKU，最后封装为ProductMatch
        List<ProductMatch> checked = productFactService.matchSkus(List.copyOf(candidateIds), requirement);

        //转换成map形式，key为商品ID，value为ProductMatch列表
        Map<String, List<ProductMatch>> byProduct = checked.stream().collect(Collectors.groupingBy(match -> match.card().productId()));
        //转换成map形式，key为skuKey(productId和skuHash)，value为ProductMatch
        Map<SkuKey, ProductMatch> bySku = checked.stream().collect(Collectors.toMap(SkuKey::of, match -> match));
        // 将关键词召回的命中商品 ID 列表转换为 SkuKey 列表，并调用 skuRanks 方法获取关键词召回的排名结果
        List<SkuKey> keyword = skuRanks(recall.keywordProducts().stream().map(id -> new SkuKey(id, null)).toList(), byProduct, bySku);
        // 调用 skuRanks 方法把向量召回的命中商品SKU列表进行排名
        List<SkuKey> vector = skuRanks(recall.vectorHits(), byProduct, bySku);
        // 调用 fuse 方法将关键词召回和向量召回的排名结果进行融合
        List<SkuKey> fused = fuse(keyword, vector, shoppingSearchProperties.getRrfConstant());
        // 将融合后的 SkuKey 列表转换为 ProductMatch 列表
        List<ProductMatch> ranked = new ArrayList<>(fused.stream().map(bySku::get).toList());
        // 每路的 SKU 配额只用于 RRF。预算放开后，之前因超价被排除的规格也可以通过本轮校验。
        // 保留融合顺序，按商品和规格联合去重，再补入其他合格 SKU。最终五张卡片的上限仍由聊天层控制。
        if (requirement.showSkuVariants()) {
            Set<SkuKey> rankedSkus = new LinkedHashSet<>(fused);
            checked.stream().filter(match -> rankedSkus.add(SkuKey.of(match))).forEach(ranked::add);
        } else {
            // 普通商品浏览仅补充未在融合结果中出现的历史商品。
            Set<String> scoredProducts = fused.stream().map(SkuKey::productId).collect(Collectors.toSet());
            // 历史商品仍可补全候选。普通推荐每件商品取一条合格 SKU。
            for (String id : prior) {
                List<ProductMatch> matches = byProduct.get(id);
                if (!scoredProducts.contains(id) && matches != null) {
                    ranked.add(matches.getFirst());
                }
            }
        }
        // 如果没有召回任何商品且没有明确指定商品，则从商品目录中获取候选商品 ID 列表，并过滤掉已召回的商品 ID 列表，然后批量校验商品事实，最后添加到召回结果中
        if (ranked.isEmpty() && requirement.referencedProductId() == null) {
            //根据AI判断的想要商品的分类去商品目录中获取候选商品 ID 列表，并过滤掉不在从向量数据库当中召回列表中的商品
            List<String> catalog = productFactService.catalogCandidateIds(requirement.category()).orElseGet(List::of)
                    .stream().filter(id -> !candidateIds.contains(id)).toList();
            // 明确的商城分类可以补充候选。新候选走与上面相同的发布状态和 SKU 校验。
            List<String> publishedCatalog = ragDataTask.publishedProductReferences(catalog);
            ranked.addAll(requirement.showSkuVariants() ? productFactService.matchSkus(publishedCatalog, requirement)
                    : productFactService.match(publishedCatalog, requirement));
        }
        // 过滤掉没有召回的商品 ID 列表
        List<String> filtered = candidateIds.stream().filter(id -> !byProduct.containsKey(id)).toList();

        //返回最终的SearchResult,并遍历向量数据库深度检索出的ranked和利用requirement需求，获取检索出的商品卡片列表
        return new SearchResult(cards(ranked, requirement), keyword, vector, fused,
                ranked.stream().map(SkuKey::of).toList(), filtered);
    }

    /**
     * 将一条召回通路转为 SKU 排名。商品基础文档只在本路没有命中该商品的合格具体 SKU 时展开。
     * 这样基础文档不会用尽配额，挤掉实际命中的绿色 XL 等具体规格。
     */
    private List<SkuKey> skuRanks(List<SkuKey> hits, Map<String, List<ProductMatch>> byProduct, Map<SkuKey, ProductMatch> bySku) {
        Set<String> precise = hits.stream().filter(hit -> hit.skuHash() != null && bySku.containsKey(hit))
                .map(SkuKey::productId).collect(Collectors.toSet());
        var counts = new HashMap<String, Integer>();
        Set<SkuKey> ranking = new LinkedHashSet<>();
        for (SkuKey hit : hits) {
            String productId = hit.productId();
            int remaining = shoppingSearchProperties.getSkuPerProduct() - counts.getOrDefault(productId, 0);
            if (remaining == 0) {
                continue;
            }
            if (hit.skuHash() != null) {
                if (bySku.containsKey(hit) && ranking.add(hit)) {
                    counts.merge(productId, 1, Integer::sum);
                }
            } else if (!precise.contains(productId)) {
                byProduct.getOrDefault(productId, List.of()).stream().map(SkuKey::of)
                        .filter(key -> !ranking.contains(key)).limit(remaining).forEach(key -> {
                            ranking.add(key);
                            counts.merge(productId, 1, Integer::sum);
                        });
            }
        }
        return List.copyOf(ranking);
    }

    /**
     * RRF 只使用名次。两路都命中同一 SKU 时累加支持，同分时按最佳名次和 SKU 标识定序。
     */
    static List<SkuKey> fuse(List<SkuKey> keyword, List<SkuKey> vector, int constant) {
        var scores = new HashMap<SkuKey, Double>();
        var bestRanks = new HashMap<SkuKey, Integer>();
        for (List<SkuKey> lane : List.of(keyword, vector)) {
            int rank = 0;
            for (SkuKey key : lane) {
                rank++;
                scores.merge(key, 1.0 / (constant + rank), Double::sum);
                bestRanks.merge(key, rank, Math::min);
            }
        }
        return scores.keySet().stream()
                .sorted(Comparator.<SkuKey>comparingDouble(scores::get).reversed()
                        .thenComparingInt(bestRanks::get).thenComparing(SkuKey::productId).thenComparing(SkuKey::skuHash))
                .toList();
    }

    /**
     * 将召回结果转换为商品卡片列表。
     * @param ranked 召回结果
     * @param requirement 需求
     * @return 商品卡片列表
     */
    private static List<RecommendationResult> cards(List<ProductMatch> ranked, ShoppingRequirement requirement) {
        // 优先保留支撑用户用途与偏好最多的候选。「便携」能支撑轻便偏好，额外写有「适合出差」的商品更贴合双重需求。
        // 所有项的依据数量相同时，按融合顺序出卡。
        int bestEvidence = ranked.stream().mapToInt(ProductMatch::supportedPreferences).max().orElse(0);
        var selected = ranked.stream().filter(match -> match.supportedPreferences() == bestEvidence);
        if (requirement.preferLowerPrice()) {
            // 用户明确要求按价格排序时，按通过 SKU 校验的实价走升序。
            selected = selected.sorted(Comparator.comparing(match -> match.card().price()));
        }
        // 与上面的规格补全使用同一个判断，防止已按 SKU 去重的结果又被商品 ID 合并。
        if (requirement.showSkuVariants()) {
            return selected.map(ProductMatch::card).toList();
        }
        var uniqueProducts = new LinkedHashMap<String, RecommendationResult>();
        // 保留通过校验的商品
        selected.map(ProductMatch::card).forEach(card -> uniqueProducts.putIfAbsent(card.productId(), card));
        return List.copyOf(uniqueProducts.values());
    }

    private static void addTerm(Set<String> terms, String value) {
        if (value != null && !value.isBlank()) {
            terms.add(value.strip());
        }
    }

    /**
     * 尝试执行召回逻辑，异常时记录日志并返回空结果。
     * @param name 召回通路名称，用于日志记录。
     * @param search 召回逻辑，返回结果或抛出异常。
     * @return 召回结果或空结果。
     * @param <T> 召回结果类型。
     */
    private static <T> Lane<T> attempt(String name, Supplier<List<T>> search) {
        long started = System.nanoTime();
        try {
            var hits = search.get();
            // 两路分别计时。正常返回空集合记为 empty，调用异常在下方记为 error。
            AiTrace.current().span("retrieval", name, hits.isEmpty() ? "empty" : "hit", started);
            return new Lane<>(hits, null);
        } catch (RuntimeException error) {
            if (Thread.currentThread().isInterrupted()) {
                throw error;
            }
            AiTrace.current().span("retrieval", name, "error", started);
            log.warn("导购召回通路异常 lane={} type={}", name, error.getClass().getSimpleName());
            return new Lane<>(List.of(), error);
        }
    }

    private record Lane<T>(List<T> hits, RuntimeException error) {}

    /** 商品基础命中使用空 skuHash。进入融合列表前，所有键都对应已验证的实际 SKU。 */
    public record SkuKey(String productId, String skuHash) {
        private static SkuKey of(ProductMatch match) {
            var card = match.card();
            return new SkuKey(card.productId(), card.propertyValueIdHash());
        }
    }

    /**
     * 两路通过各自可见性校验的原始命中，以及用于区分空结果的异常。
     * @param keywordProducts 关键词召回的命中商品 ID 列表。
     * @param vectorHits 向量召回的命中商品 SKU 列表。
     * @param keywordError 关键词召回的异常，如果存在。
     * @param vectorError 向量召回的异常，如果存在。
     */
    public record Recall(List<String> keywordProducts, List<SkuKey> vectorHits, RuntimeException keywordError, RuntimeException vectorError) {
        public RuntimeException failure() {
            return keywordError != null ? keywordError : vectorError;
        }
    }

    /**
     * 保留各路排名、融合结果和事实过滤掉的商品，供评测检查候选在哪一步消失。
     * @param cards 最终推荐的商品卡片列表。
     * @param keywordRanks 关键词召回的命中商品 SKU 列表。
     * @param vectorRanks 向量召回的命中商品 SKU 列表。
     * @param fusedRanks 融合结果的命中商品 SKU 列表。
     * @param eligibleRanks 事实过滤掉的候选商品 SKU 列表。
     * @param filteredProducts 事实过滤掉的商品 ID 列表。
     */
    public record SearchResult(List<RecommendationResult> cards, List<SkuKey> keywordRanks, List<SkuKey> vectorRanks,
                               List<SkuKey> fusedRanks, List<SkuKey> eligibleRanks, List<String> filteredProducts) {}
}
