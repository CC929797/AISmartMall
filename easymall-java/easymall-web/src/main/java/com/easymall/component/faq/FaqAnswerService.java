package com.easymall.component.faq;

import com.easymall.service.PromptVersionService.Snapshot;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.List;

/**
 * 生成前和生成后分别执行，二者之间不持有数据库连接或事务。
 */
@Service
public class FaqAnswerService {
    // 目前没有连接人工客服或工单系统。这里只提供可复制的草稿，故意不填入手机号、地址或订单号。
    private static final String DRAFT = "\n\n咨询草稿（仅供复制，尚未提交，当前未接入人工客服）\n\n"
            + "商品或型号____，购买时间____，想确认的规则及具体情况____。请协助核实适用条件。";
    public static final String UNKNOWN = "目前没有足够的有效政策依据，暂时无法确认。请补充商品名称、类型或具体问题，也可以查看商品详情页的售后说明。" + DRAFT;
    public static final String CONFLICT = "查到的规则或适用范围不一致，暂时无法确认。请说明商品类型及适用情况，例如是否定制、是否拆封。" + DRAFT;
    private final FaqRetrievalService retrieval;

    public FaqAnswerService(FaqRetrievalService retrieval) {
        this.retrieval = retrieval;
    }

    /**
     * 与本轮候选一起保存，历史页面可展开查看当时的原文；再次提问必须重新检索。
     */
    public record FaqAnswer(String answer,List<FaqSource> sources,long promptVersion,String promptHash,String evaluationId) {}
    /**
     * 同时保留回源快照和模型可见的来源，两者用途不同。
     * @param documents 原始向量命中，仅用于再次回源定位
     * @param candidates 第一次回源的完整有效集合，用于发现生成期间发生的版本、状态或内容变化
     * @param sources 本轮允许模型使用的片段。经过范围筛选和数量限制，按保留顺序重新编号
     * @param clarification 有值时直接澄清，不向模型发送候选正文
     */
    public record Evidence(List<Document> documents, List<FaqSource> candidates,
                           List<FaqSource> sources, String clarification) {}

    /**
     * 不带用户问题的回源检查沿用保守策略，保留所有范围。在线问答使用带原话的重载。
     */
    public Evidence prepare(List<Document> documents) {
        return prepare("", documents);
    }

    /**
     * 先用本轮问题确定哪些条款适用，再在这些条款之间判定冲突。
     * 例如样品盒与配件的退货天数可以不同，但同一款样品盒的三天和三十天必须一起核对。
     * 即使互相矛盾的片段排在模型的输入上限之外，也应在调用模型前返回澄清。
     */
    public Evidence prepare(String question, List<Document> documents) {
        // 获取检索到的文档的来源
        var candidates = retrieval.sources(documents);
        // 筛选适用的来源
        var applicable = FaqScopeSelector.select(question, candidates);
        // 确定澄清内容,判断来源是否为空且是否冲突
        String clarification = applicable.isEmpty() ? UNKNOWN
                : FaqCitationValidator.conflicting(applicable) ? CONFLICT : null;

        // 沿用最多 8 段的提示词预算。只重排本轮的 F 编号，真实 FAQ ID、发布版本和段号保持不变。
        var sources = new ArrayList<FaqSource>();
        // 重排编号
        for (var s : applicable.stream().limit(8).toList()) {
            sources.add(new FaqSource("F" + (sources.size() + 1), s.questionId(), s.version(), s.chunkIndex(),
                    s.title(), s.question(), s.content(), s.applicableConditions(), s.updateTime()));
        }
        // 返回证据
        return new Evidence(documents, candidates, List.copyOf(sources), clarification);
    }

    /**
     * 校验证据来源和内容
     * 返回 null 表示整份回答不具备展示条件。拒绝部分采纳，防止被忽略的那一条引用恰好包含例外条件。
     * 二次回查发生在模型响应之后，可识别等待期间的下架、改版和到期。
     * @param evidence 证据列表
     * @param response 模型输出
     * @param template 模板快照
     */
    public FaqAnswer verify(Evidence evidence,String response,Snapshot template) {
        // 只接受本轮展示给模型的编号和逐字原文。不能凭筛选前的 F 编号引用其他商品的政策。
        if (evidence.clarification() != null) return null;
        var selected = FaqCitationValidator.validate(response,evidence.sources());
        // 两次都对比未裁剪的回源结果。若拿筛选后的列表与完整回源列表比较，只要剔除了配件就会误拒答。
        if (selected.isEmpty() || !evidence.candidates().equals(retrieval.sources(evidence.documents()))) {
            return null;
        }
        // 正文从数据库片段拼出。模型输出仅用于选择和核对，不能提供新的事实或跳转地址。
        return new FaqAnswer(String.join("\n",selected.stream().map(FaqSource::content).toList()),
                selected,template.version(),template.hash(),template.evaluationId());
    }
}
