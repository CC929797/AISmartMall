<template>
  <!-- 收货候选按主单展示，部分退款只计算仍在履约的明细。选单后还要单独确认。 -->
  <strong>{{ receipt ? '选择已收到的订单' : refund ? '选择要退款的商品明细' : '选择要取消的待付款订单' }}</strong>
  <p v-if="receipt">最多列出最近 20 笔待收货订单。选择后请核对全部待收商品。</p>
  <p v-else-if="refund">最多列出最近 20 条可退明细。每次只退一条明细的全部件数，选择后还需确认。</p>
  <p v-else>最多列出最近 20 笔。选择后可查看同一笔支付下的全部订单，确认前不会取消。</p>
  <!-- 同一主单下的多条明细必须使用明细号区分，不能用主单号作为退款选择键。 -->
  <div v-for="row in rows" :key="refund ? row.orderItemId : row.orderId" class="target">
    <div>
      <b>{{ row.title }}</b>
      <div>订单号 {{ row.orderId }}</div>
      <template v-if="refund">
        <div>明细号 {{ row.orderItemId }}</div>
        <div>{{ row.specification }} × {{ row.quantity }}</div>
      </template>
      <div>{{ receipt ? '待收商品合计' : refund ? '明细实付' : '本单小计' }} ¥{{ Number(row.amount).toFixed(2) }}</div>
    </div>
    <el-button :disabled="busy" @click="$emit('choose', refund ? row.orderItemId : row.orderId)">
      {{ refund ? '选择此明细' : '选择此单' }}
    </el-button>
  </div>
</template>

<script setup>
// 只报告候选编号，用户身份、金额与数量均由服务端独立查回。
defineProps({ rows: { type: Array, required: true }, busy: Boolean, refund: Boolean, receipt: Boolean })
defineEmits(['choose'])
</script>

<style scoped>
.target { display:flex; flex-wrap:wrap; align-items:center; justify-content:space-between; gap:10px; padding:12px 0; border-top:1px solid #e5e7eb }
.target div { min-width:0; overflow-wrap:anywhere }
p { color:#606266 }
</style>
