<template>
  <div v-if="items.length === 2" class="comparison">
    <table>
      <caption>商品规格对比</caption>
      <thead>
        <tr>
          <th scope="col">项目</th>
          <th v-for="(item, index) in items" :key="index" scope="col">
            <RouterLink :to="{ path: '/detail/' + item.productId, query: { sku: item.skuHash } }">
              {{ item.name }}
            </RouterLink>
          </th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in rows" :key="row.key">
          <th scope="row">{{ row.label }}</th>
          <td v-for="(value, index) in row.values" :key="index">{{ value }}</td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  data: {
    type: Array,
    default: () => [],
  },
})

const unavailable = '未提供'
// 比较卡沿用现有卡片消息协议。第一条记录包含按用户指定顺序排列的两个 SKU。
const items = computed(() => props.data[0]?.items ?? [])

const rows = computed(() => {
  const skus = items.value
  // 价格、库存、标准化重量直接读取后端回查值，零库存明确显示缺货。
  const fixed = [
    { key: 'price', label: '当前价格', values: skus.map(({ price }) => price == null ? unavailable : '¥' + Number(price).toFixed(2)) },
    { key: 'stock', label: '当前库存', values: skus.map(({ stock }) => stock == null ? unavailable : stock > 0 ? '有货' : '缺货') },
    { key: 'weight', label: '商品重量', values: skus.map(({ weightGrams }) => weightGrams == null ? unavailable : weightGrams + ' g') },
  ]
  // 合并两款的目录属性名，保留各自的原始规格值。某列没有同名属性时直接显示未提供。
  const names = new Set(skus.flatMap(({ specifications }) => (specifications ?? []).map(spec => spec.name || '规格')))
  const specs = Array.from(names, name => ({
    key: 'spec-' + name,
    label: name,
    values: skus.map(({ specifications }) => (specifications ?? [])
      .filter(spec => (spec.name || '规格') === name).map(spec => spec.value).join(' · ') || unavailable),
  }))
  return [...fixed, ...specs, {
    key: 'checked-at',
    label: '查询时间',
    values: skus.map(({ factsReadAt }) => factsReadAt ? new Date(factsReadAt).toLocaleString() : unavailable),
  }]
})
</script>

<style scoped>
.comparison {
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  overflow-x: auto;
}

table {
  width: 100%;
  border-collapse: collapse;
  text-align: left;
}

caption {
  background: var(--el-fill-color-light);
  font-weight: 600;
  padding: 10px 12px;
  text-align: left;
}

td,
th {
  padding: 8px 12px;
  border-top: 1px solid var(--el-border-color-lighter);
  vertical-align: top;
  overflow-wrap: anywhere;
}
</style>
