package com.easymall.mappers;

import com.easymall.entity.dto.PublishedFaqDTO;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * rag问题 数据库操作接口
 */
public interface RagQuestionMapper<T,P> extends BaseMapper<T,P> {

	/**
	 * 根据QuestionId更新
	 */
	 Integer updateByQuestionId(@Param("bean") T t,@Param("questionId") Integer questionId);


	/**
	 * 根据QuestionId删除
	 */
	 Integer deleteByQuestionId(@Param("questionId") Integer questionId);


	/**
	 * 根据QuestionId获取对象
	 */
	 T selectByQuestionId(@Param("questionId") Integer questionId);

	/**
	 * 批量回查当前有效且向量索引已同步的 FAQ。返回顺序由数据库决定，
	 * 调用方需要按照原始召回顺序选取片段，并核对片段版本是否仍与发布版本一致。
	 */
	List<PublishedFaqDTO> selectPublishedByIds(@Param("ids") List<Integer> ids);

}
