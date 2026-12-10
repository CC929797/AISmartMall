package com.easymall.component;

import com.easymall.commonent.EsSearchComponent;
import com.easymall.commonent.RedisComponent;
import com.easymall.component.shopping.RequirementExtractor;
import com.easymall.configuration.AiExecutionProperties;
import com.easymall.configuration.ShoppingSearchProperties;
import com.easymall.configuration.ShoppingSearchProperties.RetrievalMode;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.po.ProductPropertyValue;
import com.easymall.entity.po.ProductSku;
import com.easymall.entity.po.SysCategory;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.entity.query.ProductPropertyValueQuery;
import com.easymall.entity.query.ShoppingSkuPhraseQuery;
import com.easymall.entity.query.ShoppingSkuQuery;
import com.easymall.entity.query.SysCategoryQuery;
import com.easymall.mappers.ProductPropertyValueMapper;
import com.easymall.service.AgentMessageService;
import com.easymall.service.AiConversationService;
import com.easymall.service.AiStageRunner;
import com.easymall.service.AiTaskRegistry.Execution;
import com.easymall.service.OrderInfoService;
import com.easymall.service.ProductFactService;
import com.easymall.service.ProductInfoService;
import com.easymall.service.ProductSearchService;
import com.easymall.service.ProductSkuService;
import com.easymall.service.SysCategoryService;
import com.easymall.task.RagDataTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 使用模拟模型和向量库验证意图解析、商品筛选以及历史上下文边界。 */
class ChatResponseBoundaryTest {
    private final ChatComponent component = new ChatComponent();
    private final ChatClient client = mock(ChatClient.class);
    private final ChatClient.ChatClientRequestSpec request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
    private final ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);
    private final ChatClient.StreamResponseSpec stream = mock(ChatClient.StreamResponseSpec.class);
    private final AgentMessageService messages = mock(AgentMessageService.class);
    private final VectorStore vectors = mock(VectorStore.class);
    private final EsSearchComponent keywords = mock(EsSearchComponent.class);
    private final RagDataTask rag = mock(RagDataTask.class);
    private final ProductInfoService products = mock(ProductInfoService.class);
    private final ProductSkuService skus = mock(ProductSkuService.class);
    private final SysCategoryService categories = mock(SysCategoryService.class);
    @SuppressWarnings("unchecked")
    private final ProductPropertyValueMapper<ProductPropertyValue, ProductPropertyValueQuery> properties = mock(ProductPropertyValueMapper.class);
    private final OrderInfoService orders = mock(OrderInfoService.class);
    private final AgentMessage message = new AgentMessage();
    private final Execution execution = mock(Execution.class);
    private final AiConversationService conversations = mock(AiConversationService.class);
    private final AiExecutionProperties limits = new AiExecutionProperties();
    private final ShoppingSearchProperties shoppingSearch = new ShoppingSearchProperties();
    private final AiStageRunner stages = new AiStageRunner(conversations, limits);

    @BeforeEach
    void setUp() {
        when(conversations.isExecutionActive(message)).thenReturn(true);
        ReflectionTestUtils.setField(component, "stages", stages);
        ReflectionTestUtils.setField(component, "limits", limits);
        ReflectionTestUtils.setField(component, "chatClient", client);
        ReflectionTestUtils.setField(component, "redisComponent", mock(RedisComponent.class));
        ReflectionTestUtils.setField(component, "historyContext", new AiHistoryContext(messages, products, orders, 2048));
        ReflectionTestUtils.setField(component, "vectorStore", vectors);
        ReflectionTestUtils.setField(component, "ragDataTask", rag);
        ProductFactService factService = new ProductFactService(products, skus, properties, categories);
        ReflectionTestUtils.setField(component, "productFacts", factService);
        // 原来的一组边界用例继续验证向量模式。混合用例显式选择另一种模式，并复用同一套事实校验。
        shoppingSearch.setRetrievalMode(RetrievalMode.VECTOR);
        ReflectionTestUtils.setField(component, null, shoppingSearch, ShoppingSearchProperties.class);
        ReflectionTestUtils.setField(component, null,
                new ProductSearchService(keywords, vectors, rag, factService, shoppingSearch), ProductSearchService.class);
        ReflectionTestUtils.setField(component, "orderInfoService", orders);
        when(client.prompt()).thenReturn(request);
        when(request.call()).thenReturn(call);
        when(request.stream()).thenReturn(stream);
        when(messages.findListByParam(any())).thenReturn(List.of());
        message.setUserId("INPUT00001");
        message.setMessageId(123);
        message.setConversationId("3a01f379-f981-4abb-a17f-4fcd91593ffc");
        message.setUserMessage("synthetic");
        message.setExecutionDeadlineAt(Date.from(Instant.now().plusSeconds(30)));
    }

    @AfterEach
    void stopWorkers() {
        stages.close();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"null", "not json", "{\"intent\":\"GLOBAL\"}", "{\"intent\":null}", "{\"intent\":\"CHAT\"} []"})
    void malformedIntentStopsBeforeRetrieval(String body) {
        when(call.content()).thenReturn(body);
        assertThatThrownBy(() -> component.answer(message, execution, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("INVALID_INTENT_RESPONSE");
        verifyNoInteractions(vectors, products, orders);
    }

    @Test
    void emptyProductRetrievalIsASuccessfulEmptyCardWithoutASecondModelCall() {
        when(call.content()).thenReturn("{\"intent\":\"product_search\"}");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT))).thenReturn(List.of());
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizType()).isEqualTo("product_search");
        assertThat(answer.text()).isEqualTo("[]");
        verify(call).content();
        verifyNoInteractions(products);
    }

    @Test
    void hybridRecoversTheExactModelFromKeywordsWhenVectorMissesIt() {
        shoppingSearch.setRetrievalMode(RetrievalMode.HYBRID);
        message.setUserMessage("找 Dev14 笔记本");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"data\":\"Dev14\"}");
        when(keywords.retrieveForShopping(anyList(), anyInt())).thenReturn(List.of("TARGET", "OTHER"));
        retrieved("OTHER");
        when(products.findListByParam(any())).thenReturn(List.of(product("OTHER", "星桥 Dev140 笔记本", ""),
                product("TARGET", "星桥 Dev14 笔记本", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("TARGET", "DEV14", "4699", 2)));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"TARGET\"]");
        assertThat(answer.text()).contains("DEV14", "\"price\":4699");
        verify(keywords).retrieveForShopping(argThat(terms -> terms.contains("dev14")), anyInt());
        verify(call).content();
    }

    @Test
    void hybridKeepsTravelRecommendationsSupportedByProductFacts() {
        shoppingSearch.setRetrievalMode(RetrievalMode.HYBRID);
        message.setUserMessage("出差每天背电脑，推荐一台轻便笔记本。");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"purpose\":\"出差\"}}");
        when(keywords.retrieveForShopping(anyList(), anyInt())).thenReturn(List.of("DUO", "AIR"));
        retrieved("DUO", "AIR");
        when(products.findListByParam(any())).thenReturn(List.of(product("DUO", "云杉 Duo14 笔记本", "适合远程办公"),
                product("AIR", "星桥 Air13 笔记本", "13 英寸轻薄笔记本，重量 1.15 千克，适合出差")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("DUO", "DUO16", "6299", 5), sku("AIR", "AIR16", "4299", 12)));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"AIR\"]");
        assertThat(answer.text()).contains("商品资料注明「出差、轻薄」");
        verify(call).content();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void hybridSeparatesUnavailableRetrievalFromVerifiedResults(boolean keywordHasResult) {
        shoppingSearch.setRetrievalMode(RetrievalMode.HYBRID);
        message.setUserMessage("帮我找牛肉");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"data\":\"牛肉\"}");
        when(vectors.similaritySearch(any(SearchRequest.class))).thenThrow(new IllegalStateException("vector unavailable"));
        when(keywords.retrieveForShopping(anyList(), anyInt())).thenReturn(keywordHasResult ? List.of("BEEF") : List.of());
        when(products.findListByParam(any())).thenReturn(List.of(product("BEEF", "风干牛肉干", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("BEEF", "JERKY", "35.90", 12)));

        if (keywordHasResult) {
            assertThat(component.answer(message, execution, ignored -> {}).block().bizData()).isEqualTo("[\"BEEF\"]");
        } else {
            assertThatThrownBy(() -> component.answer(message, execution, ignored -> {}).block())
                    .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("RETRIEVAL_FAILED");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stockRequirementKeepsProductRecallAndUsesActualSkuAvailability(boolean inStock) {
        message.setUserMessage("帮我找有货的牛肉");
        // 模拟模型把同一条库存要求分别塞进品类、用途和规格，验证这些字段不会误筛掉正确商品。
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","data":"牛肉","shopping":{
                    "category":"有货的牛肉","purpose":"有货","property":"库存状态","value":"有货"}}
                """);
        var document = new Document("正宗风干牛肉干", Map.of("productId", "BEEF"));
        // 两个用例用同一句检索词命中同一件商品，只有 SKU 的实际库存不同。
        when(vectors.similaritySearch(any(SearchRequest.class))).thenAnswer(invocation -> {
            SearchRequest query = invocation.getArgument(0);
            return "帮我找牛肉".equals(query.getQuery()) ? List.of(document) : List.of();
        });
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT))).thenAnswer(invocation -> invocation.getArgument(0));
        when(products.findListByParam(any())).thenReturn(List.of(product("BEEF", "正宗风干牛肉干", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("BEEF", "JERKY", "35.90", inStock ? 21 : 0)));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizType()).isEqualTo("product_search");
        verify(skus).findListByParam(argThat(query -> query.getProductIdList().equals(List.of("BEEF"))));
        verify(call).content();
        if (inStock) {
            assertThat(answer.bizData()).isEqualTo("[\"BEEF\"]");
            assertThat(answer.text()).contains("\"propertyValueIdHash\":\"JERKY\"", "\"price\":35.90", "所选规格有货");
        } else {
            assertThat(answer.text()).isEqualTo("[]");
        }
    }

    @Test
    void productSelectionReceivesOtherRequirementsWithoutRepeatingTheInventoryCheck() {
        message.setUserMessage("只找有货的牛肉，不需要替代款");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"data\":\"有货的牛肉\"}", "[]");
        retrieved("BEEF");
        when(products.findListByParam(any())).thenReturn(List.of(product("BEEF", "正宗风干牛肉干", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("BEEF", "JERKY", "35.90", 21)));

        component.answer(message, execution, ignored -> {}).block();

        // 召回和二次筛选都去掉库存词，同时保留用户写下的「不需要替代款」。
        verify(vectors).similaritySearch(argThat((SearchRequest query) -> query.getQuery().equals("只找牛肉，不需要替代款")));
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(request).user(prompt.capture());
        assertThat(prompt.getValue()).contains("只找牛肉，不需要替代款", "检索关键词：牛肉").doesNotContain("有货的牛肉");
    }

    @ParameterizedTest
    @CsvSource(value = {
            "帮我找绿色的XL码的衣服|GREENXL",
            "帮我找绿色的XXL码的服装|GREEN2XL",
            "帮我找绿色的2XL毛衣|GREEN2XL",
            "帮我找绿色的Xl的毛衣|GREENXL",
            "帮我找XL码的衣服|GREENXL"
    }, delimiter = '|')
    void clothingSizeAndColorAreMatchedOnOneSku(String question, String expectedSku) {
        message.setUserMessage(question);
        // 模拟模型把尺码误填成型号和尺寸，颜色仍由代码从原话补足。
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"model\":\"XL码\",\"property\":\"尺寸\",\"value\":\"XL码\"}}");
        retrieved("SWEATER", "BOOT");
        mockClothingCategories();
        ProductInfo sweater = catalogProduct("SWEATER", "女大童加绒加厚毛衣", "WOMEN");
        ProductInfo boot = catalogProduct("BOOT", "绿色高筒靴", "SHOES");
        when(products.findListByParam(any())).thenReturn(List.of(sweater, boot));
        // 放入绿色 2XL、红色 XL 和同为服装鞋帽的靴子，分别验证尺码、颜色和分类边界。
        when(skus.findListByParam(any())).thenReturn(List.of(
                clothingSku("SWEATER", "GREEN2XL", "GREEN", "2XL", "39.90"),
                clothingSku("SWEATER", "GREENXL", "GREEN", "XL", "39.90"),
                clothingSku("SWEATER", "REDXL", "RED", "XL", "29.90"),
                clothingSku("BOOT", "BOOTXL", "GREEN", "XL", "29.90")));
        when(properties.selectList(any())).thenReturn(List.of(
                catalogProperty("SWEATER", "GREEN", "颜色", "绿色"), catalogProperty("SWEATER", "RED", "颜色", "红色"),
                catalogProperty("SWEATER", "XL", "尺码", "XL"), catalogProperty("SWEATER", "2XL", "尺码", "2XL"),
                catalogProperty("BOOT", "GREEN", "颜色", "绿色"), catalogProperty("BOOT", "XL", "尺码", "XL")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"SWEATER\"]");
        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"" + expectedSku + "\"", "\"price\":39.90");
        // 向量召回只看到商品相关文本，尺码是否满足由返回卡片里的实际 SKU 验证。
        verify(vectors).similaritySearch(argThat((SearchRequest query) -> !query.getQuery().toLowerCase(java.util.Locale.ROOT).contains("xl")));
        verify(call).content();
    }

    @Test
    void qualifiedClothingSearchFallsBackToPublishedCatalogProducts() {
        message.setUserMessage("帮我找一下绿色的XL码的衣服");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        // 模拟向量召回为空。标题只含「毛衣」，目录需要按「女装」提供候选。
        retrieved();
        mockClothingCategories();
        ProductInfo sweater = catalogProduct("SWEATER", "女大童加绒加厚毛衣", "WOMEN");
        ProductInfo oldProduct = catalogProduct("PENDING", "未发布毛衣", "WOMEN");
        when(products.findListByParam(any())).thenAnswer(invocation -> {
            ProductInfoQuery query = invocation.getArgument(0);
            if ("WOMEN".equals(query.getCategoryId())) {
                return List.of(sweater, oldProduct);
            }
            return List.of("SWEATER").equals(query.getProductIdList()) ? List.of(sweater) : List.of();
        });
        // 目录查出了两件商品，其中只有已发布的一件可以继续查规格。
        when(rag.publishedProductReferences(List.of("SWEATER", "PENDING"))).thenReturn(List.of("SWEATER"));
        when(skus.findListByParam(any())).thenReturn(List.of(clothingSku("SWEATER", "GREENXL", "GREEN", "XL", "39.90")));
        when(properties.selectList(any())).thenReturn(List.of(
                catalogProperty("SWEATER", "GREEN", "颜色", "绿色"), catalogProperty("SWEATER", "XL", "尺码", "XL")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"SWEATER\"]");
        assertThat(answer.text()).contains("GREENXL");
        verify(call).content();
    }

    @ParameterizedTest
    @CsvSource(value = {
            "找女装|女装",
            "帮我找女装|女装",
            "帮我找一下女装|女装",
            "我想要女装|女装",
            "我想要男装|男装",
            "找男装。|男装",
            "找一下男装|男装",
            "帮我找一下男装|男装",
            "推荐厨具|厨具",
            "推荐 一下 厨具|厨具",
            "帮我找衣服|女装"
    }, delimiter = '|')
    void plainCatalogSearchReturnsAllEligibleItemsUpToTheCardLimit(String question, String catalogName) {
        message.setUserMessage(question);
        // 本地词表之外的「厨具」也从数据库解析。候选商品标题无需包含分类名。
        var category = new SysCategory();
        category.setCategoryId("CATALOG");
        when(categories.findListByParam(any())).thenAnswer(invocation -> {
            SysCategoryQuery query = invocation.getArgument(0);
            return catalogName.equals(query.getCategoryName()) ? List.of(category) : List.of();
        });
        var first = catalogProduct("P1", "商品一", "CATALOG");
        var second = catalogProduct("P2", "商品二", "CATALOG");
        var third = catalogProduct("P3", "商品三", "CHILD");
        third.setpCategoryId("CATALOG");
        var pending = catalogProduct("P4", "尚未发布的商品", "CATALOG");
        List<String> published = List.of("P1", "P2", "P3");
        when(products.findListByParam(any())).thenAnswer(invocation -> {
            ProductInfoQuery query = invocation.getArgument(0);
            if ("CATALOG".equals(query.getCategoryId())) {
                assertThat(query.getStatus()).isEqualTo(ProductStatusEnum.ON_SALE.getStatus());
                return List.of(first, second, pending);
            }
            if ("CATALOG".equals(query.getpCategoryId())) {
                return List.of(third);
            }
            return published.equals(query.getProductIdList()) ? List.of(first, second, third) : List.of();
        });
        when(rag.publishedProductReferences(List.of("P1", "P2", "P4", "P3"))).thenReturn(published);
        when(skus.findListByParam(any())).thenReturn(List.of(
                sku("P1", "SKU1", "39.90", 12), sku("P2", "SKU2", "49.90", 3), sku("P3", "SKU3", "79.90", 6)));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizType()).isEqualTo("product_search");
        assertThat(answer.bizData()).isEqualTo("[\"P1\",\"P2\",\"P3\"]");
        assertThat(answer.text()).contains("SKU1", "SKU2", "SKU3");
        verifyNoInteractions(client, vectors);
    }

    @Test
    void knownCatalogWithoutProductsReturnsEmptyCardsWithoutSemanticSearch() {
        message.setUserMessage("帮我找女装");
        mockClothingCategories();

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizType()).isEqualTo("product_search");
        assertThat(answer.text()).isEqualTo("[]");
        verifyNoInteractions(client, vectors, skus);
    }

    @ParameterizedTest
    @CsvSource(value = {
            "我想要粉钻款项链|项链|粉钻款|颜色|粉钻款",
            "小猫款|项链|小猫款|颜色|小猫款",
            "我想要颜色分类为冷杉红栗的口红|口红|冷杉红栗|颜色分类|#03冷杉红栗 ⭐【NEW】冰透红茶冻",
            "我想要红茶冻的口红|口红|红茶冻|颜色分类|#03冷杉红栗 ⭐【NEW】冰透红茶冻"
    }, delimiter = '|')
    void catalogSkuLookupFindsNamedVariantsWithoutDependingOnSemanticRecall(String question, String subject,
                                                                            String fragment, String property, String fullValue) {
        message.setUserMessage(question);
        when(properties.selectShoppingProductIds(any())).thenReturn(List.of("P1", "PENDING"));
        when(rag.publishedProductReferences(List.of("P1", "PENDING"))).thenReturn(List.of("P1"));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "目录中的" + subject, "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "OTHER", "9.90", 4), sku("P1", "EXACT", "59.90", 8)));
        when(properties.selectList(any())).thenReturn(List.of(specification("P1", "OTHER", property, "常规款"),
                specification("P1", "EXACT", property, fullValue)));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"P1\"]");
        assertThat(answer.text()).contains("EXACT", fullValue, "59.90").doesNotContain("OTHER", "PENDING");
        var query = ArgumentCaptor.forClass(ShoppingSkuQuery.class);
        verify(properties).selectShoppingProductIds(query.capture());
        assertThat(query.getValue().attributes()).singleElement().satisfies(attribute -> {
            assertThat(attribute.values()).containsExactly(fragment);
            assertThat(attribute.fragment()).isTrue();
            assertThat(attribute.names()).containsExactlyElementsOf(question.contains("颜色分类") ? List.of("颜色", "颜色分类") : List.of());
        });
        assertThat(query.getValue().titleTerms()).containsExactlyElementsOf(question.equals("小猫款") ? List.of() : List.of(subject));
        verifyNoInteractions(client, vectors, keywords);
    }

    @Test
    void explicitlyRequestedColorFragmentCannotMatchUnderAnUnrelatedProperty() {
        message.setUserMessage("我想要颜色分类为冷杉红栗的口红");
        when(properties.selectShoppingProductIds(any())).thenReturn(List.of("P1"));
        when(rag.publishedProductReferences(List.of("P1"))).thenReturn(List.of("P1"));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "水光口红", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "WRONG", "9.90", 3)));
        when(properties.selectList(any())).thenReturn(List.of(specification("P1", "WRONG", "赠品", "冷杉红栗")));

        assertThat(component.answer(message, execution, ignored -> {}).block().text()).isEqualTo("[]");
        verifyNoInteractions(client, vectors, keywords);
    }

    @ParameterizedTest
    @CsvSource(value = {
            "红茶冻||红茶冻|#03冷杉红栗 ⭐【NEW】冰透红茶冻",
            "我想要红茶冻口红|口红|红茶冻|#03冷杉红栗 ⭐【NEW】冰透红茶冻",
            "粉红棕口红|口红|粉红棕|#01乌木甜茶 ⭐【HOT】豆蔻粉红棕",
            "我想要【粉红棕】+口红|口红|粉红棕|#01乌木甜茶 ⭐【HOT】豆蔻粉红棕",
            "我要【#01乌木甜茶 ⭐【HOT】豆蔻粉红棕】口红|口红|#01乌木甜茶 ⭐【HOT】豆蔻粉红棕|#01乌木甜茶 ⭐【HOT】豆蔻粉红棕",
            "我想要适中B款7CM=防螨天丝面料+3cm精梳S型黄麻+1cm泰国乳胶床垫|床垫|适中B款7CM=防螨天丝面料+3cm精梳S型黄麻+1cm泰国乳胶|适中B款7CM=防螨天丝面料+3cm精梳S型黄麻+1cm泰国乳胶",
            "我想要【静音独立弹簧线径加粗 20cm适中】床垫|床垫|静音独立弹簧线径加粗 20cm适中|硬核支撑?静音独立弹簧线径加粗 20cm适中"
    }, delimiter = '|')
    void catalogPhraseKeepsTheSkuThatContainsTheRequestedText(String question, String subject,
                                                              String fragment, String fullValue) {
        message.setUserMessage(question);
        String titleTerm = subject == null ? "口红" : subject;
        String wantedSubject = subject == null ? "" : subject;
        String wantedFragment = RequirementExtractor.normalized(fragment);
        // 模拟目录只认可预期分界，检验从裸片段、连写到带符号的完整规格都能生成正确的查询参数。
        when(properties.selectShoppingPhraseMatches(any())).thenAnswer(invocation -> {
            ShoppingSkuPhraseQuery query = invocation.getArgument(0);
            boolean namedVariant = query.terms().stream().anyMatch(term -> term.fragment().equals(wantedFragment)
                    && term.subject().equals(wantedSubject));
            return namedVariant ? List.of(new ShoppingSkuPhraseQuery.Match("P1", "MATCH", wantedFragment, wantedSubject)) : List.of();
        });
        when(rag.publishedProductReferences(List.of("P1"))).thenReturn(List.of("P1"));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "目录中的" + titleTerm, "")));
        // 同一商品放入一条更便宜的默认 SKU。出卡仍须保留命中规格的标识、价格和原始属性值。
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "DEFAULT", "1.00", 7), sku("P1", "MATCH", "59.90", 2)));
        when(properties.selectList(any())).thenReturn(List.of(specification("P1", "DEFAULT", "其他属性", "常规款"),
                specification("P1", "MATCH", "自定义属性", fullValue)));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"P1\"]");
        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"MATCH\"", fullValue, "59.90").doesNotContain("DEFAULT");
        verifyNoInteractions(client, vectors, keywords);
    }

    @Test
    void quotedVariantWithNoMatchingSkuDoesNotRecommendTheDefault() {
        // 引号将色号设为明确条件，和商品词组合查不到时应直接回空卡片。
        message.setUserMessage("我想要【红茶冻】床垫");
        when(properties.selectShoppingPhraseMatches(any())).thenReturn(List.of());

        assertThat(component.answer(message, execution, ignored -> {}).block().text()).isEqualTo("[]");
        verifyNoInteractions(client, vectors, keywords, skus);
    }

    @Test
    void catalogPhraseRetainsDistinctMatchingSizesAndChecksStockAndBudget() {
        message.setUserMessage("我想要【静音独立弹簧】床垫，500元以内，有货");
        // 模拟候选含缺货和超预算的规格，验证出卡阶段仍用此时读取的 SKU 价格与库存做二次检查。
        when(properties.selectShoppingPhraseMatches(any())).thenReturn(List.of(
                new ShoppingSkuPhraseQuery.Match("P1", "MATCH1", "静音独立弹簧", "床垫"),
                new ShoppingSkuPhraseQuery.Match("P1", "MATCH2", "静音独立弹簧", "床垫"),
                new ShoppingSkuPhraseQuery.Match("P1", "SOLDOUT", "静音独立弹簧", "床垫"),
                new ShoppingSkuPhraseQuery.Match("P1", "EXPENSIVE", "静音独立弹簧", "床垫")));
        when(rag.publishedProductReferences(List.of("P1"))).thenReturn(List.of("P1"));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "床垫", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "MATCH1", "439.90", 1), sku("P1", "MATCH2", "499.90", 2),
                sku("P1", "SOLDOUT", "399.00", 0), sku("P1", "EXPENSIVE", "699.00", 5)));
        when(properties.selectList(any())).thenReturn(List.of(specification("P1", "MATCH1", "材料", "静音独立弹簧120cm"),
                specification("P1", "MATCH2", "材料", "静音独立弹簧135cm"),
                specification("P1", "SOLDOUT", "材料", "静音独立弹簧"), specification("P1", "EXPENSIVE", "材料", "静音独立弹簧")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"P1\"]");
        assertThat(answer.text()).contains("MATCH1", "MATCH2").doesNotContain("SOLDOUT", "EXPENSIVE");
        verify(properties).selectShoppingPhraseMatches(argThat(query -> query.inStock()
                && query.maxPrice().compareTo(new BigDecimal("500")) == 0
                && query.terms().getFirst().subject().equals("床垫")));
    }

    private static final String PREMIUM_MATTRESS = "尊享环保抑菌竹炭分区静音布袋弹簧+3E棕 22cm厚偏硬";

    // 同一款规格分别用带引号和无引号的问法表达，尺寸使用厘米、毫米或米。预算为 898 元时应排除 899 元的 SKU。
    @ParameterizedTest
    @CsvSource(value = {
            "VECTOR|我想要120x190cm 【" + PREMIUM_MATTRESS + "】 的床垫|true",
            "HYBRID|我想要120x190cm的" + PREMIUM_MATTRESS + "的床垫|true",
            "HYBRID|我想要120x190cm的" + PREMIUM_MATTRESS + "的床垫。899元以内|true",
            "VECTOR|我要【" + PREMIUM_MATTRESS + "】【1.2m×1.9m】床垫，899元以内，还要有货|true",
            "HYBRID|我要【" + PREMIUM_MATTRESS + "】床垫，尺寸1200mm×1900mm，899元以内，有货|true",
            "HYBRID|我想要120x190cm的" + PREMIUM_MATTRESS + "的床垫，898元以内|false"
    }, delimiter = '|')
    void entireSizeLongLabelAndBudgetMustBelongToTheSameSku(RetrievalMode mode, String question, boolean expectMatch) {
        shoppingSearch.setRetrievalMode(mode);
        message.setUserMessage(question);
        String fragment = RequirementExtractor.normalized(PREMIUM_MATTRESS);
        // 模拟候选同时含另一个尺寸和另一个款式，复核阶段必须把它们都排除。
        when(properties.selectShoppingPhraseMatches(any())).thenAnswer(invocation -> {
            ShoppingSkuPhraseQuery query = invocation.getArgument(0);
            boolean requestedVariant = query.terms().stream().anyMatch(term -> term.fragment().equals(fragment)
                    && term.subject().equals("床垫"));
            if (!requestedVariant) {
                return List.of();
            }
            return List.of(new ShoppingSkuPhraseQuery.Match("P1", "MATCH190", fragment, "床垫"),
                    new ShoppingSkuPhraseQuery.Match("P1", "WRONG200", fragment, "床垫"),
                    new ShoppingSkuPhraseQuery.Match("P1", "WRONGSTYLE", fragment, "床垫"));
        });
        when(rag.publishedProductReferences(List.of("P1"))).thenReturn(List.of("P1"));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "席梦思床垫", "")));
        var match = sku("P1", "MATCH190", "899.00", 100);
        match.setPropertyValueIds("VALUEMATERIAL-VALUESIZE190");
        var wrongSize = sku("P1", "WRONG200", "899.00", 100);
        wrongSize.setPropertyValueIds("VALUEMATERIAL-VALUESIZE200");
        var wrongStyle = sku("P1", "WRONGSTYLE", "499.00", 100);
        wrongStyle.setPropertyValueIds("VALUEOTHER-VALUESIZE190");
        when(skus.findListByParam(any())).thenReturn(List.of(match, wrongSize, wrongStyle));
        when(properties.selectList(any())).thenReturn(List.of(specification("P1", "MATERIAL", "颜色", PREMIUM_MATTRESS),
                specification("P1", "SIZE190", "尺寸", "1200mm*1900mm"),
                specification("P1", "SIZE200", "尺寸", "120x200CM"),
                specification("P1", "OTHER", "颜色", "普通款")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        if (expectMatch) {
            assertThat(answer.text()).contains("MATCH190", "1200mm*1900mm", "899.00").doesNotContain("WRONG200", "WRONGSTYLE");
        } else {
            assertThat(answer.text()).isEqualTo("[]");
        }
        // 参数里只有一组长宽。颜色长标签里的 22cm 留在主片段，且 120×200cm 不会命中尺寸规则。
        verify(properties).selectShoppingPhraseMatches(argThat(query -> query.dimensionPatterns().size() == 1
                && java.util.regex.Pattern.compile(query.dimensionPatterns().getFirst()).matcher("120x190cm").find()
                && !java.util.regex.Pattern.compile(query.dimensionPatterns().getFirst()).matcher("120x200cm").find()
                && (question.contains("以内") == (query.maxPrice() != null))
                && (question.contains("有货") == query.inStock())));
        verifyNoInteractions(client, vectors, keywords);
    }

    @Test
    void quotedAttributesAreCombinedWithAndInsteadOfMatchingDifferentSkus() {
        // 第一段引号是主规格，第二段是同一条 SKU 必须满足的附加规格，白色弹簧款应被滤掉。
        message.setUserMessage("我想要【静音弹簧】和【深灰色】床垫，500元以内，有货");
        when(properties.selectShoppingPhraseMatches(any())).thenReturn(List.of(
                new ShoppingSkuPhraseQuery.Match("P1", "MATCH", "静音弹簧", "床垫"),
                new ShoppingSkuPhraseQuery.Match("P1", "DIFFERENT_COLOR", "静音弹簧", "床垫")));
        when(rag.publishedProductReferences(List.of("P1"))).thenReturn(List.of("P1"));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "床垫", "")));
        var match = sku("P1", "MATCH", "499.00", 10);
        match.setPropertyValueIds("VALUEMATERIAL-VALUEGRAY");
        var wrong = sku("P1", "DIFFERENT_COLOR", "399.00", 10);
        wrong.setPropertyValueIds("VALUEMATERIAL-VALUEWHITE");
        when(skus.findListByParam(any())).thenReturn(List.of(match, wrong));
        when(properties.selectList(any())).thenReturn(List.of(specification("P1", "MATERIAL", "配置", "静音弹簧"),
                specification("P1", "GRAY", "颜色", "深灰色"), specification("P1", "WHITE", "颜色", "白色")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"MATCH\"").doesNotContain("DIFFERENT_COLOR");
        verify(properties).selectShoppingPhraseMatches(argThat(query -> query.terms().getFirst().subject().equals("床垫")
                && query.requiredAttributes().getFirst().fragment().equals("深灰色") && query.inStock()));
        verifyNoInteractions(client, vectors, keywords);
    }

    // 覆盖商品放在前面或后面、属性有停顿或连写，以及正确配色与配置缺货的情况。
    @ParameterizedTest
    @CsvSource(value = {
            "VECTOR|我要深灰色、带静音弹簧的床垫，500元以内，有货|true",
            "HYBRID|帮我找一张床垫，深灰色，还要带静音弹簧，500元以内，要有货|true",
            "HYBRID|我要一张深灰色带静音弹簧的床垫，500元以内，有货|true",
            "HYBRID|我想要深灰色、带静音弹簧、500元以内、有货的床垫|true",
            "VECTOR|我想要深灰色和静音弹簧的床垫，500元以内，有货|true",
            "HYBRID|帮我找床垫，深灰色，静音弹簧，500元以内，有货|true",
            "VECTOR|我要静音弹簧，深灰色，床垫，500元以内，有货|true",
            "HYBRID|我想要深灰色静音弹簧的床垫，500元以内，有货|true",
            "HYBRID|我要深灰色还带静音弹簧的床垫，500元以内，有货|false"
    }, delimiter = '|')
    void ordinaryShoppingSentencesRequireEverySpokenAttributeOnTheSameSku(RetrievalMode mode, String question,
                                                                         boolean expectMatch) {
        shoppingSearch.setRetrievalMode(mode);
        message.setUserMessage(question);
        // 召回即使给出同款其他 SKU，颜色、配置、预算及库存也必须在选中的 SKU 上同时成立。
        when(properties.selectShoppingPhraseMatches(any())).thenAnswer(invocation -> {
            ShoppingSkuPhraseQuery query = invocation.getArgument(0);
            // 目录只接受「床垫」作为商品词。首尾词都可作商品词时，用该分界返回测试候选。
            return query.terms().stream().filter(term -> term.subject().equals("床垫")).findFirst().stream()
                    .flatMap(term -> List.of("EXACT", "WRONG_MATERIAL", "WRONG_COLOR").stream()
                            .map(hash -> new ShoppingSkuPhraseQuery.Match("P1", hash, term.fragment(), term.subject())))
                    .toList();
        });
        when(rag.publishedProductReferences(List.of("P1"))).thenReturn(List.of("P1"));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "床垫", "")));
        var exact = sku("P1", "EXACT", "499.00", expectMatch ? 10 : 0);
        exact.setPropertyValueIds("VALUEGRAY-VALUESPRING");
        var otherMaterial = sku("P1", "WRONG_MATERIAL", "300.00", 10);
        otherMaterial.setPropertyValueIds("VALUEGRAY-VALUEFOAM");
        var otherColor = sku("P1", "WRONG_COLOR", "300.00", 10);
        otherColor.setPropertyValueIds("VALUEWHITE-VALUESPRING");
        when(skus.findListByParam(any())).thenReturn(List.of(exact, otherMaterial, otherColor));
        when(properties.selectList(any())).thenReturn(List.of(specification("P1", "GRAY", "颜色", "深灰色"),
                specification("P1", "WHITE", "颜色", "白色"), specification("P1", "SPRING", "配置", "静音弹簧"),
                specification("P1", "FOAM", "配置", "海绵")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        if (expectMatch) {
            assertThat(answer.text()).contains("\"propertyValueIdHash\":\"EXACT\"")
                    .doesNotContain("WRONG_MATERIAL", "WRONG_COLOR");
        } else {
            assertThat(answer.text()).isEqualTo("[]");
        }
        var captured = ArgumentCaptor.forClass(ShoppingSkuPhraseQuery.class);
        verify(properties).selectShoppingPhraseMatches(captured.capture());
        var query = captured.getValue();
        var matchedTerm = query.terms().stream().filter(term -> term.subject().equals("床垫")).findFirst().orElseThrow();
        // 语序可改变谁是主片段，最终提交给同一条 SKU 的两个条件必须都是用户指定的值。
        assertThat(List.of(matchedTerm.fragment(), query.requiredAttributes().getFirst().fragment()))
                .containsExactlyInAnyOrder("深灰色", "静音弹簧");
        assertThat(query.inStock()).isTrue();
        assertThat(query.maxPrice()).isEqualByComparingTo("500");
        verifyNoInteractions(client, vectors, keywords);
    }

    @Test
    void colorFragmentExtractedFromLongerRequestCanAlsoUseCatalogLookup() {
        message.setUserMessage("帮我找款口红，想选冷杉红栗这个色号");
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","shopping":{"category":"口红","property":"颜色分类","value":"冷杉红栗"}}
                """);
        when(properties.selectShoppingProductIds(any())).thenReturn(List.of("P1"));
        when(rag.publishedProductReferences(List.of("P1"))).thenReturn(List.of("P1"));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "水光口红", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "MATCH", "9.90", 3)));
        when(properties.selectList(any())).thenReturn(List.of(specification("P1", "MATCH", "颜色分类", "#03冷杉红栗 冰透红茶冻")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.text()).contains("MATCH", "#03冷杉红栗 冰透红茶冻");
        verify(call).content();
        verifyNoInteractions(vectors, keywords);
    }

    @ParameterizedTest
    @EnumSource(RetrievalMode.class)
    void catalogAndExactClothingSizeReturnAllVerifiedProductsInEitherMode(RetrievalMode mode) {
        shoppingSearch.setRetrievalMode(mode);
        message.setUserMessage("我要XL码的女装");
        var women = new SysCategory();
        women.setCategoryId("WOMEN");
        when(categories.findListByParam(any())).thenAnswer(invocation -> {
            SysCategoryQuery query = invocation.getArgument(0);
            return "女装".equals(query.getCategoryName()) ? List.of(women) : List.of();
        });
        when(properties.selectShoppingProductIds(any())).thenReturn(List.of("P1", "P2", "WRONG"));
        when(rag.publishedProductReferences(List.of("P1", "P2", "WRONG"))).thenReturn(List.of("P1", "P2", "WRONG"));
        when(products.findListByParam(any())).thenReturn(List.of(catalogProduct("P1", "针织衫", "WOMEN"),
                catalogProduct("P2", "毛衣", "WOMEN"), catalogProduct("WRONG", "卫衣", "WOMEN")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "XL1", "39.90", 5), sku("P2", "XL2", "49.90", 8),
                sku("WRONG", "XXL", "29.90", 6)));
        when(properties.selectList(any())).thenReturn(List.of(specification("P1", "XL1", "尺码", "XL"),
                specification("P2", "XL2", "服装尺码", "xl 码"), specification("WRONG", "XXL", "尺码", "XXL")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"P1\",\"P2\"]");
        assertThat(answer.text()).contains("XL1", "XL2").doesNotContain("XXL");
        verify(properties).selectShoppingProductIds(argThat(query -> query.categoryIds().contains("WOMEN")
                && query.titleTerms().isEmpty() && !query.attributes().getFirst().fragment()
                && query.attributes().getFirst().values().equals(List.of("xl", "xl码"))));
        verifyNoInteractions(client, vectors, keywords);
    }

    @Test
    void colorFromOneVariantCannotBeCombinedWithSizeFromAnother() {
        message.setUserMessage("帮我找绿色的XL码的毛衣");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        retrieved("SWEATER");
        when(products.findListByParam(any())).thenReturn(List.of(catalogProduct("SWEATER", "女大童加绒加厚毛衣", "WOMEN")));
        // 同一商品虽然同时有绿色和 XL，但分别属于不同 SKU，所以预期返回空结果。
        when(skus.findListByParam(any())).thenReturn(List.of(
                clothingSku("SWEATER", "GREEN2XL", "GREEN", "2XL", "39.90"),
                clothingSku("SWEATER", "REDXL", "RED", "XL", "39.90")));
        when(properties.selectList(any())).thenReturn(List.of(
                catalogProperty("SWEATER", "GREEN", "颜色", "绿色"), catalogProperty("SWEATER", "RED", "颜色", "红色"),
                catalogProperty("SWEATER", "XL", "尺码", "XL"), catalogProperty("SWEATER", "2XL", "尺码", "2XL")));

        assertThat(component.answer(message, execution, ignored -> {}).block().text()).isEqualTo("[]");
    }

    private void mockClothingCategories() {
        when(categories.findListByParam(any())).thenAnswer(invocation -> {
            SysCategoryQuery query = invocation.getArgument(0);
            if (!"女装".equals(query.getCategoryName())) {
                return List.of();
            }
            SysCategory women = new SysCategory();
            women.setCategoryId("WOMEN");
            return List.of(women);
        });
    }

    private static ProductInfo catalogProduct(String id, String name, String categoryId) {
        ProductInfo item = product(id, name, "");
        item.setCategoryId(categoryId);
        item.setpCategoryId("APPAREL");
        return item;
    }

    private static ProductSku clothingSku(String product, String hash, String colorId, String sizeId, String price) {
        ProductSku variant = sku(product, hash, price, 200);
        variant.setPropertyValueIds(colorId + "-" + sizeId);
        return variant;
    }

    private static ProductPropertyValue catalogProperty(String product, String id, String name, String value) {
        ProductPropertyValue property = specification(product, id, name, value);
        property.setPropertyValueId(id);
        return property;
    }

    @Test
    void selectionCanOnlyReturnQualifiedCandidatesWithoutDuplicates() {
        // 模拟模型返回未召回的 ID 和重复 ID，卡片只能包含已校验的候选。
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}",
                "[{\"productId\":\"P1\"},{\"productId\":\"outside\"},{\"productId\":\"P1\"}]");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT)))
                .thenReturn(List.of(new Document("synthetic", Map.of("productId", "P1"))));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "商品", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "SKU1", "80", 1)));
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizData()).isEqualTo("[\"P1\"]");
        ArgumentCaptor<ProductInfoQuery> query = ArgumentCaptor.forClass(ProductInfoQuery.class);
        verify(products).findListByParam(query.capture());
        assertThat(query.getValue().getProductIdList()).containsExactly("P1");
        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"SKU1\"", "\"price\":80", "\"minPrice\":80");
    }

    @Test
    void nullProductCandidateBecomesAStructuredFailure() {
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}", "[null]");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT)))
                .thenReturn(List.of(new Document("synthetic", Map.of("productId", "P1"))));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "商品", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "SKU1", "80", 1)));
        assertThatThrownBy(() -> component.answer(message, execution, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("INVALID_PRODUCT_RESPONSE");
        verify(skus).findListByParam(any());
    }

    @Test
    void p07UsesLiveSkuAndCatalogPurposeWithoutModelSelection() {
        message.setUserMessage("推荐5000元以内、有货、适合写 Java 代码的笔记本。");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}", "[]");
        retrieved("DEV", "AIR");
        when(products.findListByParam(any())).thenReturn(List.of(product("DEV", "星桥 Dev14 笔记本", "适合 Java 开发"),
                product("AIR", "星桥 Air13 笔记本", "出差办公")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("DEV", "DEV16", "4699", 8), sku("DEV", "DEV32", "5599", 5),
                sku("AIR", "AIR16", "4299", 12)));
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizData()).isEqualTo("[\"DEV\"]");
        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"DEV16\"", "\"price\":4699", "\"factsReadAt\"")
                .doesNotContain("DEV32", "5599");
        verify(call).content();
        verify(skus).findListByParam(argThat(query -> query.getProductIdList().equals(List.of("DEV", "AIR"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "想买云杉 Duo14 笔记本，只要5000元以内当前有货的规格。",
            "找有货的杉羽 Office14 笔记本，我急着用。"
    })
    void p08AndP09CannotRecommendAnUnavailableRequestedModel(String question) {
        message.setUserMessage(question);
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        retrieved("DUO", "OFFICE", "DEV");
        when(products.findListByParam(any())).thenReturn(List.of(product("DUO", "云杉 Duo14 笔记本", ""),
                product("OFFICE", "杉羽 Office14 笔记本", ""), product("DEV", "星桥 Dev14 笔记本", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("DUO", "DUO8", "3999", 0), sku("DUO", "DUO16", "6299", 5),
                sku("OFFICE", "OFFICE8", "3299", 0), sku("DEV", "DEV16", "4699", 8)));
        assertThat(component.answer(message, execution, ignored -> {}).block().text()).isEqualTo("[]");
        verify(call).content();
    }

    @Test
    void p10KeepsASupportedBudgetAndStockEvenWhenTheModelFlagsThemAsUnsupported() {
        message.setUserMessage("找100元以内有货的静音无线鼠标。");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"unsupportedSpec\":\"100元以内有货\"}}");
        retrieved("MOUSE");
        when(categories.findListByParam(any())).thenAnswer(invocation -> {
            SysCategoryQuery query = invocation.getArgument(0);
            assertThat(query.getConvert2Tree()).isFalse();
            return List.of();
        });
        when(products.findListByParam(any())).thenReturn(List.of(product("MOUSE", "北角 TrackM2 鼠标", "无线静音鼠标")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("MOUSE", "WHITE", "89", 21)));
        assertThat(component.answer(message, execution, ignored -> {}).block().text())
                .contains("\"propertyValueIdHash\":\"WHITE\"", "无线、静音");
        verify(categories).findListByParam(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"帮我找尺码为41码的运动鞋", "帮我找41码的运动鞋"})
    void numericShoeSizeMatchesTheCatalogEvenIfTheModelUsesAnObject(String question) {
        message.setUserMessage(question);
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","data":{"category":"运动鞋","property":{"name":"鞋码","value":"41码"}}}
                """);
        retrieved("SHOE");
        when(products.findListByParam(any())).thenReturn(List.of(product("SHOE", "运动鞋", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("SHOE", "SIZE40", "150", 4), sku("SHOE", "SIZE41", "151", 4)));
        when(properties.selectList(any())).thenReturn(List.of(specification("SHOE", "SIZE40", "尺码", "40"),
                specification("SHOE", "SIZE41", "尺码", "41")));

        assertThat(component.answer(message, execution, ignored -> {}).block().text())
                .contains("SIZE41", "\"price\":151", "\"minPrice\":151").doesNotContain("SIZE40");
        verify(call).content();
    }

    @Test
    void whiteShoeCardCarriesSelectedSkuPriceForBothFrontends() {
        message.setUserMessage("帮我找白色的运动鞋");
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","shopping":{"category":"运动鞋","property":"颜色","value":"白色"}}
                """);
        retrieved("SHOE");
        when(products.findListByParam(any())).thenReturn(List.of(product("SHOE", "运动鞋", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("SHOE", "BLACK", "100", 4), sku("SHOE", "WHITE", "150", 4)));
        when(properties.selectList(any())).thenReturn(List.of(specification("SHOE", "BLACK", "颜色", "黑色"),
                specification("SHOE", "WHITE", "颜色", "白色")));

        assertThat(component.answer(message, execution, ignored -> {}).block().text())
                .contains("WHITE", "\"price\":150", "\"minPrice\":150").doesNotContain("BLACK");
        verify(call).content();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"property\":{\"颜色\":\"红色\"}}}]",
            "{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"unsupportedSpec\":\"红色\"}}",
            "not json"
    })
    void explicitRedLaptopReturnsNormalEmptyResultWhenTheOnlySkuIsBlue(String modelResponse) {
        message.setUserMessage("我想买红色笔记本");
        when(call.content()).thenReturn(modelResponse);
        retrieved("LAPTOP");
        when(products.findListByParam(any())).thenReturn(List.of(product("LAPTOP", "笔记本", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("LAPTOP", "BLUE", "4999", 4)));
        when(properties.selectList(any())).thenReturn(List.of(specification("LAPTOP", "BLUE", "颜色", "蓝色")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizType()).isEqualTo("product_search");
        assertThat(answer.text()).isEqualTo("[]");
        verify(call).content();
    }

    @ParameterizedTest
    @CsvSource(value = {
            "VECTOR|找2.7米、35元以内、有货的鲫鱼竿|true",
            "HYBRID|找2.7米、35元以内、有货的鲫鱼竿|true",
            "VECTOR|只找2.7米的鲫鱼竿，30元以内，还要有货。|false",
            "HYBRID|只找2.7米的鲫鱼竿，30元以内，还要有货。|false"
    }, delimiter = '|')
    void realCatalogCombinationUsesLengthBudgetAndStockFromSameSku(RetrievalMode mode, String question, boolean hasMatch) {
        shoppingSearch.setRetrievalMode(mode);
        message.setUserMessage(question);
        when(call.content()).thenReturn("""
                [{"intent":"PRODUCT_SEARCH","shopping":[{"category":"鱼竿","property":{"name":"长度","value":"2.7米"}}]}]
                """);
        retrieved("ROD");
        when(products.findListByParam(any())).thenReturn(List.of(product("ROD", "鲫鱼竿", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("ROD", "SHORT", "32.50", 4), sku("ROD", "LONG", "18.16", 4)));
        when(properties.selectList(any())).thenReturn(List.of(specification("ROD", "SHORT", "颜色分类", "37调【轻细手感】2.7米无涂装仅重11克"),
                specification("ROD", "LONG", "颜色分类", "37调【轻细手感】3.6米仅重21克")));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizType()).isEqualTo("product_search");
        if (hasMatch) {
            assertThat(answer.text()).contains("SHORT", "\"price\":32.50", "\"minPrice\":32.50").doesNotContain("LONG");
        } else {
            assertThat(answer.text()).isEqualTo("[]");
        }
        verify(call).content();
    }

    @ParameterizedTest
    @EnumSource(RetrievalMode.class)
    void budgetSearchDisplaysSeveralEligibleSkusOfTheSameProduct(RetrievalMode mode) {
        shoppingSearch.setRetrievalMode(mode);
        shoppingSearch.setSkuPerProduct(1);
        message.setUserMessage("找35元以内、有货的鱼竿");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        when(keywords.retrieveForShopping(anyList(), anyInt())).thenReturn(List.of("ROD"));
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT)))
                .thenReturn(List.of(new Document("只命中 3.6 米", Map.of("productId", "ROD", "skuHash", "ROD36"))));
        prepareCatalogRod();

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        // RRF 的每商品配额仅影响融合。五个预算内规格都可展示，历史仍只有一个商品引用。
        assertThat(answer.bizData()).isEqualTo("[\"ROD\"]");
        assertThat(answer.text()).contains("ROD36", "ROD39", "ROD45", "ROD48", "ROD27")
                .doesNotContain("ROD_SOLD_OUT", "ROD_TOO_EXPENSIVE");
        verify(call).content();
    }

    @ParameterizedTest
    @EnumSource(RetrievalMode.class)
    void priceRangeChecksBothBoundsForEachDisplayedSku(RetrievalMode mode) {
        shoppingSearch.setRetrievalMode(mode);
        message.setUserMessage("找19元到23元有货的鱼竿");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        retrieved("ROD");
        prepareCatalogRod();

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"ROD\"]");
        assertThat(answer.text()).contains("ROD39", "ROD45").doesNotContain("ROD36", "ROD48", "ROD27");
    }

    @ParameterizedTest
    @ValueSource(strings = {"帮我找20元以下的鱼竿", "帮我找20块钱以下的鱼竿"})
    void vectorUsesTheSameProductQueryForBothCurrencyExpressions(String question) {
        message.setUserMessage(question);
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        when(vectors.similaritySearch(any(SearchRequest.class))).thenAnswer(invocation -> {
            SearchRequest query = invocation.getArgument(0);
            return "鱼竿".equals(query.getQuery())
                    ? List.of(new Document("鲫鱼竿", Map.of("productId", "ROD"))) : List.of();
        });
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT))).thenAnswer(invocation -> invocation.getArgument(0));
        prepareCatalogRod();

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"ROD\"]");
        assertThat(answer.text()).contains("ROD36", "ROD39").doesNotContain("ROD45", "ROD48", "ROD27");
        verifyNoInteractions(keywords);
    }

    @ParameterizedTest
    @CsvSource(value = {
            "VECTOR|25元以下|true",
            "VECTOR|25块钱以下|true",
            "VECTOR|20块钱以下|false",
            "HYBRID|25元以下|true"
    }, delimiter = '|')
    void modelCannotTurnAnAlreadyParsedBudgetIntoAnSkuAttribute(RetrievalMode mode, String budget, boolean includesThirdSku) {
        shoppingSearch.setRetrievalMode(mode);
        message.setUserMessage("太贵了我想要" + budget + "的");
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","shopping":{"model":"%s","property":"价格","value":"%s"}}
                """.formatted(budget, budget));
        when(messages.findListByParam(any())).thenReturn(List.of(round("我想要鱼竿", "上一张卡片", "product_search", "[\"ROD\"]")));
        retrieved();
        prepareCatalogRod();
        when(rag.publishedProductReferences(List.of("ROD"))).thenReturn(List.of("ROD"));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"ROD\"]");
        assertThat(answer.text()).contains("ROD36", "ROD39").doesNotContain("ROD27", "ROD48");
        assertThat(answer.text().contains("ROD45")).isEqualTo(includesThirdSku);
        verify(vectors).similaritySearch(argThat((SearchRequest query) -> "鱼竿".equals(query.getQuery())));
    }

    @Test
    void semanticSelectionExpandsTheCheckedSkusAfterChoosingAProduct() {
        message.setUserMessage("找适合入门的20元以内有货的鱼竿");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"purpose\":\"入门\"}}",
                "[{\"productId\":\"ROD\"},{\"productId\":\"ROD\"},{\"productId\":\"OUTSIDE\"}]");
        retrieved("ROD");
        prepareCatalogRod();

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizData()).isEqualTo("[\"ROD\"]");
        assertThat(answer.text()).contains("ROD36", "ROD39").doesNotContain("OUTSIDE", "ROD_SOLD_OUT", "ROD45");
        verify(call, times(2)).content();
    }

    @ParameterizedTest
    @CsvSource(value = {
            "功能配置|功能配置|干湿两用|仅干剃",
            "刀头数量|刀头数量|三刀头|双刀头",
            "颜色|颜色分类|蓝色|黑色",
            "底座颜色分类|底座颜色分类|银色|白色"
    }, delimiter = '|')
    void catalogAttributesMustMatchTheSameSkuAsBudgetAndStock(String property, String catalogName,
                                                               String wanted, String other) {
        message.setUserMessage("找200元以内有货的" + wanted + "剃须刀。");
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","shopping":{"category":"剃须刀","property":"%s","value":"%s","unsupportedSpec":"%s"}}
                """.formatted(property, wanted, wanted));
        retrieved("RAZOR");
        when(products.findListByParam(any())).thenReturn(List.of(product("RAZOR", "便携剃须刀", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("RAZOR", "OTHER", "129", 4), sku("RAZOR", "MATCH", "199", 4),
                sku("RAZOR", "EXPENSIVE", "259", 4), sku("RAZOR", "SOLDOUT", "149", 0)));
        when(properties.selectList(any())).thenReturn(List.of(specification("RAZOR", "OTHER", catalogName, other),
                specification("RAZOR", "MATCH", catalogName, wanted), specification("RAZOR", "EXPENSIVE", catalogName, wanted),
                specification("RAZOR", "SOLDOUT", catalogName, wanted)));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"MATCH\"", "\"price\":199", catalogName, wanted)
                .doesNotContain("OTHER", "EXPENSIVE", "SOLDOUT");
        verify(call).content();
    }

    @Test
    void aValueUnderADifferentCatalogAttributeDoesNotQualify() {
        message.setUserMessage("找三刀头的剃须刀。");
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","shopping":{"category":"剃须刀","property":"刀头数量","value":"三刀头"}}
                """);
        retrieved("RAZOR");
        when(products.findListByParam(any())).thenReturn(List.of(product("RAZOR", "便携剃须刀", "三刀头")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("RAZOR", "WRONG", "199", 4)));
        when(properties.selectList(any())).thenReturn(List.of(specification("RAZOR", "WRONG", "款式", "三刀头")));

        assertThat(component.answer(message, execution, ignored -> {}).block().text()).isEqualTo("[]");
        verify(call).content();
    }

    @Test
    void anUnsupportedModelValueForAnExplicitPropertyPromptsClarification() {
        message.setUserMessage("找刀头数量为三刀头的剃须刀。");
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","shopping":{"property":"刀头数量","value":"四刀头"}}
                """);

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizType()).isEqualTo("chat");
        assertThat(answer.text()).contains("规格名称和具体要求");
        verifyNoInteractions(vectors, products, skus);
    }

    @ParameterizedTest
    @CsvSource(value = {
            "星桥 Dev14 笔记本要32GB内存和1TB硬盘的规格。|DEV|星桥 Dev14 笔记本|16GB / 512GB|32GB / 1TB",
            "找溪行 River270 的2.7米鱼竿。|ROD|溪行 River270 鱼竿|3.6米 / 伸缩款|270厘米 / 伸缩款",
            "还是刚才那款，给我32GB的。|DEV|星桥 Dev14 笔记本|16GB / 512GB|32GB / 1TB"
    }, delimiter = '|')
    void p14P15AndP17ExposeTheExactSku(String question, String id, String name, String otherSpec, String requestedSpec) {
        message.setUserMessage(question);
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        when(messages.findListByParam(any())).thenReturn(List.of(round("找一台 " + name, "旧商品卡片", "product_search", "[\"" + id + "\"]")));
        retrieved(id);
        when(products.findListByParam(any())).thenReturn(List.of(product(id, name, "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku(id, "OTHER", "199", 1), sku(id, "MATCHED", "299", 6)));
        when(properties.selectList(any())).thenReturn(List.of(specification(id, "OTHER", otherSpec), specification(id, "MATCHED", requestedSpec)));
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"MATCHED\"", requestedSpec, "\"price\":299").doesNotContain(otherSpec);
        verify(call).content();
    }

    @Test
    void p16AppliesTheNewBudgetAndStockWithoutRetainingTheOldTarget() {
        message.setUserMessage("太贵了，换一台5000元以内有货的笔记本。");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"model\":\"Render16\"}}");
        when(messages.findListByParam(any())).thenReturn(List.of(round("先帮我找星桥 Render16 笔记本。", "旧商品卡片", "product_search", "[\"PRO\"]")));
        retrieved("PRO", "DUO", "DEV", "OFFICE", "AIR");
        when(products.findListByParam(any())).thenReturn(List.of(product("PRO", "星桥 Render16 笔记本", ""), product("DUO", "云杉 Duo14 笔记本", ""),
                product("DEV", "星桥 Dev14 笔记本", ""), product("OFFICE", "杉羽 Office14 笔记本", ""), product("AIR", "星桥 Air13 笔记本", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("PRO", "PRO32", "7999", 7), sku("DUO", "DUO8", "3999", 0),
                sku("DUO", "DUO16", "6299", 5), sku("DEV", "DEV16", "4699", 8), sku("DEV", "DEV32", "5599", 5),
                sku("OFFICE", "OFFICE8", "3299", 0), sku("AIR", "AIR16", "4299", 12)));
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizData()).isEqualTo("[\"DEV\",\"AIR\"]");
        assertThat(answer.text()).contains("DEV16", "AIR16").doesNotContain("PRO32", "DUO8", "OFFICE8", "DEV32");
    }

    @ParameterizedTest
    @CsvSource(value = {
            "VECTOR|太贵了，换成20元以内、有货的鱼竿",
            "HYBRID|太贵了，换成20元以内、有货的鱼竿",
            "VECTOR|太贵了，想换成20块钱以内的",
            "HYBRID|太贵了，想换成20块钱以内的"
    }, delimiter = '|')
    void loweringTheBudgetRechecksOtherSkusOfThePreviousProductEvenWhenRecallMissesIt(RetrievalMode mode, String question) {
        shoppingSearch.setRetrievalMode(mode);
        message.setUserMessage(question);
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"purpose\":\"太贵了\"}}");
        when(messages.findListByParam(any())).thenReturn(List.of(round("找2.7米的鲫鱼竿", "上一张卡片", "product_search", "[\"ROD\"]")));
        prepareCatalogRod();
        retrieved();
        when(rag.publishedProductReferences(List.of("ROD"))).thenReturn(List.of("ROD"));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.text()).contains("ROD36", "3.6米", "\"price\":18.16", "ROD39", "3.9米", "\"price\":19.50")
                .doesNotContain("ROD27", "ROD45");
        if (question.contains("有货")) {
            assertThat(answer.text()).doesNotContain("ROD_SOLD_OUT");
        }
        assertThat(answer.bizData()).isEqualTo("[\"ROD\"]");
        verify(rag).publishedProductReferences(List.of("ROD"));
        verify(call).content();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void namingTheRodAfterAClarificationKeepsTheOriginalLength(boolean historicalClarification) {
        String original = "还是刚才那款鱼竿，给我3.6米的";
        message.setUserMessage(original);
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}", "{\"intent\":\"CHAT\"}");
        ChatComponent.Answer clarification = component.answer(message, execution, ignored -> {}).block();
        assertThat(clarification.text()).isEqualTo(RequirementExtractor.PRODUCT_TARGET_QUESTION);
        assertThat(clarification.bizData()).isEqualTo(AiHistoryContext.PENDING_PRODUCT_TARGET);
        verifyNoInteractions(vectors, skus);

        message.setUserMessage("就叫鱼竿");
        when(messages.findListByParam(any())).thenReturn(List.of(round(original, clarification.text(), "chat",
                historicalClarification ? null : clarification.bizData())));
        prepareCatalogRod();
        retrieved("ROD");

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizType()).isEqualTo("product_search");
        assertThat(answer.text()).contains("ROD36", "3.6米", "\"price\":18.16").doesNotContain("ROD27");
        ArgumentCaptor<SearchRequest> query = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectors).similaritySearch(query.capture());
        assertThat(query.getValue().getQuery()).contains("鱼竿", "3.6米").doesNotContain("刚才那款");
        verify(call, times(2)).content();
    }

    @Test
    void aShortLengthFollowUpUsesTheSinglePreviousProduct() {
        message.setUserMessage("3.6米的");
        when(call.content()).thenReturn("{\"intent\":\"CLARIFY\"}");
        when(messages.findListByParam(any())).thenReturn(List.of(round("找2.7米的鲫鱼竿", "上一张卡片", "product_search", "[\"ROD\"]")));
        prepareCatalogRod();
        retrieved();
        when(rag.publishedProductReferences(List.of("ROD"))).thenReturn(List.of("ROD"));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.text()).contains("ROD36", "3.6米", "\"price\":18.16").doesNotContain("ROD27");
    }

    @Test
    void shortLengthAfterMultipleRecommendationsAsksWhichProduct() {
        message.setUserMessage("3.6米的");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        when(messages.findListByParam(any())).thenReturn(List.of(round("找鱼竿", "上轮的多张卡片", "product_search", "[\"ROD\",\"OTHER\"]")));
        when(products.findListByParam(any())).thenReturn(List.of(product("ROD", "鲫鱼竿", ""), product("OTHER", "溪钓鱼竿", "")));

        assertThat(component.answer(message, execution, ignored -> {}).block().text()).isEqualTo(RequirementExtractor.PRODUCT_TARGET_QUESTION);
        verifyNoInteractions(vectors, skus);
    }

    private void prepareCatalogRod() {
        when(products.findListByParam(any())).thenReturn(List.of(product("ROD", "鲫鱼竿", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("ROD", "ROD27", "32.50", 339),
                sku("ROD", "ROD36", "18.16", 187), sku("ROD", "ROD39", "19.50", 239),
                sku("ROD", "ROD45", "22.75", 400), sku("ROD", "ROD48", "29.25", 14),
                sku("ROD", "ROD_SOLD_OUT", "17.00", 0), sku("ROD", "ROD_TOO_EXPENSIVE", "35.01", 20)));
        when(properties.selectList(any())).thenReturn(List.of(specification("ROD", "ROD27", "颜色分类", "37调【轻细手感】2.7米无涂装仅重11克"),
                specification("ROD", "ROD36", "颜色分类", "37调【轻细手感】3.6米仅重21克"),
                specification("ROD", "ROD39", "颜色分类", "37调【轻细手感】3.9米仅重26克"),
                specification("ROD", "ROD45", "颜色分类", "37调【轻细手感】4.5米仅重44克"),
                specification("ROD", "ROD48", "颜色分类", "37调【轻细手感】4.8米仅重47克")));
    }

    @Test
    void conflictingBudgetClarifiesBeforeRetrieval() {
        message.setUserMessage("想买办公电脑，预算要 6000 至 5000 元。");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizType()).isEqualTo("chat");
        assertThat(answer.text()).contains("确认预算范围");
        verifyNoInteractions(vectors, products, skus);
    }

    private void retrieved(String... ids) {
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT))).thenReturn(java.util.Arrays.stream(ids)
                .map(id -> new Document(id, Map.of("productId", id))).toList());
    }

    private static ProductInfo product(String id, String name, String description) {
        ProductInfo product = new ProductInfo();
        product.setProductId(id);
        product.setProductName(name);
        product.setProductDesc(description);
        product.setStatus(ProductStatusEnum.ON_SALE.getStatus());
        return product;
    }

    private static ProductSku sku(String product, String hash, String price, int stock) {
        ProductSku sku = new ProductSku();
        sku.setProductId(product);
        sku.setPropertyValueIdHash(hash);
        sku.setPropertyValueIds("VALUE" + hash);
        sku.setPrice(new BigDecimal(price));
        sku.setStock(stock);
        return sku;
    }

    private static ProductPropertyValue specification(String product, String hash, String text) {
        return specification(product, hash, "规格", text);
    }

    private static ProductPropertyValue specification(String product, String hash, String name, String text) {
        ProductPropertyValue spec = new ProductPropertyValue();
        spec.setProductId(product);
        spec.setPropertyValueId("VALUE" + hash);
        spec.setPropertyName(name);
        spec.setPropertyValue(text);
        return spec;
    }

    @Test
    void vectorFailureIsDifferentFromEmptyRetrieval() {
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        when(vectors.similaritySearch(any(org.springframework.ai.vectorstore.SearchRequest.class)))
                .thenThrow(new IllegalStateException("synthetic vector error"));
        assertThatThrownBy(() -> component.answer(message, execution, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("RETRIEVAL_FAILED");
        verifyNoInteractions(products);
    }

    @Test
    void completedTextAndContextAreKeptSeparateFromLiveChunks() {
        when(call.content()).thenReturn("{\"intent\":\"CHAT\"}");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.FAQ))).thenReturn(List.of());
        when(stream.content()).thenReturn(Flux.just("part ", "two"));
        List<String> chunks = new ArrayList<>();
        ChatComponent.Answer answer = component.answer(message, execution, chunks::add).block();
        assertThat(chunks).containsExactly("part ", "two");
        assertThat(answer.text()).isEqualTo("part two");
        // 意图识别和普通回答共享本会话在当前消息之前的已完成历史。
        ArgumentCaptor<AgentMessageQuery> query = ArgumentCaptor.forClass(AgentMessageQuery.class);
        verify(messages).findListByParam(query.capture());
        assertThat(query.getAllValues()).allSatisfy(value -> {
            assertThat(value.getStatus()).isEqualTo(2);
            assertThat(value.getMaxMessageId()).isEqualTo(122);
            assertThat(value.getConversationId()).isEqualTo(message.getConversationId());
            assertThat(value.getUserId()).isEqualTo(message.getUserId());
            assertThat(value.getSimplePage().getStart()).isZero();
        });
    }

    /** 在召回结束后的下一次状态查询返回已取消，验证商品二次筛选不会调用模型。 */
    @Test
    void cancellationBetweenRetrievalAndRerankingPreventsAnotherModelCall() {
        when(conversations.isExecutionActive(message)).thenReturn(true, true, true, false);
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        List<Document> documents = List.of(new Document("synthetic", Map.of("productId", "P1")));
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT))).thenReturn(documents);
        assertThat(component.answer(message, execution, ignored -> {}).block()).isNull();
        verify(call).content();
        verifyNoInteractions(products);
    }

    /** 模拟正文达到上限后上游仍持续生成，核对本地截断、取消信号和表情字符边界。 */
    @Test
    void streamedTextIsCappedAndUpstreamIsCancelledWithoutSplittingUnicode() {
        limits.setMaxOutputChars(3);
        when(call.content()).thenReturn("{\"intent\":\"CHAT\"}");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.FAQ))).thenReturn(List.of());
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        when(stream.content()).thenReturn(Flux.just("甲乙", "😀后面").concatWith(Flux.never())
                .doOnCancel(() -> cancelled.set(true)));
        List<String> chunks = new ArrayList<>();
        assertThat(component.answer(message, execution, chunks::add).block().text()).isEqualTo("甲乙");
        assertThat(chunks).containsExactly("甲乙");
        assertThat(cancelled).isTrue();
    }

    @Test
    void orderLookupStillUsesAuthenticatedOwnerAndInvalidTargetProducesGuidance() {
        when(call.content()).thenReturn("{\"intent\":\"QUERY_ORDER\"}",
                "{\"intent\":\"QUERY_ORDER\",\"payOrderId\":\"PAY123\"}");
        when(orders.findListByParam(any())).thenReturn(List.of());
        assertThat(component.answer(message, execution, ignored -> {}).block().bizType()).isEqualTo("query_order");
        assertThat(component.answer(message, execution, ignored -> {}).block().errorCode()).isEqualTo("INVALID_ARGUMENT");
        verify(orders).findListByParam(argThat(query -> query.getUserId().equals(message.getUserId())));
    }

    @Test
    void historyUsesWholeRoundsAndDropsTheOldestWhenOverBudget() {
        AgentMessage recent = round("新问题", "新回答", "chat", null);
        AgentMessage older = round("旧问题", "很长的旧回答".repeat(200), "chat", null);
        when(messages.findListByParam(any())).thenReturn(List.of(recent, older));
        assertThat(new AiHistoryContext(messages, products, orders, 50).load(message).modelMessages())
                .extracting(Message::getText).containsExactly("新问题", "新回答");
    }

    @Test
    void historyUsesOnlyLiveProductsAndOwnedOrdersWithoutOldCardPayloads() {
        ProductInfo available = new ProductInfo();
        available.setProductId("P1");
        OrderInfo owned = new OrderInfo();
        owned.setUserId(message.getUserId());
        owned.setOrderId("O1");
        OrderInfo foreign = new OrderInfo();
        foreign.setUserId("OTHER00001");
        foreign.setOrderId("O2");
        when(messages.findListByParam(any())).thenReturn(List.of(
                round("商品", "旧商品价格", "product_search", "[\"P1\",\"P2\"]"),
                round("订单", "旧订单详情", "query_order", "[\"O1\",\"O2\"]")));
        when(products.findListByParam(any())).thenReturn(List.of(available));
        when(orders.findListByParam(any())).thenReturn(List.of(owned, foreign));
        List<Message> history = new AiHistoryContext(messages, products, orders, 2048).load(message).modelMessages();
        assertThat(history).extracting(Message::getText)
                .containsExactly("订单", "可引用订单ID [\"O1\"]", "商品", "可引用商品ID [\"P1\"]");
        verify(products).findListByParam(argThat(query -> query.getStatus().equals(ProductStatusEnum.ON_SALE.getStatus())));
        verify(orders).findListByParam(argThat(query -> message.getUserId().equals(query.getUserId())
                && List.of(query.getExecuteOrderStatusList()).contains(OrderStatusEnum.DELETE.getStatus())));
    }

    private static AgentMessage round(String question, String answer, String type, String ids) {
        AgentMessage message = new AgentMessage();
        message.setUserMessage(question);
        message.setAssistantMessage(answer);
        message.setBizType(type);
        message.setBizData(ids);
        return message;
    }
}
