package com.easymall.mappers;

import com.easymall.entity.vo.PromptVersionHistoryVO;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 提示词的生效指针、版本正文和发布记录共用一个 Mapper。
 * 三张表按提示词类型关联，发布与回退涉及的写入由 Service 的同一个事务管理。
 */
public interface PromptVersionMapper {
    /** 先读取少量元数据，缓存命中且摘要一致时，无需再从数据库加载模板正文。 */
    record CurrentVersion(long versionNo, String contentHash, String evaluationId) {}

    CurrentVersion selectCurrent(@Param("key") String key);

    /** 按固定版本取正文，避免两次查询之间恰好发布新版本而读到不同的模板。 */
    String selectContent(@Param("key") String key, @Param("version") long version);

    /** 一行对应一个版本，按版本号倒序返回，保留未发布草稿和已回退的历史版本。 */
    List<PromptVersionHistoryVO> selectHistory(@Param("key") String key);

    /** 仅在首次初始化时创建指针，已有的生效版本保持不变。 */
    void ensureCurrent(@Param("key") String key);

    /** 必须在写事务中调用。返回 null 表示尚未初始化，0 是合法的初始版本。 */
    Long selectCurrentForUpdate(@Param("key") String key);

    boolean existsBaseline(@Param("key") String key);

    /** 包括所有未发布的草稿，不能只根据当前生效版本分配新版本号。 */
    long selectMaxVersion(@Param("key") String key);

    int insertVersion(@Param("key") String key, @Param("version") long version,
                      @Param("content") String content, @Param("hash") String hash,
                      @Param("note") String note, @Param("actor") String actor);

    /** 只给内容摘要仍然一致的版本登记检查结果，重复检查保留首次生成的编号。 */
    int saveSmokeResult(@Param("key") String key, @Param("version") long version,
                        @Param("hash") String hash, @Param("evaluationId") String evaluationId,
                        @Param("result") String result, @Param("actor") String actor);

    String selectEvaluationId(@Param("key") String key, @Param("version") long version);

    /** 只有通过检查且正文没有被改动的版本才允许标记为已发布。 */
    int markPublished(@Param("key") String key, @Param("version") long version, @Param("actor") String actor);

    int insertRelease(@Param("key") String key, @Param("previous") long previous,
                      @Param("version") long version, @Param("actor") String actor);

    int updateCurrent(@Param("key") String key, @Param("version") long version);
}
