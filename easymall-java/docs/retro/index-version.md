# 为什么下架商品和旧 FAQ 还能被搜到

[首页](../../../README.md) · [原始排查记录](../verification/13-vector-document-lifecycle.md) · [索引集成测试](../../easymall-web/src/test/java/com/easymall/component/SearchProjectionEsIT.java)

## 故障从哪里开始

开发环境有 4 条旧 FAQ。清理程序按 `metadata.questionId.keyword` 过滤，命中 0 条。检查映射后发现真实字段为 `long`，改用数值字段才命中全部 4 条。同一时期还有 234 条没有 `syncVersion` 的商品文档，涉及 31 件在售商品。只看批量写入成功数，无法判断旧知识是否仍会进入回答。

另一个问题是任务可能乱序。假设商品上一版有 8 GB 和 16 GB 两种规格，新版删除了 8 GB。即使新版写入成功，前一轮超时的 Worker 仍可能晚到。旧 SKU 的向量仍然相似，检索排序无法识别它在业务上已经失效。

## 一次更新怎样发布

| 阶段 | 具体动作 | 失败时保留的约束 |
|---|---|---|
| 业务变更 | 在 MySQL 记录商品或 FAQ 请求版本并登记任务 | 更新可以重试，查询能识别待发布状态 |
| 构建文档 | Worker 回源读取商品和规格，按对象、版本构造文档 | 旧任务没有资格把历史快照当成最新结果发布 |
| 写入与清理 | 批次完成并刷新索引后，按业务类型、ID 和旧版本精确清理 | 根据实际字段映射选择数值或 keyword，避免误删其他对象 |
| 发布 | 校验任务租约和当前请求版本，条件更新发布版本 | 租约失效的旧 Worker 不能覆盖已发布的新版本 |
| 查询 | 过滤不可见文档，再回查 SKU 当前价格、库存及商品状态 | 旧向量命中不等于前端能展示该商品 |

关键实现见 [SearchSyncService](../../easymall-common/src/main/java/com/easymall/sync/SearchSyncService.java)、[RagDataTask](../../easymall-web/src/main/java/com/easymall/task/RagDataTask.java) 和 [ProductFactService](../../easymall-web/src/main/java/com/easymall/service/ProductFactService.java)。

## 为什么没有每次先删光再重建

删除成功后如果 Embedding 请求超时，原有内容和新内容都会缺失。对所有商品做全量重建也会重复支付向量计算成本。按业务对象和版本更新可以缩小影响范围，代价是需要任务表、租约、旧文档清理和同步状态巡检。

版本机制也有取舍。严格读取时，如果数据库已经请求新版本而索引尚未发布，候选可能暂时减少。对没有同步状态的历史数据，系统保留兼容开关。关闭 `rag.vector.allow-legacy-documents` 前，应确认存量同步完成、待发布数为零，再检查无版本文档。

## 怎样证明确实修复

执行[隔离集成入口](../../../README.md#隔离环境)，查看 `SearchProjectionEsIT` 中的数值与文本映射、商品编辑移除 SKU、下架、过期租约晚写用例。排查线上类似现象时，按业务 ID 对照请求版本、发布版本、任务租约、ES 文档版本，最后核对展示卡上的 SKU。只有最后一步能解释用户为什么看到了这条记录。
