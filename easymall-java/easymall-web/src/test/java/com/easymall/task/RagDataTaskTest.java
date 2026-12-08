package com.easymall.task;

import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.po.ProductSku;
import com.easymall.mappers.ProductInfoMapper;
import com.easymall.mappers.ProductPropertyValueMapper;
import com.easymall.mappers.ProductSkuMapper;
import com.easymall.mappers.SearchSyncMapper;
import com.easymall.sync.SearchSyncService;
import com.easymall.sync.SearchSyncState;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 覆盖分批写入失败和存量迁移期间的读取规则。 */
class RagDataTaskTest {
    @Test
    void previousRecommendationsStillNeedCurrentPublishedVersions() {
        var vectors = new RagDataTask();
        var sync = mock(SearchSyncService.class);
        ReflectionTestUtils.setField(vectors, "searchSyncService", sync);
        List<String> ids = List.of("current", "pending", "unpublished", "legacy");
        when(sync.states(SearchSyncService.PRODUCT_VECTOR, ids)).thenReturn(Map.of(
                "current", new SearchSyncState("current", 2, 2),
                "pending", new SearchSyncState("pending", 3, 2),
                "unpublished", new SearchSyncState("unpublished", 0, 0)));

        assertThat(vectors.publishedProductReferences(ids)).containsExactly("current", "legacy");
        ReflectionTestUtils.setField(vectors, "allowLegacyDocuments", false);
        assertThat(vectors.publishedProductReferences(ids)).containsExactly("current");
    }

    @Test
    @SuppressWarnings("unchecked")
    void secondBatchFailureStopsBeforeCleanupAndExposesNeitherVersion() {
        var vectors = new RagDataTask();
        var store = mock(VectorStore.class);
        var sync = mock(SearchSyncService.class);
        ProductInfoMapper<ProductInfo, ?> products = mock(ProductInfoMapper.class);
        var properties = mock(ProductPropertyValueMapper.class);
        var skus = mock(ProductSkuMapper.class);
        ReflectionTestUtils.setField(vectors, "vectorStore", store);
        ReflectionTestUtils.setField(vectors, "searchSyncService", sync);
        ReflectionTestUtils.setField(vectors, "productInfoMapper", products);
        ReflectionTestUtils.setField(vectors, "productPropertyValueMapper", properties);
        ReflectionTestUtils.setField(vectors, "productSkuMapper", skus);
        var product = new ProductInfo();
        product.setProductId("P1");
        product.setProductName("测试商品");
        product.setStatus(ProductStatusEnum.ON_SALE.getStatus());
        when(products.selectByProductId("P1")).thenReturn(product);
        when(products.selectList(any())).thenReturn(List.of(product));
        when(properties.selectList(any())).thenReturn(List.of());
        when(skus.selectList(any())).thenReturn(IntStream.rangeClosed(1, 11).mapToObj(id -> {
            var sku = new ProductSku();
            sku.setPropertyValueIdHash("sku-" + id);
            return sku;
        }).toList());
        when(sync.states(SearchSyncService.PRODUCT_VECTOR, List.of("P1")))
                .thenReturn(Map.of("P1", new SearchSyncState("P1", 2, 1)));
        doAnswer(call -> {
            call.getArgument(1, Runnable.class).run();
            return null;
        }).when(sync).synchronize(any(), any());
        doNothing().doThrow(new IllegalStateException("synthetic embedding failure")).when(store).add(anyList());

        var task = new TaskExecution("test", SearchSyncService.PRODUCT_VECTOR, "P1", 2, "{}", 1, () -> true);
        assertThatThrownBy(() -> vectors.syncProduct(task)).hasMessage("synthetic embedding failure");
        verify(store, never()).getNativeClient();
        verify(store, never()).delete(anyList());
        var oldDocument = new Document("旧文档", Map.of("dataType", "product", "productId", "P1", "syncVersion", 1));
        var partialDocument = new Document("未完成的新文档", Map.of("dataType", "product", "productId", "P1", "syncVersion", 2));
        assertThat(vectors.visibleDocuments(List.of(oldDocument, partialDocument), RagDataTypeEnum.PRODUCT)).isEmpty();
    }

    @Test
    void strictModeOnlyAcceptsPublishedDocumentsAndNormalizesFaqIdentifiers() {
        var vectors = new RagDataTask();
        var sync = mock(SearchSyncService.class);
        var mapper = mock(SearchSyncMapper.class);
        ReflectionTestUtils.setField(vectors, "searchSyncService", sync);
        ReflectionTestUtils.setField(vectors, "searchSyncMapper", mapper);
        when(mapper.existingQuestions(List.of("42", "43"))).thenReturn(List.of("42", "43"));
        when(sync.states(SearchSyncService.FAQ_VECTOR, List.of("42", "43")))
                .thenReturn(Map.of("43", new SearchSyncState("43", 2, 2)));
        var legacy = new Document("legacy", "兼容旧数据", Map.of("dataType", "faq", "questionId", 42L));
        var current = new Document("current", "已发布", Map.of("dataType", "faq", "questionId", "43", "syncVersion", 2));
        assertThat(vectors.visibleDocuments(List.of(legacy, current), RagDataTypeEnum.FAQ))
                .extracting(Document::getId).containsExactly("legacy", "current");
        ReflectionTestUtils.setField(vectors, "allowLegacyDocuments", false);
        assertThat(vectors.visibleDocuments(List.of(legacy, current), RagDataTypeEnum.FAQ))
                .extracting(Document::getId).containsExactly("current");
    }
}
