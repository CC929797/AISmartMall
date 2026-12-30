import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { registerHooks } from 'node:module'
import { JSDOM } from 'jsdom'
import { parse, compileScript } from 'vue/compiler-sfc'

// 在内存 DOM 中挂载正式评价卡片，替换请求层，避免发送到用户的真实订单接口。
const dom = new JSDOM('<div id="app"></div>')
for (const key of ['window', 'document', 'Node', 'Element', 'SVGElement']) globalThis[key] = dom.window[key]
const { createApp, nextTick } = await import('vue')
const hooks = registerHooks({
  load(url, context, next) {
    if (!url.endsWith('.vue')) return next(url, context)
    const { descriptor } = parse(readFileSync(new URL(url), 'utf8'), { filename: url })
    return { format: 'module', shortCircuit: true, source: compileScript(descriptor, { id: 'review', inlineTemplate: true }).content }
  },
})
const { default: ReviewCard } = await import('../src/views/agent/ReviewCard.vue')
hooks.deregister()

const item = { orderItemId: 'A_2', orderId: 'A', product: '鱼竿', specification: '3.6米', quantity: 1 }
const view = (actionId, rating, reviewContent, status = 'PENDING_CONFIRMATION') => ({
  type: 'PRODUCT_REVIEW', actionId, status, expiresAt: new Date(Date.now() + 60000).toISOString(),
  snapshot: { items: [item], rating, reviewContent },
})
const button = label => [...document.querySelectorAll('button')].find(b => b.textContent === label)
const tick = async () => { await Promise.resolve(); await nextTick() }
async function mount(t, replies) {
  const calls = []
  const app = createApp(ReviewCard, { messageId: 42, card: { candidates: [item], rating: 5 } })
  app.config.globalProperties.Api = { agentActions: '/agent/actions' }
  app.config.globalProperties.Request = async req => { calls.push(req); return replies.shift() }
  app.mount('#app')
  t.after(() => app.unmount())
  await tick()
  return calls
}

// 用户只要求五星好评时正文必须留空，手动输入后才能整理。改星级必须生成新卡且确认只带新编号。
test('评价编辑与发表使用不同的请求，双击只提交一次', async t => {
  const calls = await mount(t, [{ data: null }, { data: '轻，顺手。' }, { data: view('v1', 5, '轻，顺手。') },
    { data: view('v2', 4, '轻，顺手。') }, { data: view('v2', 4, '轻，顺手。', 'SUCCEEDED') }])
  assert.equal(button('生成确认卡').disabled, true)
  const field = document.querySelector('textarea')
  field.value = '轻顺手'
  field.dispatchEvent(new window.Event('input'))
  await tick()
  button('AI 整理断句').click()
  await tick()
  assert.deepEqual(calls[1].params, { content: '轻顺手' })
  assert.equal(field.value, '轻，顺手。')
  button('生成确认卡').click()
  await tick()
  assert.equal(calls[2].params.rating, 5)
  assert.equal(calls[2].params.orderItemId, 'A_2')
  button('重新编辑').click()
  await tick()
  assert.equal(button('确认发表评价'), undefined)
  document.querySelector('[aria-label="4 星"]').click()
  await tick()
  button('更新确认卡').click()
  await tick()
  assert.equal(calls[3].params.previousActionId, 'v1')
  assert.equal(calls[3].params.rating, 4)
  button('确认发表评价').click()
  button('确认发表评价').click()
  await tick()
  assert.equal(calls.length, 5)
  assert.equal(calls[4].url, '/agent/actions/v2/confirm')
  assert.equal(calls[4].dataType, 'empty')
  assert.equal(calls[4].params, undefined)
  assert.match(document.body.textContent, /评价已发表/)
})

// 断线后必须重新读取，不能以旧动作号再次发表。纯文本展示可避免把评价当作 HTML 执行。
test('确认丢包后只能读取最新状态', async t => {
  const calls = await mount(t, [{ data: view('v3', 3, '<b>略硬</b>') }, null,
    { data: view('v3', 3, '<b>略硬</b>', 'SUCCEEDED') }])
  assert.equal(document.querySelector('.body').textContent, '<b>略硬</b>')
  assert.equal(document.querySelector('.body b'), null)
  button('确认发表评价').click()
  await tick()
  assert.equal(button('确认发表评价'), undefined)
  button('刷新状态').click()
  await tick()
  assert.equal(calls[2].method, 'GET')
  assert.equal(calls[2].url, '/agent/actions/review-messages/42')
  assert.match(document.body.textContent, /评价已发表/)
})

// 旧标签仍持有旧编号。服务器告知旧卡失效时，不得用新编号替用户补发。
test('旧标签确认失效版本后不能再次提交', async t => {
  const calls = await mount(t, [{ data: view('old', 5, '很轻') },
    { data: view('old', 5, '很轻', 'CANCELLED') }])
  button('确认发表评价').click()
  await tick()
  assert.equal(calls[1].url, '/agent/actions/old/confirm')
  assert.match(document.body.textContent, /失效/)
  assert.equal(button('确认发表评价'), undefined)
  assert.equal(calls.length, 2)
})

// 用已经过期的服务端时间模拟页面重新挂载，不在测试中等待五分钟。
test('过期卡只允许读取状态，不能确认', async t => {
  const expired = { ...view('old', 4, '略硬'), expiresAt: new Date(Date.now() - 5000).toISOString() }
  const calls = await mount(t, [{ data: expired }, { data: { ...expired, status: 'EXPIRED' } }])
  assert.equal(button('确认发表评价'), undefined)
  button('刷新状态').click()
  await tick()
  assert.match(document.body.textContent, /过期/)
  assert.deepEqual(calls.map(c => c.method), ['GET', 'GET'])
})
