package com.easymall.service.Impl;

import java.util.Date;
import java.util.List;

import com.easymall.entity.enums.*;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.OrderItem;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.entity.query.OrderItemQuery;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.mappers.OrderItemMapper;
import jakarta.annotation.Resource;

import org.aspectj.weaver.ast.Or;
import org.springframework.stereotype.Service;

import com.easymall.entity.query.OrderCommentQuery;
import com.easymall.entity.po.OrderComment;
import com.easymall.entity.vo.PaginationResultVO;
import com.easymall.entity.query.SimplePage;
import com.easymall.mappers.OrderCommentMapper;
import com.easymall.service.OrderCommentService;
import com.easymall.utils.StringTools;
import com.easymall.validation.AiCommentInputs;
import org.springframework.transaction.annotation.Transactional;


/**
 *  业务接口实现
 */
@Service("orderCommentService")
public class OrderCommentServiceImpl implements OrderCommentService {

	@Resource
	private OrderCommentMapper<OrderComment, OrderCommentQuery> orderCommentMapper;
	@Resource
	private OrderInfoMapper<OrderInfo, OrderInfoQuery> orderInfoMapper;
	@Resource
	private OrderItemMapper<OrderItem, OrderItemQuery> orderItemMapper;

	/**
	 * 根据条件查询列表
	 */
	@Override
	public List<OrderComment> findListByParam(OrderCommentQuery param) {
		return this.orderCommentMapper.selectList(param);
	}

	/**
	 * 根据条件查询列表
	 */
	@Override
	public Integer findCountByParam(OrderCommentQuery param) {
		return this.orderCommentMapper.selectCount(param);
	}

	/**
	 * 分页查询方法
	 */
	@Override
	public PaginationResultVO<OrderComment> findListByPage(OrderCommentQuery param) {
		int count = this.findCountByParam(param);
		int pageSize = param.getPageSize() == null ? PageSize.SIZE15.getSize() : param.getPageSize();

		SimplePage page = new SimplePage(param.getPageNo(), count, pageSize);
		param.setSimplePage(page);
		List<OrderComment> list = this.findListByParam(param);
		PaginationResultVO<OrderComment> result = new PaginationResultVO(count, page.getPageSize(), page.getPageNo(), page.getPageTotal(), list);
		return result;
	}

	/**
	 * 新增
	 */
	@Override
	public Integer add(OrderComment bean) {
		return this.orderCommentMapper.insert(bean);
	}

	/**
	 * 批量新增
	 */
	@Override
	public Integer addBatch(List<OrderComment> listBean) {
		if (listBean == null || listBean.isEmpty()) {
			return 0;
		}
		return this.orderCommentMapper.insertBatch(listBean);
	}

	/**
	 * 批量新增或者修改
	 */
	@Override
	public Integer addOrUpdateBatch(List<OrderComment> listBean) {
		if (listBean == null || listBean.isEmpty()) {
			return 0;
		}
		return this.orderCommentMapper.insertOrUpdateBatch(listBean);
	}

	/**
	 * 多条件更新
	 */
	@Override
	public Integer updateByParam(OrderComment bean, OrderCommentQuery param) {
		StringTools.checkParam(param);
		return this.orderCommentMapper.updateByParam(bean, param);
	}

	/**
	 * 多条件删除
	 */
	@Override
	public Integer deleteByParam(OrderCommentQuery param) {
		StringTools.checkParam(param);
		return this.orderCommentMapper.deleteByParam(param);
	}

	/**
	 * 根据OrderId获取对象
	 */
	@Override
	public OrderComment getOrderCommentByOrderId(String orderId) {
		return this.orderCommentMapper.selectByOrderId(orderId);
	}

	/**
	 * 根据OrderId修改
	 */
	@Override
	public Integer updateOrderCommentByOrderId(OrderComment bean, String orderId) {
		return this.orderCommentMapper.updateByOrderId(bean, orderId);
	}

	/**
	 * 根据OrderId删除
	 */
	@Override
	public Integer deleteOrderCommentByOrderId(String orderId) {
		return this.orderCommentMapper.deleteByOrderId(orderId);
	}

	/**
	 * 提交评价
	 * @param userId 用户ID
	 * @param orderId 订单ID
	 * @param commentContent 评价内容
	 * @param commentImages 评价图片
	 * @param star 评价星级
	 */
	@Override
	@Transactional(rollbackFor = Exception.class)
	public void postComment(String userId, String orderId, String commentContent, String commentImages, Integer star) {
		saveComment(userId, orderId, null, commentContent, commentImages, star);
	}

	/**
	 * 助手必须指定已确认的明细；原有订单页仍默认选第一件商品。
	 */
	@Override
	@Transactional(rollbackFor = Exception.class)
	public void postItemComment(String userId, String orderId, String itemId, String content, Integer star) {
		// 校验输入
		if (itemId == null || itemId.isBlank()) {
			throw new BusinessException("请选择评价商品");
		}
		saveComment(userId, orderId, itemId, content, null, star);
	}

	/**
	 * 共用归属、状态和唯一性检查。条件更新与评价落库在同一事务内，任一步失败都回滚。
	 */
	private void saveComment(String userId, String orderId, String itemId, String commentContent, String commentImages, Integer star) {
		// 先校验输入，再查询归属和修改状态，MCP 等直接调用也不能绕过规模限制。
		AiCommentInputs.requireComment(userId, orderId, commentContent, commentImages, star);
		OrderInfo orderInfo = orderInfoMapper.selectByOrderId(orderId);
		if (orderInfo == null || !orderInfo.getUserId().equals(userId)) {
			throw new BusinessException(ResponseCodeEnum.CODE_600);
		}
		if (!OrderStatusEnum.COMPLETED.getStatus().equals(orderInfo.getOrderStatus())){
			throw new BusinessException("抱歉订单没有确认收货，无法进行评价,请先确认收获再评价");
		}
		if (!OrderCommentStatusEnum.NOT_EVALUATED.getStatus().equals(orderInfo.getCommentStatus())){
			throw new BusinessException("已经评价无法再次评价");
		}

		OrderInfo updateInfo = new OrderInfo();
		updateInfo.setCommentStatus(OrderCommentStatusEnum.EVALUATED.getStatus());

		OrderInfoQuery orderInfoQuery = new OrderInfoQuery();
		orderInfoQuery.setOrderId(orderId);
		orderInfoQuery.setCommentStatus(OrderCommentStatusEnum.NOT_EVALUATED.getStatus());
		Integer updateCount = orderInfoMapper.updateByParam(updateInfo, orderInfoQuery);
		if (updateCount == 0) {
			throw new BusinessException("已经评价无法再次评价");
		}

		// 仅从当前订单仍正常的明细中选择，找不到时禁止换成其他商品。
		OrderItemQuery orderItemQuery = new OrderItemQuery();
		orderItemQuery.setOrderId(orderId);
		orderItemQuery.setOrderItemStatus(OrderItemStatusEnum.NORMAL.getStatus());
		List<OrderItem> orderItems = orderItemMapper.selectList(orderItemQuery);
		
		OrderItem orderItem = orderItems.stream().filter(item -> itemId == null || itemId.equals(item.getOrderItemId()))
				.findFirst().orElseThrow(() -> new BusinessException("订单明细已失效，请重新选择"));

		OrderComment orderComment = new OrderComment();
		orderComment.setPropertyInfo(orderItem.getPropertyInfo());
		orderComment.setProductId(orderItem.getProductId());
		orderComment.setCommentContent(commentContent);
		orderComment.setCommentImages(commentImages);
		orderComment.setOrderId(orderId);
		orderComment.setUserId(userId);
		orderComment.setCommentTime(new Date());
		orderComment.setStar(star);
		if (orderCommentMapper.insert(orderComment) != 1) {
			throw new BusinessException("评价保存失败");
		}
	}

	/**
	 * 追加评价
	 * @param userId 用户ID
	 * @param orderId 订单ID
	 * @param reCommentContent 评价内容
	 * @param reCommentImages 评价图片
	 */
	@Override
	@Transactional(rollbackFor = Exception.class)
	public void postReComment(String userId, String orderId, String reCommentContent, String reCommentImages) {
		AiCommentInputs.requireReComment(userId, orderId, reCommentContent, reCommentImages);
		OrderInfo orderInfo = orderInfoMapper.selectByOrderId(orderId);
		if (orderInfo == null || !orderInfo.getUserId().equals(userId)) {
			throw new BusinessException(ResponseCodeEnum.CODE_600);
		}
		if (!OrderCommentStatusEnum.EVALUATED.getStatus().equals(orderInfo.getCommentStatus())){
			throw new BusinessException("已经追评");
		}

		OrderInfo updateInfo = new OrderInfo();
		updateInfo.setCommentStatus(OrderCommentStatusEnum.ADDITIONAL_EVALUATED.getStatus());

		OrderInfoQuery orderInfoQuery = new OrderInfoQuery();
		orderInfoQuery.setOrderId(orderId);
		orderInfoQuery.setCommentStatus(OrderCommentStatusEnum.EVALUATED.getStatus());
		Integer updateCount = orderInfoMapper.updateByParam(updateInfo, orderInfoQuery);
		if (updateCount == 0) {
			throw new BusinessException("已经追评无法再次追评");
		}

		//更新评价订单中的追评
		OrderComment orderComment = new OrderComment();
		orderComment.setRecommentContent(reCommentContent);
		orderComment.setRecommentImages(reCommentImages);
		orderComment.setRecommentTime(new Date());
		orderCommentMapper.updateByOrderId(orderComment, orderId);
	}

	/**
	 * 商家回复
	 * @param orderId 订单ID
	 * @param commentBizReply 回复内容
	 */
	@Override
	public void postBizComment(String orderId, String commentBizReply) {
		OrderInfo orderInfo = orderInfoMapper.selectByOrderId(orderId);
		if(OrderCommentStatusEnum.NOT_EVALUATED.getStatus().equals(orderInfo.getCommentStatus())){
			throw new BusinessException("无法进行商家回复");
		}
		//更新评价订单中的商家回复
		OrderComment orderComment = new OrderComment();
		orderComment.setCommentBizReply(commentBizReply);
		orderCommentMapper.updateByOrderId(orderComment, orderId);
	}
}
