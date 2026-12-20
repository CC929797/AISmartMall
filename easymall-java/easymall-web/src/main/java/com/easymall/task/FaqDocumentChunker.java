package com.easymall.task;

import com.easymall.entity.po.RagQuestion;
import org.springframework.ai.document.Document;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 写索引和从数据库重建原文使用完全相同的规则，避免向量中相同问句对应错误的段落。
 */
public final class FaqDocumentChunker {
    private FaqDocumentChunker() {}
    private static final int LIMIT = 800;
    // 知识发布版本与切分算法版本各自独立。旧向量没有此字段，仍按原来的 800 字窗口解释段号。
    public static final String LAYOUT = "clauses-v2";
    // 只把行首的独立条款当作边界，避免把“按第九条执行”或小数、日期从句子中间切开。
    private static final Pattern ARTICLE = Pattern.compile(
            "^(?:第[0-9０-９零〇一二三四五六七八九十百千]+条|[0-9]{1,3}[、.．](?![0-9])|[一二三四五六七八九十]+、)");
    // 例外或补充说明应与前文一起展示，即使编辑者给它单独编号、换行或空了一段。
    private static final Pattern CONTINUATION = Pattern.compile(
            "^[\\s　:：、]*(?:但|除外|例外|特殊情况|不适用|以上|上述|前款|其中|补充说明|注意|备注|另有|仅限|以下情况)");

    /**
     * 短答案继续整体引用。长文按独立条款组织，无编号的长文以空行分段。
     * 同一条款中的普通换行、附带限制和原始标点保留；单条超长才使用原有的窗口切分。
     */
    public static List<String> split(String answer) {
        if (answer == null || answer.isBlank()) return List.of();
        String text = answer.strip();
        if (text.length() <= LIMIT) return List.of(text);
        return sections(text);
    }

    /** 旧长文的一个窗口可能包含数条独立规定。窗口已通过版本和段号校验后，可在窗口内进一步定位。 */
    public static List<String> sections(String text) {
        var result = new ArrayList<String>();
        int start = 0;
        boolean numbered = text.lines().anyMatch(line -> ARTICLE.matcher(line.stripLeading()).find());
        boolean blank = false;
        for (int offset = 0; offset < text.length();) {
            int end = text.indexOf('\n', offset);
            if (end < 0) end = text.length();
            String line = text.substring(offset, end).strip();
            var heading = ARTICLE.matcher(line);
            boolean article = heading.find();
            String subject = article ? line.substring(heading.end()) : line;
            // 第一段可能有总则或前言。只有明确独立的段落才切开，避免逐句摘抄造成承诺失真。
            if (offset > start && !line.isEmpty() && (article || (!numbered && blank))
                    && !CONTINUATION.matcher(subject).find()) {
                result.addAll(windows(text.substring(start, offset)));
                start = offset;
            }
            blank = line.isEmpty();
            offset = end + 1;
        }
        result.addAll(windows(text.substring(start)));
        return List.copyOf(result);
    }

    /**
     * 旧索引依赖本算法的边界。优先取窗口内最后一个换行，再尝试句界，最终不得截断代理对。
     * 读取历史段号时也要用它校验范围，不能把旧索引的第 2 段当作新版第 2 条。
     */
    public static List<String> windows(String answer) {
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
            // 明确记录切分方式，允许旧文档和重新保存后生成的新文档在同一索引中共存。
            meta.put("chunkLayout", LAYOUT);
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
