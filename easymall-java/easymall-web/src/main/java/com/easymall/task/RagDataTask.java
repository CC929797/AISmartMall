package com.easymall.task;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.FieldCapsResponse;
import co.elastic.clients.json.JsonData;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.po.ProductPropertyValue;
import com.easymall.entity.po.ProductSku;
import com.easymall.entity.po.RagQuestion;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.entity.query.ProductPropertyValueQuery;
import com.easymall.entity.query.ProductSkuQuery;
import com.easymall.mappers.ProductInfoMapper;
import com.easymall.mappers.ProductPropertyValueMapper;
import com.easymall.mappers.ProductSkuMapper;
import com.easymall.mappers.RagQuestionMapper;
import com.easymall.entity.query.RagQuestionQuery;
import com.easymall.mappers.SearchSyncMapper;
import com.easymall.sync.SearchSyncService;
import com.easymall.sync.SearchSyncState;
import jakarta.annotation.Resource;
import com.easymall.observation.AiTrace;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.easymall.task.RagDocumentAssembler.DATA_TYPE;
import static com.easymall.task.RagDocumentAssembler.PRODUCT_ID;
import static com.easymall.task.RagDocumentAssembler.QUESTION_ID;
import static com.easymall.task.RagDocumentAssembler.SYNC_VERSION;

/**
 * 商品和 FAQ 的向量同步处理器。搜索 Worker 调用写入方法，AI 导购调用读取过滤方法。
 * 向量文档按版本保存。同步中断或新旧任务交错时，导购仍只使用 MySQL 已发布的当前版本。
 */
@Component
public class RagDataTask {
    private static final int EMBEDDING_BATCH = 10;
    private static final Set<String> NUMERIC_ID_TYPES = Set.of("long", "integer", "short", "byte", "unsigned_long");

    @Lazy
    @Resource
    private VectorStore vectorStore;
    @Value("${spring.ai.vectorstore.elasticsearch.index-name:easymall-index-vectorstore}")
    private String vectorIndex;
    @Value("${rag.vector.allow-legacy-documents:true}")
    private boolean allowLegacyDocuments = true;
    @Resource
    private SearchSyncService searchSyncService;
    @Resource
    private ProductInfoMapper<ProductInfo, ProductInfoQuery> productInfoMapper;
    @Resource
    private ProductPropertyValueMapper<ProductPropertyValue, ProductPropertyValueQuery> productPropertyValueMapper;
    @Resource
    private ProductSkuMapper<ProductSku, ProductSkuQuery> productSkuMapper;
    @Resource
    private RagQuestionMapper<RagQuestion, RagQuestionQuery> ragQuestionMapper;
    @Resource
    private SearchSyncMapper searchSyncMapper;

    /**
     * 上架商品生成商品和 SKU 向量，已下架或不存在的商品只清理旧文档。
     */
    public void syncProduct(TaskExecution task) {
        searchSyncService.synchronize(task, () -> {
            ProductInfo product = productInfoMapper.selectByProductId(task.bizKey());
            List<Document> documents = product != null && ProductStatusEnum.ON_SALE.getStatus().equals(product.getStatus())
                    ? productDocuments(product, task.bizVersion()) : List.of();
            // 写入向量数据库
            writeProjection(task, RagDataTypeEnum.PRODUCT, documents);
        });
    }

    /**
     * 将问题、相似问法和答案一起向量化。FAQ 被删除时，只保留清理步骤。
     */
    public void syncQuestion(TaskExecution task) {
        searchSyncService.synchronize(task, () -> {
            // 查询问题信息
            RagQuestion question = ragQuestionMapper.selectByQuestionId(Integer.valueOf(task.bizKey()));
            // 停用按删除投影处理。未来生效的条款先写入，读取端每次按当前时间核验。
            List<Document> documents = question == null || Integer.valueOf(0).equals(question.getEnabled())
                    ? List.of() : RagDocumentAssembler.faq(question, task.bizKey(), task.bizVersion());
            // 写入向量数据库
            writeProjection(task, RagDataTypeEnum.FAQ, documents);
        });
    }

    /**
     * 生成商品和 SKU 的向量文档。
     * @param product 商品信息
     * @param version 版本号
     * @return 向量文档列表
     */
    private List<Document> productDocuments(ProductInfo product, long version) {
        String productId = product.getProductId();
        var properties = new ProductPropertyValueQuery();
        properties.setProductId(productId);
        var skuQuery = new ProductSkuQuery();
        skuQuery.setProductId(productId);
        return RagDocumentAssembler.product(product, productPropertyValueMapper.selectList(properties),
                productSkuMapper.selectList(skuQuery), version);
    }

    /**
     * 向量写入处理器。写入失败时清理已写入的文档 ID。
     * @param task
     * @param type
     * @param documents
     */
    private void writeProjection(TaskExecution task, RagDataTypeEnum type, List<Document> documents) {
        try {
            // 批量写入向量数据库
            addBatches(task, documents);
            // 确认租约仍然有效
            task.requireActiveLease();
            // 删除向量数据库当中旧的向量文档
            removeOlder(task, type);
        } catch (RuntimeException failure) {
            retireSupersededWrites(task, documents, failure);
            throw failure;
        }
    }

    /**
     * 远程写入可能在租约到期后才返回。确认已有更高业务版本时，只补删本次生成的文档 ID。
     * 同版本的接管任务会复用这些 ID，因此该版本仍是最新时由接管任务续写。
     */
    private void retireSupersededWrites(TaskExecution task, List<Document> documents, RuntimeException failure) {
        if (documents.isEmpty() || task.leaseActive().getAsBoolean()) {
            return;
        }
        try {
            // 查询当前业务版本
            SearchSyncState current = searchSyncService.states(task.taskType(), List.of(task.bizKey())).get(task.bizKey());
            // 如果当前业务版本更高，则清理已写入的文档 ID
            if (current != null && current.requestedVersion() > task.bizVersion()) {
                vectorStore.delete(documents.stream().map(Document::getId).toList());
            }
        } catch (RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    /**
     * 批量写入向量数据库。
     * 每次最多写入 10 条。任一批失败就不发布整版，重试复用相同的文档 ID。
     * @param task 任务执行
     * @param documents 向量文档列表
     */
    private void addBatches(TaskExecution task, List<Document> documents) {
        // 一些向量模型每次最多嵌入 10 条。任一批失败就不发布整版，重试复用相同的文档 ID。
        for (int offset = 0; offset < documents.size(); offset += EMBEDDING_BATCH) {
            task.requireActiveLease();
            vectorStore.add(List.copyOf(documents.subList(offset, Math.min(offset + EMBEDDING_BATCH, documents.size()))));
        }
    }

    /**
     * 刷新 ES 索引，再按文档类型、业务 ID 和版本清理旧向量。
     * 例如商品 P100 正在同步第 3 版，本次只清理 P100 的无版本文档和第 1、2 版文档。
     * 第 3 版及更高版本都在本次清理范围之外。
     *
     * @param task 当前同步任务，bizKey 是业务 ID，bizVersion 是本次任务版本
     * @param type 商品或 FAQ，用于选择业务 ID 字段并限定文档类型
     */
    private void removeOlder(TaskExecution task, RagDataTypeEnum type) {
        ElasticsearchClient client = vectorStore.<ElasticsearchClient>getNativeClient().orElseThrow();
        try {
            // 先刷新，让 ES 查询看到刚写入的新旧文档。新版能否用于回答，仍由 MySQL 的发布状态决定。
            if (client.indices().refresh(request -> request.index(vectorIndex)).shards().failed().intValue() > 0) {
                throw new IllegalStateException("向量索引刷新未完成");
            }
            String typeField = "metadata." + DATA_TYPE;
            String idField = "metadata." + (type == RagDataTypeEnum.PRODUCT ? PRODUCT_ID : QUESTION_ID);
            // 根据实际映射选精确查询字段。开发索引的 questionId 是 long，文本映射通常用 .keyword。
            var fields = client.fieldCaps(request -> request.index(vectorIndex)
                    .fields(typeField, typeField + ".keyword", idField, idField + ".keyword"));
            Query typeFilter = exactTerm(fields, typeField, type.getType());
            Query idFilter = exactTerm(fields, idField, task.bizKey());
            if (typeFilter == null || idFilter == null) {
                // 新索引中可能还没有这一类对象的映射，例如首次同步就收到删除事件。
                return;
            }
            String versionField = "metadata." + SYNC_VERSION;
            // 早期向量文档还没有 syncVersion。已有版本的文档则按小于本次任务版本判断。
            Query missingVersion = Query.of(q -> q.bool(b -> b.mustNot(qry -> qry.exists(e -> e.field(versionField)))));
            Query olderVersion = Query.of(q -> q.range(r -> r.untyped(v -> v.field(versionField)
                    .lt(JsonData.of(task.bizVersion())))));
            // 两个 should 条件满足任意一个即可视为旧文档。外层三个 filter 必须同时满足。
            Query obsolete = Query.of(q -> q.bool(b -> b.minimumShouldMatch("1").should(olderVersion, missingVersion)));
            Query matchingObject = Query.of(q -> q.bool(b -> b.filter(typeFilter, idFilter, obsolete)));
            // 刷新和读取映射都需要时间。发送清理请求前，再确认当前 Worker 仍持有租约。
            task.requireActiveLease();
            var result = client.deleteByQuery(request -> request.index(vectorIndex).refresh(true).query(matchingObject));
            // 清理超时或出现失败时让同步任务报错，发布版本由成功完成的任务推进。
            if (Boolean.TRUE.equals(result.timedOut()) || !result.failures().isEmpty()) {
                throw new IllegalStateException("向量旧版本清理未完成");
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /**
     * 按索引的真实映射选择精确字段，兼容旧 FAQ 索引中的 long 与文本索引的 keyword。
     */
    private static Query exactTerm(FieldCapsResponse fields, String path, String value) {
        String keyword = path + ".keyword";
        if (hasSearchableType(fields, keyword, "keyword")) {
            return term(keyword, FieldValue.of(value));
        }
        if (hasSearchableType(fields, path, "keyword")) {
            return term(path, FieldValue.of(value));
        }
        if (NUMERIC_ID_TYPES.stream().anyMatch(type -> hasSearchableType(fields, path, type))) {
            return term(path, FieldValue.of(Long.parseLong(value)));
        }
        if (fields.fields().containsKey(path) || fields.fields().containsKey(keyword)) {
            throw new IllegalStateException("向量索引缺少可精确查询的字段：" + path);
        }
        return null;
    }

    /**
     * 检查字段是否存在且可搜索。
     * @param fields 索引字段映射
     * @param path 字段路径
     * @param type 字段类型
     * @return 字段是否存在且可搜索
     */
    private static boolean hasSearchableType(FieldCapsResponse fields, String path, String type) {
        var capability = fields.fields().getOrDefault(path, Map.of()).get(type);
        return capability != null && capability.searchable();
    }

    /**
     * 构建精确查询。
     * @param field 字段名
     * @param value 字段值
     * @return 精确查询
     */
    private static Query term(String field, FieldValue value) {
        return Query.of(query -> query.term(t -> t.field(field).value(value)));
    }

    /**
     * 过滤 ES 召回的文档，决定哪些内容可以交给模型。
     * 先核对业务对象当前是否可用，再比较文档的同步版本、MySQL 的请求版本和已发布版本。
     *
     * @param candidates ES 相似度查询返回的候选文档
     * @param type 本轮要使用的文档类型
     * @return 校验通过的文档，保留原始召回顺序
     */
    public List<Document> visibleDocuments(List<Document> candidates, RagDataTypeEnum type) {
        // 过滤 ES 召回的文档，决定哪些内容可以交给模型。
        var visible = filterDocuments(candidates, type);
        // 记录 ES 召回的文档数量和过滤后的文档数量
        AiTrace.current().index(type.name(), candidates == null ? 0 : candidates.size(), visible,
                doc -> key(doc, type == RagDataTypeEnum.PRODUCT), doc -> doc.getMetadata().get(SYNC_VERSION));
        return visible;
    }

    /**
     * 过滤 ES 召回的文档，决定哪些内容可以交给模型。
     * @param candidates ES 召回的文档列表
     * @param type 文档类型
     * @return 过滤后的文档列表
     */
    private List<Document> filterDocuments(List<Document> candidates, RagDataTypeEnum type) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        boolean products = type == RagDataTypeEnum.PRODUCT;
        // 同一商品可能命中多个 SKU 文档，先按业务 ID 去重，再一起查询 MySQL。
        List<String> keys = candidates.stream().map(doc -> key(doc, products))
                .filter(Objects::nonNull)
                .distinct().toList();
        if (keys.isEmpty()) {
            return List.of();
        }
        // 商品当前在售才可用。FAQ 仍能从知识库表查到才可用。
        Set<String> current;
        if (products) {
            var query = new ProductInfoQuery();
            query.setProductIdList(keys);
            query.setStatus(ProductStatusEnum.ON_SALE.getStatus());
            current = productInfoMapper.selectList(query).stream().map(ProductInfo::getProductId).collect(Collectors.toSet());
        } else {
            current = Set.copyOf(searchSyncMapper.existingQuestions(keys));
        }
        // 同一商品的关键词索引和向量索引各有版本。这里读取商品向量或 FAQ 向量的同步状态。
        String taskType = products ? SearchSyncService.PRODUCT_VECTOR : SearchSyncService.FAQ_VECTOR;
        Map<String, SearchSyncState> states = searchSyncService.states(taskType, keys);
        return candidates.stream().filter(doc -> {
            String objectKey = key(doc, products);
            // 逐条检查 ID、业务对象和文档类型，剩下的候选才能进入版本判断。
            if (objectKey == null || !current.contains(objectKey)
                    || !type.getType().equals(doc.getMetadata().get(DATA_TYPE))) {
                return false;
            }
            SearchSyncState state = states.get(objectKey);
            Object version = doc.getMetadata().get(SYNC_VERSION);
            // 查不到同步状态行时，只有开启兼容模式的无版本文档通过这一层检查。
            // 有状态行时，文档版本、请求版本、已发布版本必须三者相等。
            // 例如请求版本为 3、已发布版本为 2 时，旧版已失效，新版尚未发布，两版都被过滤。
            return state == null ? allowLegacyDocuments && version == null
                    : version instanceof Number number && number.longValue() == state.requestedVersion() && isPublished(state);
        }).toList();
    }

    /**
     * 复核会话历史或商品目录补充的候选。已有同步记录的商品，当前请求版本必须已经发布。
     * 没有同步记录的旧商品按兼容配置处理。实际在售状态和 SKU 条件由商品事实服务核对。
     *
     * @param productIds 待复核的候选商品 ID
     * @return 按原顺序保留的可用候选 ID
     */
    public List<String> publishedProductReferences(List<String> productIds) {
        if (productIds.isEmpty()) {
            return List.of();
        }
        Map<String, SearchSyncState> states = searchSyncService.states(SearchSyncService.PRODUCT_VECTOR, productIds);
        return productIds.stream().filter(id -> {
            SearchSyncState state = states.get(id);
            return state == null ? allowLegacyDocuments : isPublished(state);
        }).toList();
    }

    private static boolean isPublished(SearchSyncState state) {
        return state.publishedVersion() > 0 && state.publishedVersion() == state.requestedVersion();
    }

    /**
     * 从 ES 文档的 metadata 中取出 MySQL 业务 ID，供后续查业务表和同步状态表。
     * SKU 文档也使用所属商品的 productId。FAQ 文档使用 questionId，统一转成字符串。
     *
     * @param doc 向量数据库查询到的向量文档
     * @param products 为 true 时读取商品 ID，否则读取 FAQ ID
     * @return 合法的业务 ID，字段缺失或格式不符时返回 null
     */
    private static String key(Document doc, boolean products) {
        Object key = doc.getMetadata().get(products ? PRODUCT_ID : QUESTION_ID);
        if (products) {
            // 商品 ID 以非空字符串保存，按原值查询，包括其中可能存在的字母。
            return key instanceof String value && !value.isBlank() ? value : null;
        }
        // FAQ ID 可能在不同文档中读成字符串 "42" 或数值 42，两种情况都统一为 "42"。
        String value = key instanceof String text ? text : key instanceof Number number ? number.toString() : "";

        // FAQ ID 只接受首位非零的正整数，最多 10 位。其余格式不会进入批量查询。
        return value.matches("[1-9][0-9]{0,9}") ? value : null;
    }
}
