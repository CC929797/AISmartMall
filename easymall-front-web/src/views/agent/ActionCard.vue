<template>
  <section class="action-card" aria-live="polite">
    <template v-if="error">
      <strong>{{ error }}</strong>
      <p>请先核实当前状态，刷新不会重新提交操作。</p>
      <el-button :loading="busy" @click="load()">刷新状态</el-button>
    </template>
    <template v-else-if="action">
      <header>
        <strong>{{ heading }}</strong>
        <span v-if="pending && remaining">剩余 {{ remaining }} 秒</span>
      </header>
      <template v-if="items.length">
        <p v-if="!refund && !receipt && count > 1" class="warning">这笔支付包含 {{ count }} 个订单，取消时将一起关闭，无法只取消其中一个。</p>
        <article v-for="item in items" :key="item.orderItemId">
          <small>订单号 {{ item.orderId }}</small>
          <div v-if="refund || receipt"><small>明细号 {{ item.orderItemId }}</small></div>
          <div><b>{{ item.product }}</b> × {{ item.quantity }}</div>
          <div>{{ item.specification }} · 小计 ¥{{ money(item.amount) }}</div>
        </article>
        <div v-if="receipt" class="total">待收商品实付合计 ¥{{ total }}</div>
        <div v-else-if="refund" class="total">退款金额 ¥{{ total }}</div>
        <div v-else class="total">共 {{ count }} 个订单 · 合计 ¥{{ total }}</div>
      </template>
      <p :class="{ warning: receipt && pending }">{{ hint }}</p>
      <footer>
        <template v-if="pending && remaining && items.length">
          <el-button :disabled="busy" @click="load('cancel')">{{ receipt ? '暂不收货' : refund ? '放弃退款' : '暂不取消' }}</el-button>
          <el-button type="danger" :disabled="busy" @click="load('confirm')">
            {{ receipt ? '确认收货' : refund ? '确认退款 ¥' + total : count > 1 ? '确认全部取消' : '确认取消订单' }}
          </el-button>
        </template>
        <el-button v-else-if="waiting || pending" :loading="busy" @click="load()">刷新状态</el-button>
        <router-link to="/my/orders">我的订单</router-link>
      </footer>
    </template>
    <span v-else-if="!ready">正在读取操作状态…</span>
    <ActionTargetList v-else-if="card?.candidates?.length" :rows="card.candidates" :busy="busy"
      :refund="refund" :receipt="receipt" @choose="id => load('select', id)" />
    <span v-else>暂时无法读取订单，请重新发起查询。</span>
  </section>
</template>

<script setup>
import { computed, getCurrentInstance, onMounted, onBeforeUnmount, ref } from 'vue'
import ActionTargetList from './ActionTargetList.vue'
const props = defineProps({ card: Object, messageId: [String, Number], refund: Boolean, receipt: Boolean })
// 卡片用途来自原消息，不能让状态接口返回的其他动作临时改变按钮语义。
const expectedType = computed(() => props.receipt ? 'CONFIRM_RECEIPT' : props.refund ? 'REFUND' : 'CANCEL_ORDER')
const { proxy } = getCurrentInstance()
const action = ref(null)
const ready = ref(false)
const busy = ref(false)
const error = ref('')
const now = ref(Date.now())
let clock, poll, disposed = false
const controller = new AbortController()

// 聊天记录只用于定位。重进会话时先找已选提案，避免用户在历史候选中再次选单。
const status = computed(() => action.value?.status)
const pending = computed(() => status.value === 'PENDING_CONFIRMATION')
const waiting = computed(() => ['EXECUTING', 'UNKNOWN'].includes(status.value))
const items = computed(() => action.value?.snapshot?.items || [])
const count = computed(() => new Set(items.value.map(i => i.orderId)).size)
// 明细金额已包含数量，先转分再相加，减少浮点误差。总额只用于展示。
const money = value => Number(value).toFixed(2)
const total = computed(() => money(items.value.reduce((sum, i) => sum + Math.round(Number(i.amount) * 100), 0) / 100))
// 倒计时只控制按钮可见性。跨标签页确认和截止时间最终由后端核验。
const remaining = computed(() => Math.max(0, Math.ceil((Date.parse(action.value?.expiresAt) - now.value) / 1000)))
// 退款的 UNKNOWN 表示渠道结果待查证，任何刷新操作都只读取原动作，不再请求扣款或退款。
const heading = computed(() => (props.receipt ? {
  PENDING_CONFIRMATION: '请核对收货商品', EXECUTING: '正在确认收货', UNKNOWN: '收货结果确认中',
  SUCCEEDED: '已确认收货', CANCELLED: '已放弃本次确认', FAILED: '未能确认收货', EXPIRED: '确认已过期',
} : props.refund ? {
  PENDING_CONFIRMATION: '确认明细退款', EXECUTING: '退款处理中', UNKNOWN: '退款结果确认中',
  SUCCEEDED: '退款成功', CANCELLED: '已放弃本次退款', FAILED: '本次退款未成功', EXPIRED: '确认已过期',
} : {
  PENDING_CONFIRMATION: '取消待付款订单', EXECUTING: '正在取消订单', UNKNOWN: '取消结果确认中',
  SUCCEEDED: '订单已取消', CANCELLED: '已放弃本次操作', FAILED: '未能取消订单', EXPIRED: '确认已过期',
})[status.value] || '请核对订单状态')
const hint = computed(() => {
  if (waiting.value) return props.receipt ? '正在核对收货结果，请勿重复操作。' : '正在核对支付结果，请勿重复操作。'
  if (pending.value && !remaining.value) return '确认时间已到，请刷新状态。'
  // 收货会结束整笔主单的履约。不能暗示只确认某个规格，也不能把放弃提案说成取消订单。
  if (props.receipt) {
    if (pending.value) return '请确认已收到以上全部商品。确认后订单将完成，无法再通过商城申请明细退款。'
    if (status.value === 'SUCCEEDED') return '该订单已完成。'
    if (status.value === 'CANCELLED') return '本次提案已放弃，没有通过这张卡片确认收货。'
    return '请到我的订单核对收货及退款状态，如仍需确认请重新发起。'
  }
  if (props.refund) {
    if (pending.value) return '确认后将按该明细全部件数的实付总额申请退款，不能单独退其中一件。其他明细不受影响。'
    if (status.value === 'SUCCEEDED') return '该明细已退款，实际到账时间以支付渠道为准。'
    if (status.value === 'CANCELLED') return '本次提案已放弃，没有通过此卡提交退款。'
    return '请先在我的订单中核对最新退款状态。'
  }
  if (pending.value && items.value.length) return '确认后将关闭以上待付款订单并释放库存。若已付款，本次取消将失效。'
  if (status.value === 'SUCCEEDED') return '以上订单已关闭。'
  if (status.value === 'CANCELLED') return '本次提案已放弃，没有通过这张卡片取消订单。'
  return '请前往我的订单核实最新支付状态，如仍需取消请重新发起。'
})

/**
 * 选择只创建提案。确认和放弃只传动作编号，网络失败时只允许重新读取。
 * 同一时刻只发送一次请求，组件卸载时中止前端等待，已经提交的业务继续由服务端处理。
 */
async function load(operation, selectedId) {
  if (disposed || busy.value) return
  busy.value = true
  clearTimeout(poll)
  try {
    const id = action.value?.actionId || props.card?.actionId
    const base = proxy.Api.agentActions
    // 退款使用独立的明细候选白名单。生成提案后，确认和查证仍只携带动作编号。
    const messages = props.receipt ? 'receipt-messages/' : props.refund ? 'refund-messages/' : 'messages/'
    const resource = id ? encodeURIComponent(id) : messages + encodeURIComponent(props.messageId)
    const suffix = operation === 'select' ? '/select/' + encodeURIComponent(selectedId) : operation ? '/' + operation : ''
    const response = await proxy.Request({
      url: base + '/' + resource + suffix, method: operation ? 'POST' : 'GET',
      dataType: 'empty', showLoading: false, showError: false, signal: controller.signal,
    })
    if (disposed) return
    if (!response || ((id || operation) && !response.data)) {
      error.value = operation ? '暂时无法确认操作结果' : '无法获取当前状态'
      return
    }
    // 历史卡与服务端最新动作必须同类型，避免在关单文案下确认退款或反向误操作。
    const lines = response.data?.snapshot?.items
    // 收货确认只能涉及一笔主单，空快照或跨单明细不能展示确认按钮。
    if (response.data && (response.data.type !== expectedType.value
        || (props.receipt && response.data.status === 'PENDING_CONFIRMATION'
          && (!Array.isArray(lines) || !lines.length || !lines[0]?.orderId || lines.some(i => i?.orderId !== lines[0].orderId)))
        || (props.refund && response.data.status === 'PENDING_CONFIRMATION' && response.data.snapshot?.items?.length !== 1))) {
      error.value = '操作信息不一致，请重新查询'
      return
    }
    error.value = ''
    action.value = response.data ?? null
    ready.value = true
    now.value = Date.now()
    clearInterval(clock)
    if (pending.value && remaining.value) {
      clock = setInterval(() => {
        now.value = Date.now()
        if (!remaining.value) { clearInterval(clock); load() }
      }, 1000)
    }
    // 结果不确定时轮询查询接口，不能自动重发 confirm；页面不可见时暂停轮询。
    if (waiting.value && !document.hidden) poll = setTimeout(() => load(), 10000)
  } finally {
    busy.value = false
  }
}

function visibilityChanged() {
  if (document.hidden) clearTimeout(poll)
  else if (pending.value || waiting.value || !action.value) load()
}
onMounted(() => {
  document.addEventListener('visibilitychange', visibilityChanged)
  load()
})
onBeforeUnmount(() => {
  disposed = true
  clearInterval(clock)
  clearTimeout(poll)
  controller.abort()
  document.removeEventListener('visibilitychange', visibilityChanged)
})
</script>

<style scoped>
.action-card { width:min(100%,520px); box-sizing:border-box; padding:16px; color:#303133; line-height:1.6; border:1px solid #dcdfe6; border-radius:12px; background:white; overflow-wrap:anywhere }
header, footer { display:flex; flex-wrap:wrap; gap:10px; align-items:center }
header { justify-content:space-between; font-size:16px }
header span, small, p { color:#606266; font-size:14px }
article { padding:10px 0; border-bottom:1px solid #ebeef5 }
.total { text-align:right; margin-top:8px; font-weight:600 }
.warning { background:#fff5e6; color:#904600; padding:8px; border-radius:6px }
footer :deep(.el-button) { margin:0 }
footer a { color:#3566c5; margin-left:auto }
</style>
