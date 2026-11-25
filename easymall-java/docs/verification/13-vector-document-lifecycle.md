# 步骤 13 · 商品与 FAQ 向量文档生命周期

## 开发环境发现

- 开发索引 `easymall-index-vectorstore` 的 `metadata.questionId` 为 `long`。按原清理条件 `metadata.questionId.keyword` 做只读计数，四条存量 FAQ 共命中零条，改用数值字段后命中四条。
- 检查时有 234 条无 `syncVersion` 的商品文档，对应 31 件在售商品。另有 4 条无版本的 FAQ，均对应现有问答。这些对象尚无各自的向量同步状态，补同步期间通过兼容规则参与检索。

## 实现

- 清理时读取目标索引的字段能力，按数值字段或确切的 `keyword` 字段匹配业务 ID。清理范围同时限定业务类型、业务 ID 和旧版本，覆盖该对象的无版本文档。
- 复用 `syncVersion` 和原有文档 ID 规则。商品文档正文补充描述文字，SKU 文档各自生成实际规格并附上 `skuHash`。内容由当前 MySQL 数据组装。
- 所有批次成功后刷新索引，再清理旧文档。MySQL 在 Worker 租约仍有效、业务请求版本匹配时发布该版本。若旧 Worker 在远程写入后发现租约已失效，确认有更高业务版本后，按本次写入的文档 ID 尝试补清理。
- 默认兼容尚无同步状态的存量文档。启用 `rag.vector.allow-legacy-documents=false` 后，检索仅接受已发布且与业务请求版本一致的文档。

[向量同步与清理](../../easymall-web/src/main/java/com/easymall/task/RagDataTask.java) · [文档构建](../../easymall-web/src/main/java/com/easymall/task/RagDocumentAssembler.java)

## 开发环境补同步

继续使用现有 `easymall-index-vectorstore`、同一 Embedding 模型和当前 1024 维设置。步骤 13 复用 11B 的 `search_sync_state` 与 `business_task`。

1. 重启 Web 让新版向量 Worker 生效。保留默认的存量兼容设置，先在管理端「小工具」按 ID 重同步一条 FAQ 和一件有多个规格的商品。
2. 在小工具按业务编号查询 `FAQ_VECTOR` 或 `PRODUCT_VECTOR` 任务。确认最新任务完成，并用下方 SQL 核对业务请求版本已发布。用新测试账号验证具体 FAQ 问法，避免同一账号的历史答复干扰判断。
3. 展开「迁移队列与同步所有商品」，选择「商品」，游标留空，点击「同步所有商品」直到提示全部任务已提交。再选择「FAQ」，游标留空，点击「补同步一批 FAQ」直到返回零条。等待 Worker 写入 ES，出现 `DEAD` 时查看错误并使用现有重试入口。
4. 用 MySQL 核对在售商品与现有 FAQ 的 `missing_state` 和 `pending_publish` 均为零，并在 ES 核对无版本文档计数。若仍有无版本文档，先按其业务 ID 查明归属和同步状态。确认当前业务对象全部完成后，可以关闭兼容读取，再复测商品和 FAQ。

关闭兼容读取时，在 Web 的当前运行配置中加入以下设置，再重启 Web。

```yaml
rag:
  vector:
    allow-legacy-documents: false
```

[现有小工具入口](11b-reliable-sync.md#切换和旧队列)

### MySQL 只读核对

```sql
SELECT 'PRODUCT_VECTOR' AS target,
       COALESCE(SUM(s.biz_key IS NULL), 0) AS missing_state,
       COALESCE(SUM(s.published_version < s.requested_version), 0) AS pending_publish
FROM product_info p
LEFT JOIN search_sync_state s ON s.task_type = 'PRODUCT_VECTOR'
  AND CAST(s.biz_key AS BINARY) = CAST(p.product_id AS BINARY)
WHERE p.status = 1
UNION ALL
SELECT 'FAQ_VECTOR',
       COALESCE(SUM(s.biz_key IS NULL), 0),
       COALESCE(SUM(s.published_version < s.requested_version), 0)
FROM rag_question q
LEFT JOIN search_sync_state s ON s.task_type = 'FAQ_VECTOR'
  AND CAST(s.biz_key AS BINARY) = CAST(q.question_id AS BINARY);

SELECT task_type, biz_key, requested_version, published_version
FROM search_sync_state
WHERE task_type IN ('PRODUCT_VECTOR', 'FAQ_VECTOR')
  AND biz_key = '填本次重同步的商品或 FAQ ID';
```

### Elasticsearch 只读核对

以下请求可在 ES 控制台查看映射和无版本文档。补同步会从 MySQL 生成新版本并定向清理旧文档。

```http
GET easymall-index-vectorstore/_mapping/field/metadata.questionId,metadata.syncVersion,metadata.skuHash

GET easymall-index-vectorstore/_count
{
  "query": {
    "bool": {
      "filter": { "terms": { "metadata.dataType.keyword": ["product", "faq"] } },
      "must_not": { "exists": { "field": "metadata.syncVersion" } }
    }
  }
}
```

补同步前只读实测：商品缺失同步状态 31 件，FAQ 缺失 4 条，尚无待发布版本。ES 共 238 条无版本文档。补同步后按实际结果复查。

## 验证

### 自动化与隔离环境

- JDK 21 下运行四模块 Maven package，共 595 项常规测试通过。
- 定向测试 24 项通过，包括 5 项隔离 Elasticsearch、4 项隔离 MySQL 以及 15 项组件与单元测试。真实 ES 验证两种 FAQ 映射、删除范围、同版本重复写入、商品改名和移除 SKU、下架及旧任务迟到。向量由替身生成。

### 2026-11-25 开发环境验收

用户已完成测试及存量补同步。随后只读核对开发库 `easymall2` 和两个 Elasticsearch 索引。MySQL 与 ES 按业务 ID、文档 ID 和版本逐项对照，读索引前后 MySQL 的核对数据一致。

| 同步目标 | MySQL 最新任务 | Elasticsearch 核对结果 |
|---|---|---|
| 商品关键词 `PRODUCT_SEARCH` | 32 个任务均为 `SUCCESS` | `easymall-index` 有 32 条商品文档，商品名称、业务 ID 和版本均匹配 |
| 商品向量 `PRODUCT_VECTOR` | 32 个任务均为 `SUCCESS` | 向量索引有 241 条商品文档，包括 32 条基础文档和 209 条 SKU 文档，文档 ID、版本、商品名称和 SKU 哈希均匹配 |
| FAQ 向量 `FAQ_VECTOR` | 4 个任务均为 `SUCCESS` | 向量索引有 4 条 FAQ 文档，业务 ID、正文和版本均匹配 |

- 三类同步目标的 `missing_state` 和 `pending_publish` 均为 0，共 68 个最新任务成功。
- `easymall-index-vectorstore` 共 245 条文档，全部包含向量和 `metadata.syncVersion`，映射维度为 1024。ES 文档清单与 MySQL 预期一致，缺失和多余文档均为 0。
- 向量索引的无版本文档从补同步前的 238 条降至 0。关键词索引中每条文档也都带有 `syncVersion`。两处版本均与 MySQL 的 `published_version` 一致。

本次验收证据覆盖开发库的版本发布、旧文档清理及 ES 文档一致性。中文语义召回效果按后续评测步骤记录。
