package com.easymall.component.faq;

import com.easymall.entity.po.RagQuestion;
import com.easymall.entity.query.RagQuestionQuery;
import com.easymall.mappers.RagQuestionMapper;
import com.easymall.task.FaqDocumentChunker;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;
import java.util.*;

/**
 * 步骤 13 已经检查向量可见性。这里按候选 ID 批量取回生效原文，过滤停用、过期、未发布和无版本的知识。
 * 模型生成期间管理员仍可能编辑政策，因此返回前再次读取同一批候选，要求证据集合完全相同。
 */
@Service
public class FaqRetrievalService {
    private final RagQuestionMapper<RagQuestion, RagQuestionQuery> ragQuestionMapper;

    public FaqRetrievalService(RagQuestionMapper<RagQuestion, RagQuestionQuery> ragQuestionMapper) {
        this.ragQuestionMapper = ragQuestionMapper;
    }

    // 同一片段可能在近邻结果中出现多次，使用三元组去重，绝不按标题或文本猜测来源 ID。
    private record Key(int id,long version,int chunk) {}
    // 封装数据库查询结果
    private record Policy(String title,String question,String conditions,String updated,long version,List<String> chunks) {}

    /**
     * 获取 FAQ 源证据
     * 向量库只提供候选的定位信息，不能决定最终正文、更新时间或有效性。
     * 先批量回源，再按相似度顺序分配本轮 F1、F2 等短编号。编号不会跨轮传给模型复用。
     */
    public List<FaqSource> sources(List<Document> documents) {
        var keys = new LinkedHashSet<Key>();
        for (var doc : documents) {
            var meta = doc.getMetadata();
            if (!"faq".equals(meta.get("dataType")) || !(meta.get("syncVersion") instanceof Number version)) {
                continue;
            }
            try {
                keys.add(new Key(Integer.parseInt(String.valueOf(meta.get("questionId"))),version.longValue(),
                        Integer.parseInt(String.valueOf(meta.getOrDefault("chunkIndex",-1)))));
            } catch (NumberFormatException invalid) {
                // 非法索引元数据不会拼接成 SQL，也不会自动退回到其他 FAQ。
            }
        }
        if (keys.isEmpty()) {
            return List.of();
        }
        // 同一 FAQ 可能召回多个片段。按问题 ID 去重后一次查回有效原文，每条答案只切分一次。
        List<Integer> ids = keys.stream().map(Key::id).distinct().toList();
        var rows = new HashMap<Integer, Policy>();
        // 批量查询数据库中的问题，按问题 ID 去重
        for (var faq : ragQuestionMapper.selectPublishedByIds(ids)) {
            // 存储查询结果
            rows.put(faq.questionId(), new Policy(faq.title(), faq.question(), faq.applicableConditions(),
                    faq.updateTime().toString(), faq.publishedVersion(), FaqDocumentChunker.split(faq.answer())));
        }

        // IN 查询不保证顺序。按原始向量排名遍历，并排除仍指向旧发布版本的片段。
        var result = new ArrayList<FaqSource>();
        // 遍历所有候选
        for (var key : keys) {
            // 从存储中获取查询结果
            Policy row = rows.get(key.id());
            if (row == null || row.version()!=key.version() || row.question()==null || row.title()==null) continue;
            // 旧版整条文档没有片段下标，只兼容确实只有一段的问答。长文必须先重建索引。
            int index = key.chunk()==-1 && row.chunks().size()==1 ? 0 : key.chunk();
            // 跳过无效的片段下标
            if (index < 0 || index>=row.chunks().size()) {
                continue;
            }
            // 跳过无效的证据
            String body = row.chunks().get(index);
            if (FaqCitationValidator.unsafe(row.title()+row.question()+body+row.conditions())) {
                continue;
            }
            result.add(new FaqSource("F"+(result.size()+1),key.id(),key.version(),index,
                    row.title(),row.question(),body,row.conditions(),row.updated()));
            // 此处保留本次召回的全部有效片段。第 9 条也可能是目标商品的唯一政策，
            // 或与第 1 条矛盾的同范围政策。等适用范围和冲突检查结束后再限制模型输入。
        }

        return List.copyOf(result);
    }
}
