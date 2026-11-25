package com.easymall.task;

import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.po.ProductPropertyValue;
import com.easymall.entity.po.ProductSku;
import com.easymall.entity.po.RagQuestion;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 根据当前业务数据构造向量文档。同一版本重试时，文档 ID 保持一致。
 */
final class RagDocumentAssembler {
    static final String DATA_TYPE = "dataType";
    static final String PRODUCT_ID = "productId";
    static final String QUESTION_ID = "questionId";
    static final String SYNC_VERSION = "syncVersion";
    static final String SKU_HASH = "skuHash";
    private static final int DESCRIPTION_LIMIT = 500;

    private RagDocumentAssembler() {}

    /**
     * 构造商品文档。
     * 商品同步调用 RagDocumentAssembler.product(...)。
     * 例如一件耳机有红色和蓝色两个 SKU，会生成 3 条文档：一条商品基础文档，两条各带独立规格和 skuHash 的 SKU 文档。
     */
    static List<Document> product(ProductInfo product, List<ProductPropertyValue> properties,
                                  List<ProductSku> skus, long version) {
        String productId = product.getProductId();
        String name = product.getProductName();
        String description = plainDescription(product.getProductDesc());
        String productText = description.isEmpty() ? name : name + "\n描述：" + description;
        String prefix = "product:" + productId + ":" + version;
        var metadata = Map.<String, Object>of(DATA_TYPE, RagDataTypeEnum.PRODUCT.getType(),
                PRODUCT_ID, productId, "productName", name, SYNC_VERSION, version);
        Map<String, String> labels = properties.stream().collect(Collectors.toMap(
                ProductPropertyValue::getPropertyValueId,
                property -> property.getPropertyName() + "：" + property.getPropertyValue(),
                (first, next) -> first));

        List<Document> documents = new ArrayList<>();
        documents.add(new Document(prefix, productText, metadata));
        for (ProductSku sku : skus) {
            String ids = sku.getPropertyValueIds();
            List<String> skuLabels = ids == null || ids.isBlank() ? List.of()
                    : Arrays.stream(ids.split("-")).map(labels::get).filter(Objects::nonNull).toList();
            String hash = sku.getPropertyValueIdHash();
            var skuMetadata = new HashMap<>(metadata);
            skuMetadata.put(SKU_HASH, hash);
            skuMetadata.put("skuList", skuLabels.stream().map(label -> Map.of("property", label)).toList());
            String skuText = skuLabels.isEmpty() ? productText : productText + "\n规格：" + String.join("，", skuLabels);
            documents.add(new Document(prefix + ":" + hash, skuText, Map.copyOf(skuMetadata)));
        }
        return List.copyOf(documents);
    }

    /**
     * 构造 FAQ 文档。
     * FAQ 同步调用 RagDocumentAssembler.faq(...)，把问题、相似问法和答案拼成 1 条文档。
     * */
    static Document faq(RagQuestion question, String questionId, long version) {
        String similar = question.getSimilarQuestion();
        String text = question.getQuestion()
                + (similar == null || similar.isBlank() ? "" : "\n相似问题：" + similar)
                + "\n答案：" + question.getAnswer();
        return new Document("faq:" + questionId + ":" + version, text,
                Map.of(DATA_TYPE, RagDataTypeEnum.FAQ.getType(), QUESTION_ID, questionId, SYNC_VERSION, version));
    }

    /**
     * 保留商品描述中的文字和链接标题，避免图片地址和长描述挤占规格信息。
     * */
    private static String plainDescription(String source) {
        if (source == null || source.isBlank()) {
            return "";
        }
        String text = source.replaceAll("!\\[[^\\[\\]\\r\\n]*\\]\\([^()\\r\\n]*\\)", " ")
                .replaceAll("\\[([^\\[\\]\\r\\n]+)\\]\\([^()\\r\\n]*\\)", "$1")
                .replaceAll("<[^<>\\r\\n]*>", " ")
                .replaceAll("https?://\\S+", " ")
                .replaceAll("(?U)\\s+", " ").strip();
        int length = Math.min(text.codePointCount(0, text.length()), DESCRIPTION_LIMIT);
        return text.substring(0, text.offsetByCodePoints(0, length)).strip();
    }
}
