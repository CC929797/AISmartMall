package com.easymall.service.Impl;

import java.util.Date;
import com.easymall.exception.BusinessException;
import java.util.List;

import com.easymall.sync.SearchSyncService;
import org.springframework.transaction.annotation.Transactional;
import jakarta.annotation.Resource;

import org.springframework.stereotype.Service;

import com.easymall.entity.enums.PageSize;
import com.easymall.entity.query.RagQuestionQuery;
import com.easymall.entity.po.RagQuestion;
import com.easymall.entity.vo.PaginationResultVO;
import com.easymall.entity.query.SimplePage;
import com.easymall.mappers.RagQuestionMapper;
import com.easymall.service.RagQuestionService;
import com.easymall.utils.StringTools;


/**
 * rag问题 业务接口实现
 */
@Service("ragQuestionService")
public class RagQuestionServiceImpl implements RagQuestionService {

	@Resource
	private RagQuestionMapper<RagQuestion, RagQuestionQuery> ragQuestionMapper;

	@Resource
	private SearchSyncService searchSyncService;
	/**
	 * 根据条件查询列表
	 */
	@Override
	public List<RagQuestion> findListByParam(RagQuestionQuery param) {
		return this.ragQuestionMapper.selectList(param);
	}

	/**
	 * 根据条件查询列表
	 */
	@Override
	public Integer findCountByParam(RagQuestionQuery param) {
		return this.ragQuestionMapper.selectCount(param);
	}

	/**
	 * 分页查询方法
	 */
	@Override
	public PaginationResultVO<RagQuestion> findListByPage(RagQuestionQuery param) {
		int count = this.findCountByParam(param);
		int pageSize = param.getPageSize() == null ? PageSize.SIZE15.getSize() : param.getPageSize();

		SimplePage page = new SimplePage(param.getPageNo(), count, pageSize);
		param.setSimplePage(page);
		List<RagQuestion> list = this.findListByParam(param);
		PaginationResultVO<RagQuestion> result = new PaginationResultVO(count, page.getPageSize(), page.getPageNo(), page.getPageTotal(), list);
		return result;
	}

	/**
	 * 新增
	 */
	@Override
	public Integer add(RagQuestion bean) {
		return this.ragQuestionMapper.insert(bean);
	}

	/**
	 * 批量新增
	 */
	@Override
	public Integer addBatch(List<RagQuestion> listBean) {
		if (listBean == null || listBean.isEmpty()) {
			return 0;
		}
		return this.ragQuestionMapper.insertBatch(listBean);
	}

	/**
	 * 批量新增或者修改
	 */
	@Override
	public Integer addOrUpdateBatch(List<RagQuestion> listBean) {
		if (listBean == null || listBean.isEmpty()) {
			return 0;
		}
		return this.ragQuestionMapper.insertOrUpdateBatch(listBean);
	}

	/**
	 * 多条件更新
	 */
	@Override
	public Integer updateByParam(RagQuestion bean, RagQuestionQuery param) {
		StringTools.checkParam(param);
		return this.ragQuestionMapper.updateByParam(bean, param);
	}

	/**
	 * 多条件删除
	 */
	@Override
	public Integer deleteByParam(RagQuestionQuery param) {
		StringTools.checkParam(param);
		return this.ragQuestionMapper.deleteByParam(param);
	}

	/**
	 * 根据QuestionId获取对象
	 */
	@Override
	public RagQuestion getRagQuestionByQuestionId(Integer questionId) {
		return this.ragQuestionMapper.selectByQuestionId(questionId);
	}

	/**
	 * 根据QuestionId修改
	 */
	@Override
	public Integer updateRagQuestionByQuestionId(RagQuestion bean, Integer questionId) {
		return this.ragQuestionMapper.updateByQuestionId(bean, questionId);
	}

	/**
	 * 根据QuestionId删除
	 */
	@Override
	public Integer deleteRagQuestionByQuestionId(Integer questionId) {
		return this.ragQuestionMapper.deleteByQuestionId(questionId);
	}

	/**
	 * 新增/修改Rag问题
	 * @param ragQuestion
	 */
	@Override
	@Transactional(rollbackFor = Exception.class)
	public void saveRagQuestion(RagQuestion ragQuestion) {
		// 统一由服务端写入修改时间。未来生效的政策可提前索引，在线查询按实际时间判断。
		if (ragQuestion.getQuestion() == null || ragQuestion.getQuestion().isBlank()
				|| ragQuestion.getAnswer() == null || ragQuestion.getAnswer().isBlank()) {
			throw new BusinessException("问题和答案不能为空");
		}
		// 验证有效期
		if (ragQuestion.getEffectiveFrom() != null && ragQuestion.getEffectiveTo() != null
				&& !ragQuestion.getEffectiveFrom().before(ragQuestion.getEffectiveTo())) {
			throw new BusinessException("结束时间必须晚于生效时间");
		}
		// 验证启用状态
		if (ragQuestion.getEnabled() != null && ragQuestion.getEnabled() != 0 && ragQuestion.getEnabled() != 1) {
			throw new BusinessException("知识启用状态无效");
		}
		// 与 MySQL 字段长度一致，避免截断适用范围后改变原意。TEXT 的限制按 UTF-8 字节数计算。
		if (ragQuestion.getQuestion().length() > 150
				|| (ragQuestion.getTitle() != null && ragQuestion.getTitle().length() > 150)
				|| (ragQuestion.getSimilarQuestion() != null && ragQuestion.getSimilarQuestion().length() > 1000)
				|| (ragQuestion.getApplicableConditions() != null && ragQuestion.getApplicableConditions().length() > 500)
				|| ragQuestion.getAnswer().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65535) {
			throw new BusinessException("问题、标题、相似问法、适用条件或答案过长，请精简或拆分政策");
		}
		// 标识本次是后台完整编辑，允许清空旧有效期。持久化时间使用数据库时钟，与检索的 NOW() 一致。
		ragQuestion.setUpdateTime(new Date());
		ragQuestion.setCreateTime(null);
		//判断是新增还是修改
		if (ragQuestion.getQuestionId() == null) {
			//新增
			ragQuestion.setCreateTime(new Date());
			this.add(ragQuestion);
		}else {
			//修改
			this.ragQuestionMapper.updateByQuestionId(ragQuestion,ragQuestion.getQuestionId());
		}

		// FAQ 行和向量同步任务同时提交，后台负责补做写入失败的任务。
		searchSyncService.questionChanged(ragQuestion.getQuestionId());
	}

	/**
	 * 删除Rag问题
	 * @param questionId
	 */
	@Override
	@Transactional(rollbackFor = Exception.class)
	public void delRagQuestion(Integer questionId) {
		this.deleteRagQuestionByQuestionId(questionId);

		// 源数据删除后仍保留同步版本，迟到的旧任务无法重新发布这条答案。
		searchSyncService.questionChanged(questionId);
	}
}
