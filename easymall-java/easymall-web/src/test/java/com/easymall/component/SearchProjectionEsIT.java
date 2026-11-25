package com.easymall.component;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.easymall.commonent.EsSearchComponent;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.po.ProductPropertyValue;
import com.easymall.entity.po.ProductSku;
import com.easymall.entity.po.RagQuestion;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.entity.query.ProductPropertyValueQuery;
import com.easymall.entity.query.ProductSkuQuery;
import com.easymall.entity.vo.ProductInfoDTO;
import com.easymall.mappers.ProductInfoMapper;
import com.easymall.mappers.ProductPropertyValueMapper;
import com.easymall.mappers.ProductSkuMapper;
import com.easymall.mappers.RagQuestionMapper;
import com.easymall.mappers.SearchSyncMapper;
import com.easymall.sync.SearchSyncService;
import com.easymall.sync.SearchSyncState;
import com.easymall.task.RagDataTask;
import com.easymall.task.TaskExecution;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.elasticsearch.ElasticsearchVectorStore;
import org.springframework.ai.vectorstore.elasticsearch.ElasticsearchVectorStoreOptions;
import org.springframework.data.elasticsearch.client.ClientConfiguration;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchConfiguration;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchClients;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 仅用于测试。固定连接隔离 ES 端口，用真实 ES 验证写入、版本保护和向量清理，不调用真实 Embedding。 */
@EnabledIfSystemProperty(named = "search.es.integration", matches = "true")
class SearchProjectionEsIT {
    private static RestClient transport;
    private static ElasticsearchClient client;

    @BeforeAll
    static void connectIsolatedElasticsearch() throws IOException {
        transport = RestClient.builder(new HttpHost("127.0.0.1", 19200)).build();
        client = ElasticsearchClients.createImperative(transport);
        assertThat(client.info().clusterName()).isEqualTo("easymall-baseline");
    }

    @AfterAll
    static void closeTransport() throws IOException {
        if (transport != null) {
            transport.close();
        }
    }

    @Test
    void olderWritesCannotOverwriteUpdatedOrOffSaleProduct() {
        String key = "IT11B-" + UUID.randomUUID();
        var configuration = new ElasticsearchConfiguration() {
            @Override
            public ClientConfiguration clientConfiguration() {
                return ClientConfiguration.create("127.0.0.1:19200");
            }
        };
        var conversions = configuration.elasticsearchCustomConversions();
        var mapping = configuration.elasticsearchMappingContext(conversions);
        var converter = configuration.elasticsearchEntityMapper(mapping, conversions);
        var operations = new ElasticsearchTemplate(client, converter);
        var search = new EsSearchComponent();
        @SuppressWarnings("unchecked")
        ProductInfoMapper<ProductInfo, ProductInfoQuery> products = mock(ProductInfoMapper.class);
        var sync = mock(SearchSyncService.class);
        ReflectionTestUtils.setField(search, "elasticsearchOperations", operations);
        ReflectionTestUtils.setField(search, "productInfoMapper", products);
        ReflectionTestUtils.setField(search, "searchSyncService", sync);
        ProductInfo product = new ProductInfo();
        product.setProductId(key);
        product.setProductName("migrationtest");
        product.setStatus(ProductStatusEnum.ON_SALE.getStatus());
        product.setMinPrice(new BigDecimal("10.00"));
        when(products.selectByProductId(key)).thenReturn(product);
        when(products.selectList(any())).thenReturn(List.of(product));
        when(sync.states(SearchSyncService.PRODUCT_SEARCH, List.of(key)))
                .thenReturn(Map.of(key, new SearchSyncState(key, 2, 2)));

        search.writeProductVersion(key, 1);
        product.setProductName("projectiontest");
        search.writeProductVersion(key, 2);
        product.setProductName("lateoldwrite");
        search.writeProductVersion(key, 1);

        var stored = operations.get(key, ProductInfoDTO.class);
        assertThat(stored.getProductName()).isEqualTo("projectiontest");
        assertThat(stored.getSyncVersion()).isEqualTo(2);
        operations.indexOps(ProductInfoDTO.class).refresh();
        assertThat(search.searchProduct("projectiontest", null, null, null, null, 1).getList())
                .extracting(ProductInfoDTO::getProductId).contains(key);

        when(products.selectByProductId(key)).thenReturn(null);
        search.writeProductVersion(key, 3);
        when(products.selectByProductId(key)).thenReturn(product);
        search.writeProductVersion(key, 2);
        stored = operations.get(key, ProductInfoDTO.class);
        assertThat(stored.getProductName()).isNull();
        assertThat(stored.getSyncVersion()).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void faqCleanupSupportsNumericAndTextMappingsAndOnlyRetiresOlderDocuments(boolean numericId) throws IOException {
        String index = "it13-faq-" + UUID.randomUUID();
        client.indices().create(request -> request.index(index).mappings(mapping ->
                mapping.properties("metadata", field -> field.object(object ->
                        object.properties("questionId", property -> numericId
                                ? property.long_(number -> number)
                                : property.text(text -> text.fields("keyword", key -> key.keyword(k -> k))))))));
        put(index, "legacy", "42", null);
        put(index, "old", "42", 1L);
        put(index, "future", "42", 3L);
        put(index, "other", "142", 1L);
        client.index(request -> request.index(index).id("other-type")
                .document(Map.of("metadata", Map.of("dataType", "product", "questionId", "42"))));

        var sync = mock(SearchSyncService.class);
        var questions = mock(RagQuestionMapper.class);
        var mapper = mock(SearchSyncMapper.class);
        var store = vectorStore(index, false);
        var vectors = vectors(index, store, sync);
        ReflectionTestUtils.setField(vectors, "ragQuestionMapper", questions);
        ReflectionTestUtils.setField(vectors, "searchSyncMapper", mapper);
        when(mapper.existingQuestions(any())).thenReturn(List.of("42"));
        when(sync.states(SearchSyncService.FAQ_VECTOR, List.of("42", "142")))
                .thenReturn(Map.of("42", new SearchSyncState("42", 2, 2)));
        when(questions.selectByQuestionId(42)).thenReturn(question("新版本的答案"));

        vectors.syncQuestion(task(SearchSyncService.FAQ_VECTOR, "42", 2));
        assertThat(documentIds(index)).containsExactlyInAnyOrder("faq:42:2", "future", "other", "other-type");

        var candidates = List.of(vector("legacy", "42", null), vector("old", "42", 1L),
                new Document("current", "新版本的答案", metadata(numericId ? 42L : "42", 2L)),
                vector("future", "42", 3L), vector("other", "142", 1L));
        assertThat(vectors.visibleDocuments(candidates, RagDataTypeEnum.FAQ))
                .extracting(Document::getId).containsExactly("current");

        when(questions.selectByQuestionId(42)).thenReturn(null);
        when(mapper.existingQuestions(any())).thenReturn(List.of());
        vectors.syncQuestion(task(SearchSyncService.FAQ_VECTOR, "42", 4));
        assertThat(documentIds(index)).containsExactlyInAnyOrder("other", "other-type");
        assertThat(vectors.visibleDocuments(candidates, RagDataTypeEnum.FAQ)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void productProjectionIsSearchableAndReplacesRemovedSkuOnEditAndOffSale() throws IOException {
        String index = "it13-product-" + UUID.randomUUID();
        var sync = mock(SearchSyncService.class);
        var store = vectorStore(index, true);
        var vectors = vectors(index, store, sync);
        ProductInfoMapper<ProductInfo, ProductInfoQuery> products = mock(ProductInfoMapper.class);
        ProductPropertyValueMapper<ProductPropertyValue, ProductPropertyValueQuery> properties = mock(ProductPropertyValueMapper.class);
        ProductSkuMapper<ProductSku, ProductSkuQuery> skus = mock(ProductSkuMapper.class);
        ReflectionTestUtils.setField(vectors, "productInfoMapper", products);
        ReflectionTestUtils.setField(vectors, "productPropertyValueMapper", properties);
        ReflectionTestUtils.setField(vectors, "productSkuMapper", skus);
        String productId = "synthetic-product";
        ProductInfo product = new ProductInfo();
        product.setProductId(productId);
        product.setProductName("蓝牙耳机");
        product.setProductDesc("适合居家办公。 ![图片](https://example.invalid/image.png)");
        product.setStatus(ProductStatusEnum.ON_SALE.getStatus());
        when(products.selectByProductId(productId)).thenReturn(product);
        when(products.selectList(any())).thenReturn(List.of(product));
        when(properties.selectList(any())).thenReturn(List.of(property("red", "红色"), property("blue", "蓝色")));
        when(skus.selectList(any())).thenReturn(List.of(sku("red"), sku("blue")));
        AtomicLong publishedVersion = new AtomicLong(1);
        when(sync.states(SearchSyncService.PRODUCT_VECTOR, List.of(productId))).thenAnswer(call ->
                Map.of(productId, new SearchSyncState(productId, publishedVersion.get(), publishedVersion.get())));
        SearchRequest search = SearchRequest.builder().query("耳机").topK(10).build();

        vectors.syncProduct(task(SearchSyncService.PRODUCT_VECTOR, productId, 1));
        List<Document> first = vectors.visibleDocuments(store.similaritySearch(search), RagDataTypeEnum.PRODUCT);
        assertThat(first).hasSize(3).allSatisfy(doc -> assertThat(doc.getText()).contains("居家办公").doesNotContain("https://"));
        assertThat(first.stream().map(doc -> doc.getMetadata().get("skuHash")).filter(java.util.Objects::nonNull).toList())
                .containsExactlyInAnyOrder("red", "blue");

        product.setProductName("办公耳机");
        when(skus.selectList(any())).thenReturn(List.of(sku("blue")));
        vectors.syncProduct(task(SearchSyncService.PRODUCT_VECTOR, productId, 2));
        vectors.syncProduct(task(SearchSyncService.PRODUCT_VECTOR, productId, 2));
        publishedVersion.set(2);
        assertThat(documentIds(index)).containsExactlyInAnyOrder("product:synthetic-product:2", "product:synthetic-product:2:blue");
        assertThat(vectors.visibleDocuments(store.similaritySearch(search), RagDataTypeEnum.PRODUCT))
                .hasSize(2).allSatisfy(doc -> assertThat(doc.getText()).contains("办公耳机").doesNotContain("红色"));

        product.setStatus(ProductStatusEnum.OFF_SALE.getStatus());
        vectors.syncProduct(task(SearchSyncService.PRODUCT_VECTOR, productId, 3));
        assertThat(documentIds(index)).isEmpty();
    }

    @Test
    void lateVectorWriteWithExpiredLeaseRetiresItsOwnVersion() throws IOException {
        String index = "it13-lease-" + UUID.randomUUID();
        var persisted = vectorStore(index, true);
        var store = mock(VectorStore.class);
        when(store.getNativeClient()).thenReturn(Optional.of(client));
        var sync = mock(SearchSyncService.class);
        var vectors = vectors(index, store, sync);
        var questions = mock(RagQuestionMapper.class);
        ReflectionTestUtils.setField(vectors, "ragQuestionMapper", questions);
        when(questions.selectByQuestionId(42)).thenReturn(question("旧答案"), question("新答案"));
        when(sync.states(SearchSyncService.FAQ_VECTOR, List.of("42")))
                .thenReturn(Map.of("42", new SearchSyncState("42", 2, 2)));
        AtomicBoolean oldLease = new AtomicBoolean(true);
        doAnswer(call -> {
            List<Document> documents = call.getArgument(0);
            if (documents.getFirst().getId().endsWith(":1")) {
                oldLease.set(false);
                vectors.syncQuestion(task(SearchSyncService.FAQ_VECTOR, "42", 2));
            }
            persisted.add(documents);
            return null;
        }).when(store).add(anyList());
        doAnswer(call -> {
            persisted.delete(call.<List<String>>getArgument(0));
            return null;
        }).when(store).delete(anyList());

        var old = new TaskExecution("old", SearchSyncService.FAQ_VECTOR, "42", 1, "{}", 1, oldLease::get);
        assertThatThrownBy(() -> vectors.syncQuestion(old)).isInstanceOf(TaskExecution.LeaseLostException.class);
        client.indices().refresh(request -> request.index(index));
        assertThat(documentIds(index)).containsExactly("faq:42:2");
    }

    private RagDataTask vectors(String index, VectorStore store, SearchSyncService sync) {
        var vectors = new RagDataTask();
        ReflectionTestUtils.setField(vectors, "vectorStore", store);
        ReflectionTestUtils.setField(vectors, "vectorIndex", index);
        ReflectionTestUtils.setField(vectors, "searchSyncService", sync);
        doAnswer(call -> {
            call.getArgument(1, Runnable.class).run();
            return null;
        }).when(sync).synchronize(any(), any());
        return vectors;
    }

    private VectorStore vectorStore(String index, boolean initialize) {
        var embedding = mock(EmbeddingModel.class);
        when(embedding.embed(anyList(), any(EmbeddingOptions.class), any(BatchingStrategy.class)))
                .thenAnswer(call -> IntStream.range(0, call.<List<Document>>getArgument(0).size())
                        .mapToObj(ignored -> new float[]{1, 0, 0}).toList());
        when(embedding.embed(any(String.class))).thenReturn(new float[]{1, 0, 0});
        var options = new ElasticsearchVectorStoreOptions();
        options.setIndexName(index);
        options.setDimensions(3);
        var store = ElasticsearchVectorStore.builder(transport, embedding)
                .options(options).initializeSchema(initialize).build();
        store.afterPropertiesSet();
        return store;
    }

    private List<String> documentIds(String index) throws IOException {
        return client.search(request -> request.index(index).size(100), Object.class)
                .hits().hits().stream().map(hit -> hit.id()).toList();
    }

    private static TaskExecution task(String type, String key, long version) {
        return new TaskExecution("test", type, key, version, "{}", 1, () -> true);
    }

    private static RagQuestion question(String answer) {
        var question = new RagQuestion();
        question.setQuestion("合成 FAQ");
        question.setAnswer(answer);
        return question;
    }

    private static ProductPropertyValue property(String id, String value) {
        var property = new ProductPropertyValue();
        property.setPropertyValueId(id);
        property.setPropertyName("颜色");
        property.setPropertyValue(value);
        return property;
    }

    private static ProductSku sku(String id) {
        var sku = new ProductSku();
        sku.setPropertyValueIdHash(id);
        sku.setPropertyValueIds(id);
        return sku;
    }

    private void put(String index, String id, String question, Long version) throws IOException {
        client.index(request -> request.index(index).id(id).document(Map.of("metadata", metadata(question, version))));
    }

    private Document vector(String id, String question, Long version) {
        return new Document(id, "Synthetic FAQ", metadata(question, version));
    }

    private Map<String, Object> metadata(Object question, Long version) {
        return version == null ? Map.of("dataType", "faq", "questionId", question)
                : Map.of("dataType", "faq", "questionId", question, "syncVersion", version);
    }
}

