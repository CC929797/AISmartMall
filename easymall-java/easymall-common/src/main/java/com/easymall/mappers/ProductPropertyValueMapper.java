package com.easymall.mappers;

import com.easymall.entity.query.ShoppingSkuQuery;
import com.easymall.entity.query.ShoppingSkuPhraseQuery;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 *  数据库操作接口
 */
public interface ProductPropertyValueMapper<T,P> extends BaseMapper<T,P> {

	/**
	 * 在商品范围内查找至少有一条合格 SKU 的商品。分类或标题限定商品范围，属性、价格、库存限定同一条规格。
	 *
	 * @param query 已提取的目录及 SKU 条件
	 * @return 筛选并限量后的商品 ID，上层继续核对索引发布状态并选出准确的规格
	 */
	List<String> selectShoppingProductIds(@Param("query") ShoppingSkuQuery query);

	/**
	 * 在一次数据库查询中验证问句的不同分界。商品词限定所属商品，规格文字必须出现在该商品 SKU 绑定的属性值中。
	 *
	 * @param query 候选分界和 SKU 的价格、库存等条件
	 * @return 按目录证据排序的命中项，每项携带商品 ID、SKU 标识和实际采用的分界
	 */
	List<ShoppingSkuPhraseQuery.Match> selectShoppingPhraseMatches(@Param("query") ShoppingSkuPhraseQuery query);

	/**
	 * 根据ProductIdAndPropertyValueId更新
	 */
	 Integer updateByProductIdAndPropertyValueId(@Param("bean") T t,@Param("productId") String productId,@Param("propertyValueId") String propertyValueId);


	/**
	 * 根据ProductIdAndPropertyValueId删除
	 */
	 Integer deleteByProductIdAndPropertyValueId(@Param("productId") String productId,@Param("propertyValueId") String propertyValueId);


	/**
	 * 根据ProductIdAndPropertyValueId获取对象
	 */
	 T selectByProductIdAndPropertyValueId(@Param("productId") String productId,@Param("propertyValueId") String propertyValueId);

	/**
	 * 批量修改属性值
	 */
	void updateBatch(@Param("productId") String productId,@Param("dataList") List<T> dataList);

	/**
	 * 批量删除属性值
	 */
	void deleteBatch(@Param("productId") String productId,@Param("dataList") List<T> dataList);
}
