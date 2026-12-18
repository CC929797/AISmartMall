package com.easymall.task;

import com.easymall.entity.po.RagQuestion;
import org.springframework.ai.document.Document;
import java.util.*;

/**
 * 写索引和从数据库重建原文使用完全相同的规则，避免向量中相同问句对应错误的段落。
 */
public final class FaqDocumentChunker {
    private FaqDocumentChunker() {}
    private static final int LIMIT = 800;

    /**
     * 短答案整段保留。长政策先按段落，再按中文句号等句界处理，限制超长单句且不截断代理对。
     */
    public static List<String> split(String answer) {
        if (answer == null || answer.isBlank()) return List.of();
        String text = answer.strip();
        if (text.length() <= LIMIT) return List.of(text);
        var chunks = new ArrayList<String>();
        while (text.length() > LIMIT) {
            int end = text.lastIndexOf('\n',LIMIT-1)+1;
            if (end == 0) {
                end = LIMIT;
                while (end > 0 && "。！？；".indexOf(text.charAt(end-1)) < 0) end--;
            }
            if (end == 0) end = Character.isHighSurrogate(text.charAt(LIMIT-1)) ? LIMIT-1 : LIMIT;
            chunks.add(text.substring(0,end).strip());
            text = text.substring(end).strip();
        }
        if (!text.isEmpty()) chunks.add(text);
        return List.copyOf(chunks);
    }

    /**
     * 同一版本重试生成相同 ID。短 FAQ 继续使用原 ID，长文附加从 0 开始的片段号。
     */
    public static List<Document> documents(RagQuestion faq,String id,long version) {
        // 按段落和句号切分答案
        List<String> chunks = split(faq.getAnswer());
        // 获取标题和适用条件
        String title = faq.getTitle() == null || faq.getTitle().isBlank() ? faq.getQuestion() : faq.getTitle();
        // 获取适用条件
        String conditions = Objects.toString(faq.getApplicableConditions(),"");
        // 获取相似问题
        String similar = Objects.toString(faq.getSimilarQuestion(),"");
        // 供嵌入模型使用的文本只保留有检索价值的内容。每条知识重复添加“相似问题”“答案”
        // 等字段标签会稀释短问句的匹配度。展示用的字段名与编号由服务器生成，无需模型解析文本。
        String prefix = (Objects.equals(title,faq.getQuestion()) ? "" : title + "\n") + faq.getQuestion()
                + (similar.isBlank() ? "" : "\n" + similar)
                + (conditions.isBlank() ? "" : "\n" + conditions);
        // 准备输出列表
        var out = new ArrayList<Document>();
        for (int i=0; i<chunks.size(); i++) {
            // 准备元数据
            var meta = new HashMap<String,Object>();
            // 填充元数据
            meta.put("dataType","faq");
            meta.put("questionId",id);
            meta.put("syncVersion",version);
            meta.put("chunkIndex",i);
            meta.put("title",title);
            meta.put("applicableConditions",conditions);
            // 填充更新时间
            if (faq.getUpdateTime()!=null) {
                meta.put("updatedAtMillis",faq.getUpdateTime().getTime());
            }
            // 设置文档 ID
            String key = "faq:" + id + ":" + version + (chunks.size()==1 ? "" : ":" + i);
            // 把元数据和文本添加到输出列表
            out.add(new Document(key,prefix + "\n" + chunks.get(i),meta));
        }
        return out;
    }
}
