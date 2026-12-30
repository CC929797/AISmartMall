<template>
  <section class="review" aria-label="商品评价">
    <header><strong>{{ heading }}</strong><small v-if="pending">剩余 {{ remaining }} 秒</small></header>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="!ready">正在读取评价状态…</p>
    <template v-else-if="editing">
      <label v-if="!action && choices.length > 1">选择待评价商品（最多显示最近 20 件）
        <select v-model="itemId" :disabled="busy">
          <option disabled value="">请选择购买明细</option>
          <option v-for="row in choices" :key="row.orderItemId" :value="row.orderItemId">
            {{ row.product }} · {{ row.specification }} · {{ row.orderItemId }}
          </option>
        </select>
      </label>
      <p v-if="item"><b>{{ item.product }}</b> × {{ item.quantity }} · {{ item.specification }}
        <small>明细号 {{ item.orderItemId }} · 小计 ¥{{ Number(item.amount).toFixed(2) }}</small></p>
      <div role="group" aria-label="评价星级">
        <button v-for="n in 5" :key="n" class="star" :class="{ lit: n <= rating }" type="button"
          :disabled="busy" :aria-pressed="rating === n" :aria-label="n + ' 星'" @click="rating = n">★</button>
        <span>{{ rating ? rating + ' 星' : '请选择星级' }}</span>
      </div>
      <textarea v-model="content" rows="4" maxlength="300" :disabled="busy" aria-label="真实使用体验"
        placeholder="请填写真实体验，例如使用感受或遇到的问题。" />
      <div class="tools">
        <button type="button" :disabled="busy || !content.trim()" @click="request('polish')">AI 整理断句</button>
        <small>{{ content.length }} / 300</small>
      </div>
      <small>整理时仅将输入的体验发送给模型，请勿填写个人信息。请核对整理结果。</small>
      <p v-if="notice" role="status">{{ notice }}</p>
      <footer>
        <button v-if="action" type="button" :disabled="busy" @click="restore()">放弃修改</button>
        <button class="primary" type="button" :disabled="busy || !item || !rating || !content.trim() || content.length > 300"
          @click="request('draft')">{{ action ? '更新确认卡' : '生成确认卡' }}</button>
      </footer>
    </template>
    <template v-else-if="action">
      <!-- 确认区只显示后端冻结的内容。使用纯文本插值，避免把用户评价解析成 HTML 或 Markdown。 -->
      <template v-if="snapshot">
        <p><b>{{ item.product }}</b> × {{ item.quantity }} · {{ item.specification }}
          <small>订单号 {{ item.orderId }} · 明细号 {{ item.orderItemId }}</small>
          <small>实付小计 ¥{{ Number(item.amount).toFixed(2) }}</small></p>
        <div><span class="lit">{{ '★'.repeat(snapshot.rating) }}</span> {{ snapshot.rating }} 星</div>
        <p class="body">{{ snapshot.reviewContent }}</p>
      </template>
      <template v-if="pending && remaining">
        <p>确认后将公开发表以上内容。每笔主订单只能首评一次，请核对商品、星级和正文。</p>
        <footer>
          <button type="button" :disabled="busy" @click="request('cancel')">放弃评价</button>
          <button type="button" :disabled="busy" @click="editing = true">重新编辑</button>
          <button class="primary" type="button" :disabled="busy" @click="request('confirm')">确认发表评价</button>
        </footer>
      </template>
      <p v-else-if="waiting">请勿重复提交，正在核对发表结果。</p>
      <p v-else-if="status !== 'SUCCEEDED'">请查看我的订单。如仍需评价，请重新发起。</p>
    </template>
    <button v-if="error || waiting || (pending && !remaining)" type="button" :disabled="busy"
      @click="request()">刷新状态</button>
  </section>
</template>

<script setup>
import { computed, getCurrentInstance, onBeforeUnmount, onMounted, ref } from 'vue'
const props = defineProps({ messageId: [String, Number], card: Object })
const { proxy } = getCurrentInstance()
const choices = computed(() => props.card?.candidates || [])
const itemId = ref(choices.value.length === 1 ? choices.value[0].orderItemId : '')
const content = ref(props.card?.experience || '')
const rating = ref(props.card?.rating || 0)
const action = ref(null)
const editing = ref(false)
const ready = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const now = ref(Date.now())
const snapshot = computed(() => action.value?.snapshot)
const item = computed(() => snapshot.value?.items[0] || choices.value.find(row => row.orderItemId === itemId.value))
const status = computed(() => action.value?.status)
const pending = computed(() => status.value === 'PENDING_CONFIRMATION')
const waiting = computed(() => ['EXECUTING', 'UNKNOWN'].includes(status.value))
const remaining = computed(() => Math.max(0, Math.ceil((Date.parse(action.value?.expiresAt) - now.value) / 1000)))
const heading = computed(() => editing.value ? '编辑商品评价' : ({
  PENDING_CONFIRMATION: remaining.value ? '确认商品评价' : '确认卡已过期',
  SUCCEEDED: '评价已发表', CANCELLED: '本张评价卡已失效', EXPIRED: '确认卡已过期',
  EXECUTING: '正在发表评价', UNKNOWN: '发表结果待核实', FAILED: '评价未能发表',
})[status.value] || '商品评价')
const controller = new AbortController()
let clock, poll

// 放弃本地编辑时恢复原始快照。只有更新确认卡后才切换动作号，旧卡随后在服务端失效。
function restore() {
  editing.value = !action.value
  notice.value = ''
  if (snapshot.value) {
    itemId.value = item.value.orderItemId
    content.value = snapshot.value.reviewContent
    rating.value = snapshot.value.rating
  }
}

// 草稿提交允许正文和星级，真正发表只带动作号。任何不确定结果一律按消息号查询最新版本，禁止自动重发。
async function request(operation) {
  if (busy.value || controller.signal.aborted) return
  busy.value = true
  clearTimeout(poll)
  const finalStep = operation === 'confirm' || operation === 'cancel'
  const base = proxy.Api.agentActions
  const url = finalStep ? base + '/' + encodeURIComponent(action.value.actionId) + '/' + operation
    : base + '/review-messages/' + encodeURIComponent(props.messageId) + (operation ? '/' + operation : '')
  const params = operation === 'draft' ? { orderItemId: itemId.value, rating: rating.value,
    content: content.value, previousActionId: action.value?.actionId || null }
    : operation === 'polish' ? { content: content.value } : undefined
  try {
    const result = await proxy.Request({ url, method: operation ? 'POST' : 'GET', params,
      dataType: params ? 'json' : 'empty', signal: controller.signal, showLoading: false })
    if (controller.signal.aborted) return
    if (operation === 'polish') {
      // 超时、空结果或模型未改动时保留用户输入，绝不代替用户继续生成或发表。
      const changed = typeof result?.data === 'string' && result.data && result.data !== content.value
      if (changed) content.value = result.data
      notice.value = changed ? '已整理，请核对原意。' : '保留原文，可继续手动编辑。'
      return
    }
    const next = result?.data
    const s = next?.snapshot
    if (!result || (!next && (operation || action.value)) || (next && (next.type !== 'PRODUCT_REVIEW'
        || !next.actionId || s?.items?.length !== 1 || !s.reviewContent || !Number.isInteger(s.rating)
        || s.rating < 1 || s.rating > 5))) {
      error.value = '无法核实最新评价状态，请刷新或重新发起评价。'
      return
    }
    error.value = ''
    action.value = next || null
    restore()
    ready.value = true
    if (waiting.value) poll = setTimeout(() => request(), 4000)
  } finally {
    busy.value = false
  }
}

onMounted(() => {
  request()
  clock = setInterval(() => { now.value = Date.now() }, 1000)
})
// 离开会话后只中止浏览器等待，不撤销已经送达服务端的确认。
onBeforeUnmount(() => {
  controller.abort()
  clearInterval(clock)
  clearTimeout(poll)
})
</script>

<style scoped>
.review { width: min(100%, 480px); box-sizing: border-box; padding: 16px; border: 1px solid #d9dfea;
  border-radius: 12px; background: white; color: #303948; overflow-wrap: anywhere; line-height: 1.6; }
header, footer, .tools { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
footer { margin-top: 14px; justify-content: flex-end; }
small { display: block; color: #636e80; }
textarea, select { box-sizing: border-box; width: 100%; padding: 9px; border: 1px solid #cdd5e2; border-radius: 6px; font: inherit; }
textarea { resize: vertical; }
button { cursor: pointer; border: 1px solid #ccd4df; background: white; padding: 7px 10px; border-radius: 6px; }
button:disabled { cursor: default; opacity: .5; }
.primary { background: #3857c8; color: white; border-color: #3857c8; }
.star { color: #ccd2db; border: none; font-size: 24px; padding: 4px; }
.lit { color: #b46400; }
.body { white-space: pre-wrap; padding: 12px; background: #f5f7fb; border-radius: 6px; }
</style>
