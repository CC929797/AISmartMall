package com.easymall.component.faq;

import com.easymall.entity.dto.PublishedFaqDTO;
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

    // 同一片段可能在近邻结果中出现多次。切分算法版本决定如何解释 chunkIndex。
    private record Key(int id, long version, int chunk, boolean legacy) {}
    // 旧索引的同一物理段可能拆出多条可引用原文。始终保留原始段号，旧卡片和新版引用都可以追溯。
    private record Passage(int index, String body) {}
    // 同版本同步任务可能重试。若过渡期间出现两种布局，分别缓存，防止下标错位。
    private record Layout(int questionId, boolean legacy) {}

    /** 同一条知识内按索引布局复原段号。精确补召回只使用当前布局，旧向量仍按原有规则解释。 */
    private static List<List<Passage>> passages(String answer, boolean legacy) {
        var chunks = legacy ? FaqDocumentChunker.windows(answer) : FaqDocumentChunker.split(answer);
        var result = new ArrayList<List<Passage>>();
        for (int i = 0; i < chunks.size(); i++) {
            int index = i;
            var parts = legacy && chunks.size() > 1
                    ? FaqDocumentChunker.sections(chunks.get(i)) : List.of(chunks.get(i));
            result.add(parts.stream().map(body -> new Passage(index, body)).toList());
        }
        return result;
    }

    /**
     * 每段索引都带着同一份标准问题，向量排名可能把无关前言排在真正的末条之前。
     * 只比较正文与本轮问题共有的不同相邻字符对，重复的套话不重复计分。
     * 至少命中两对、且严格优于首个向量命中时才补充一条，同分保持原始排名。
     */
    private static Passage bestPassage(String question, List<List<Passage>> chunks, Passage first) {
        if (question == null || question.isBlank() || chunks.size() == 1) return first;
        String query = question.toLowerCase(Locale.ROOT);
        Passage best = first;
        int bestScore = Math.max(1, overlap(query, first.body()));
        for (var chunk : chunks) {
            for (var part : chunk) {
                int score = overlap(query, part.body());
                if (score > bestScore) {
                    bestScore = score;
                    best = part;
                }
            }
        }
        return best;
    }

    /** 比较时忽略英文大小写和标点；返回来源时仍使用原始正文，避免规范化改变条款含义。 */
    private static int overlap(String query, String body) {
        String text = body.toLowerCase(Locale.ROOT);
        var common = new HashSet<String>();
        for (int i = 1; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i - 1)) && Character.isLetterOrDigit(text.charAt(i))) {
                String pair = text.substring(i - 1, i + 1);
                if (query.contains(pair)) common.add(pair);
            }
        }
        return common.size();
    }

    /** 忽略大小写、空白及句末问号等，不删除型号内部的小数点、连字符或表示否定的文字。 */
    private static String phrase(String text) {
        return Objects.toString(text, "").toLowerCase(Locale.ROOT)
                .replaceAll("(?U)\\s+", "").replaceFirst("[?？!！。．.]+$", "");
    }

    /** 只查询已经发布且当前有效的问法。空白和纯标点不能触发问答，避免把缺失别名视为命中。 */
    List<Integer> exactIds(String question) {
        String key = phrase(question);
        return key.isEmpty() ? List.of() : ragQuestionMapper.selectPublishedQuestionIds(key);
    }

    /** 在回源后的真实字段上比较完整问句。忽略旧库中格式损坏的别名，标准问题和向量仍可使用。 */
    private static FaqSource.Match match(String query, PublishedFaqDTO faq) {
        if (query.isEmpty()) return FaqSource.Match.SEMANTIC;
        if (query.equals(phrase(faq.question()))) return FaqSource.Match.STANDARD;
        String json = faq.similarQuestion();
        if (json != null && !json.isBlank()) {
            try {
                var aliases = com.alibaba.fastjson2.JSON.parseArray(json);
                if (aliases != null && aliases.stream().anyMatch(a -> a instanceof String s && query.equals(phrase(s)))) {
                    return FaqSource.Match.ALIAS;
                }
            } catch (com.alibaba.fastjson2.JSONException invalid) {
                // 不把无法解析的 JSON 当成一整句用户问法，也不把原文写入日志。
            }
        }
        return FaqSource.Match.SEMANTIC;
    }

    /** 保留仅按向量定位的调用方式，不传入用户原话时不额外寻找其他段落。 */
    public List<FaqSource> sources(List<Document> documents) {
        return sources(documents, "");
    }

    /**
     * 获取 FAQ 源证据
     * 向量库只提供候选的定位信息，不能决定最终正文、更新时间或有效性。
     * 先批量回源，再按相似度顺序分配本轮 F1、F2 等短编号。编号不会跨轮传给模型复用。
     */
    public List<FaqSource> sources(List<Document> documents, String question) {
        var keys = new LinkedHashSet<Key>();
        for (var doc : documents) {
            var meta = doc.getMetadata();
            if (!"faq".equals(meta.get("dataType")) || !(meta.get("syncVersion") instanceof Number version)) {
                continue;
            }
            // 仅无标记的历史文档走旧窗口算法，未知版本不能猜测对应的条款位置。
            Object layout = meta.get("chunkLayout");
            if (layout != null && !FaqDocumentChunker.LAYOUT.equals(layout)) {
                continue;
            }
            try {
                keys.add(new Key(Integer.parseInt(String.valueOf(meta.get("questionId"))),version.longValue(),
                        Integer.parseInt(String.valueOf(meta.getOrDefault("chunkIndex",-1))), layout == null));
            } catch (NumberFormatException invalid) {
                // 非法索引元数据不会拼接成 SQL，也不会自动退回到其他 FAQ。
            }
        }
        // 两路召回先按知识编号合并。即使向量没有命中，管理员维护的整句问法仍能定位到原文。
        // 每次回查都重新查询精确候选，生成期间有同题冲突条款上线时，两次快照将不再相等。
        var exact = exactIds(question);
        var ids = new LinkedHashSet<>(exact);
        keys.forEach(key -> ids.add(key.id()));
        if (ids.isEmpty()) {
            return List.of();
        }
        // 同一 FAQ 可能召回多个片段。按问题 ID 去重后一次查回有效原文，每条答案只切分一次。
        var rows = new HashMap<Integer, PublishedFaqDTO>();
        // 批量查询数据库中的问题，按问题 ID 去重
        for (var faq : ragQuestionMapper.selectPublishedByIds(List.copyOf(ids))) {
            rows.put(faq.questionId(), faq);
        }

        // 已有有效向量时尊重原片段和布局。缺失时从第一段开始，复用 bestPassage 搜索真正相关的末段。
        // 不能用旧向量的段号定位新版答案，旧版本仍会在下方被排除。
        for (var id : exact) {
            var row = rows.get(id);
            if (row != null && keys.stream().noneMatch(k -> k.id() == id && k.version() == row.publishedVersion())) {
                keys.add(new Key(id, row.publishedVersion(), 0, false));
            }
        }
        var matches = new HashMap<Integer, FaqSource.Match>();
        var query = phrase(question);

        // IN 查询不保证顺序。按原始向量排名遍历，并排除仍指向旧发布版本的片段。
        var result = new ArrayList<FaqSource>();
        // 先核对版本再缓存切分结果。检索中可能同时出现上一版和当前版的文档。
        var policies = new HashMap<Layout, List<List<Passage>>>();
        var emitted = new HashMap<Integer, Set<Passage>>();
        // 遍历所有候选
        for (var key : keys) {
            // 从存储中获取查询结果
            var faq = rows.get(key.id());
            if (faq == null || faq.publishedVersion()!=key.version() || faq.question()==null || faq.title()==null) continue;
            var chunks = policies.computeIfAbsent(new Layout(key.id(), key.legacy()),
                    ignored -> passages(faq.answer(), key.legacy()));
            // 旧版整条文档没有片段下标，只兼容确实只有一段的问答。长文必须先重建索引。
            int index = key.chunk()==-1 && chunks.size()==1 ? 0 : key.chunk();
            // 跳过无效的片段下标
            if (index < 0 || index>=chunks.size()) {
                continue;
            }
            // 第一次有效命中才尝试定位同版本的相关条款。其余向量命中仍全部保留，交给后续范围和冲突判断。
            var seen = emitted.computeIfAbsent(key.id(), ignored -> new LinkedHashSet<>());
            var parts = new ArrayList<>(chunks.get(index));
            if (seen.isEmpty()) parts.add(0, bestPassage(question, chunks, parts.getFirst()));
            for (var part : parts) {
                // 新补充的条款同样必须通过指令过滤，不能借助同篇安全段落绕过校验。
                if (!seen.add(part) || FaqCitationValidator.unsafe(faq.title()+faq.question()+part.body()+faq.applicableConditions())) continue;
                result.add(new FaqSource("F"+(result.size()+1),key.id(),key.version(),part.index(),
                        faq.title(),faq.question(),part.body(),faq.applicableConditions(),faq.updateTime().toString(),
                        matches.computeIfAbsent(key.id(), ignored -> match(query, faq))));
            }
            // 此处保留本次召回的全部有效片段。第 9 条也可能是目标商品的唯一政策，
            // 或与第 1 条矛盾的同范围政策。等适用范围和冲突检查结束后再限制模型输入。
        }

        return List.copyOf(result);
    }
}
