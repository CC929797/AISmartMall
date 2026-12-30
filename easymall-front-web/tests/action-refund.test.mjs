import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { registerHooks } from 'node:module'
import { JSDOM } from 'jsdom'
import { parse, compileScript } from 'vue/compiler-sfc'

// Vue 在模块初始化时读取 document，因此先构造浏览器环境，再加载组件。
// 只编译本测试引用的两个 Vue 文件，避免启动开发服务器或向真实订单接口发出请求。
const dom = new JSDOM('<div id="app"></div>', { pretendToBeVisual: true })
for (const key of ['window', 'document', 'Node', 'Element', 'SVGElement']) globalThis[key] = dom.window[key]
const { createApp, h, nextTick } = await import('vue')
const hooks = registerHooks({
  load(url, context, next) {
    if (!url.endsWith('.vue')) return next(url, context)
    const { descriptor } = parse(readFileSync(new URL(url), 'utf8'), { filename: url })
    const source = compileScript(descriptor, { id: 'refund-test', inlineTemplate: true }).content
    return { format: 'module', shortCircuit: true, source }
  },
})
const { default: ActionCard } = await import('../src/views/agent/ActionCard.vue')
hooks.deregister()

// 使用真实点击事件，保留按钮禁用、组件事件传递、挂载时查单和异步渲染行为。仅替换网络层和 UI 库。
async function mountCard(t, responses, props) {
  const calls = []
  const app = createApp(ActionCard, { refund: true, messageId: 42, ...props })
  app.component('el-button', (_, { slots }) => h('button', slots.default()))
  app.component('router-link', (_, { slots }) => h('a', slots.default()))
  app.config.globalProperties.Api = { agentActions: '/agent/actions' }
  app.config.globalProperties.Request = async request => {
    calls.push(request)
    return { data: responses.shift() }
  }
  app.mount('#app')
  t.after(() => app.unmount())
  await nextTick()
  await nextTick()
  return calls
}

async function click(text, index = 0) {
  const buttons = [...document.querySelectorAll('button')].filter(button => button.textContent.trim() === text)
  assert.ok(buttons[index], text)
  buttons[index].click()
  await nextTick()
  await nextTick()
}

const item = { orderId: 'A', orderItemId: 'A_2', product: '商品乙', quantity: 2, amount: 24.68, specification: '蓝色' }
const pending = { actionId: 'id', type: 'REFUND', status: 'PENDING_CONFIRMATION',
  expiresAt: new Date(Date.now() + 300000).toISOString(), snapshot: { items: [item] } }

test('同单选第二行，按两件实付小计确认，未知状态仅查原动作', async t => {
  const calls = await mountCard(t, [null, pending, { ...pending, status: 'UNKNOWN' }, { ...pending, status: 'SUCCEEDED' }],
    { card: { candidates: [{ ...item, orderItemId: 'A_1', title: '商品甲' }, { ...item, title: '商品乙' }] } })
  await click('选择此明细', 1)
  assert.match(document.body.textContent, /明细号 A_2/)
  await click('确认退款 ¥24.68')
  assert.doesNotMatch(document.body.textContent, /确认退款 ¥/)
  await click('刷新状态')
  assert.match(document.body.textContent, /该明细已退款/)
  assert.deepEqual(calls.map(r => [r.method, r.url]), [
    ['GET', '/agent/actions/refund-messages/42'],
    ['POST', '/agent/actions/refund-messages/42/select/A_2'],
    ['POST', '/agent/actions/id/confirm'],
    ['GET', '/agent/actions/id'],
  ])
  assert.ok(calls.every(r => r.dataType === 'empty' && !r.data && !r.params))
})

test('历史退款卡不能确认关单动作', async t => {
  await mountCard(t, [{ ...pending, type: 'CANCEL_ORDER' }], { card: { actionId: 'id' } })
  assert.match(document.body.textContent, /操作信息不一致/)
  assert.doesNotMatch(document.body.textContent, /确认退款|确认取消订单/)
})

test('放弃退款只取消提案，不调用确认或关单', async t => {
  const calls = await mountCard(t, [pending, { ...pending, status: 'CANCELLED' }], { card: { actionId: 'id' } })
  await click('放弃退款')
  assert.match(document.body.textContent, /本次提案已放弃/)
  assert.deepEqual(calls.map(r => r.url), ['/agent/actions/id', '/agent/actions/id/cancel'])
})

// 复用同一聊天卡挂载环境，收货选择传主单号，提交和后续刷新都只能传动作号。
const receipt = { ...pending, type: 'CONFIRM_RECEIPT', snapshot: { items: [
  { ...item, orderItemId: 'A_1', amount: 10, quantity: 1 }, item,
] } }
const receiptProps = { receipt: true, refund: false, card: { actionId: 'id' } }

test('收货先选主单，展示整单商品和后果，未知状态只查原动作', async t => {
  const calls = await mountCard(t, [null, receipt, { ...receipt, status: 'UNKNOWN' }, { ...receipt, status: 'SUCCEEDED' }],
    { ...receiptProps, card: { candidates: [{ orderId: 'A', title: '商品乙', amount: 34.68 }] } })
  assert.match(document.body.textContent, /选择已收到的订单/)
  await click('选择此单')
  assert.match(document.body.textContent, /A_1.*A_2.*34\.68.*无法再通过商城申请明细退款/s)
  await click('确认收货')
  assert.match(document.body.textContent, /收货结果确认中/)
  await click('刷新状态')
  assert.match(document.body.textContent, /已确认收货/)
  assert.deepEqual(calls.map(r => [r.method, r.url]), [
    ['GET', '/agent/actions/receipt-messages/42'],
    ['POST', '/agent/actions/receipt-messages/42/select/A'],
    ['POST', '/agent/actions/id/confirm'],
    ['GET', '/agent/actions/id'],
  ])
  assert.ok(calls.every(r => r.dataType === 'empty' && !r.data && !r.params))
})

test('暂不收货只放弃本次提案', async t => {
  const calls = await mountCard(t, [receipt, { ...receipt, status: 'CANCELLED' }], receiptProps)
  await click('暂不收货')
  assert.match(document.body.textContent, /已放弃本次确认/)
  assert.deepEqual(calls.map(r => r.url), ['/agent/actions/id', '/agent/actions/id/cancel'])
})

// 重进会话后按服务端终态展示，历史卡片不能再次选择或确认。
test('过期的收货卡只能查看，不能确认', async t => {
  const calls = await mountCard(t, [{ ...receipt, status: 'EXPIRED' }], receiptProps)
  assert.match(document.body.textContent, /确认已过期/)
  assert.equal(document.querySelectorAll('button').length, 0)
  assert.deepEqual(calls.map(r => r.method), ['GET'])
})

// 三种业务共用卡片。增加收货选项后，原来的取消订单路径仍只能生成关单操作。
test('取消订单卡保留原来的按钮和目标路径', async t => {
  const cancellation = { ...pending, type: 'CANCEL_ORDER' }
  const calls = await mountCard(t, [null, cancellation, { ...cancellation, status: 'SUCCEEDED' }],
    { refund: false, card: { candidates: [{ orderId: 'A', title: '商品乙', amount: 24.68 }] } })
  await click('选择此单')
  assert.doesNotMatch(document.body.textContent, /确认收货|确认退款/)
  await click('确认取消订单')
  assert.match(document.body.textContent, /订单已取消/)
  assert.deepEqual(calls.map(r => r.url), ['/agent/actions/messages/42', '/agent/actions/messages/42/select/A', '/agent/actions/id/confirm'])
})

// 即使接口返回了其他类型或合并主单的异常快照，也不能在收货文案下展示其操作按钮。
for (const [label, data] of [['退款卡', pending], ['跨主单', { ...receipt, snapshot: { items: [item, { ...item, orderId: 'B' }] } }]]) {
  test('收货拒绝不匹配的状态响应 ' + label, async t => {
    await mountCard(t, [data], receiptProps)
    assert.match(document.body.textContent, /操作信息不一致/)
    assert.doesNotMatch(document.body.textContent, /确认收货|确认退款/)
  })
}
