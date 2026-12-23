package com.easymall.mappers;

import com.easymall.entity.po.OrderItem;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 *  数据库操作接口
 */
public interface ProductSkuMapper<T,P> extends BaseMapper<T,P> {

    /** 同一行同时读取商品公开信息和 SKU 实价、库存。避免拿商品最低价去搭配另一规格的库存。 */
    record ListingRow(String productId, String productName, String cover, String skuId,
                      String propertyValueIds, java.math.BigDecimal price, Integer stock) {}

    List<ListingRow> selectListedVariants(@Param("productId") String productId, @Param("onSale") Integer onSale);

	/**
	 * 根据ProductIdAndPropertyValueIdHash更新
	 */
	 Integer updateByProductIdAndPropertyValueIdHash(@Param("bean") T t,@Param("productId") String productId,@Param("propertyValueIdHash") String propertyValueIdHash);


	/**
	 * 根据ProductIdAndPropertyValueIdHash删除
	 */
	 Integer deleteByProductIdAndPropertyValueIdHash(@Param("productId") String productId,@Param("propertyValueIdHash") String propertyValueIdHash);


	/**
	 * 根据ProductIdAndPropertyValueIdHash获取对象
	 */
	 T selectByProductIdAndPropertyValueIdHash(@Param("productId") String productId,@Param("propertyValueIdHash") String propertyValueIdHash);

	/**
	 * 批量修改sku信息
	 * @param productId
	 * @param dataList
	 */
	 void updateBatch(@Param("productId") String productId,@Param("dataList") List<T> dataList);

	/**
	 * 批量删除sku信息
	 * @param productId
	 * @param dataList
	 */
	void deleteBatch(@Param("productId") String productId,@Param("dataList") List<T> dataList);

	/**
	 * 扣减库存
	 */
	Integer updateStockBatch(@Param("orderItemList") List<OrderItem> orderItemList);

	/**
	 * 扣减单个商品的库存
	 */
	Integer updateStock(@Param("productId") String productId, @Param("propertyValueIdHash") String propertyValueIdHash, @Param("changeStock") Integer changeStock);
}
