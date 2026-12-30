import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { createRequire } from 'node:module'
import { once } from 'node:events'
import { extname } from 'node:path'
import { randomBytes, randomUUID } from 'node:crypto'
import { chromium } from 'playwright-core'
import { buildApp } from './build-check.mjs'

const { WebSocketServer } = createRequire(new URL('../easymall-front-web/package.json', import.meta.url))('ws')
const conversationId = randomUUID()
const token = 'test-user-only'
const types = { '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html; charset=utf-8' }

// 提供真实构建产物和本机 WS，服务器没有通往开发后端的代理或真实密钥。
async function fixture(t, app) {
  const files = await buildApp(app)
  const server = createServer((req, res) => {
    const key = new URL(req.url, 'http://localhost').pathname.slice(1)
    const file = files.get(key || 'index.html') ?? (!extname(key) && files.get('index.html'))
    if (!file) return res.writeHead(404).end()
    res.writeHead(200, { 'Content-Type': types[extname(file.fileName)] || 'application/octet-stream' })
    res.end(file.code ?? file.source)
  })
  const tickets = new Set()
  const sockets = new WebSocketServer({ noServer: true })
  let connections = 0
  server.on('upgrade', (req, socket, head) => {
    const url = new URL(req.url, 'http://localhost')
    if (!url.pathname.startsWith('/ws/') || !tickets.delete(url.searchParams.get('ticket'))) {
      return socket.destroy()
    }
    sockets.handleUpgrade(req, socket, head, ws => {
      connections++
      sockets.emit('connection', ws, req)
    })
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const origin = 'http://127.0.0.1:' + server.address().port
  const failures = []
  let browser
  t.after(async () => {
    for (const client of sockets.clients) client.terminate()
    sockets.close()
    server.close()
    await browser?.close()
    assert.deepEqual(failures, [])
  })
  browser = await chromium.launch({ channel: 'chrome', headless: true })
  const page = await browser.newPage({ serviceWorkers: 'block' })
  page.setDefaultTimeout(10000)
  page.on('pageerror', err => failures.push(err.message))
  page.on('console', msg => {
    if (/Failed to resolve (component|directive)/.test(msg.text())) failures.push(msg.text())
  })
  await page.addInitScript(value => {
    localStorage.setItem('token', value)
    localStorage.setItem('adminToken', value)
  }, token)

  const requests = []
  let status = 'PENDING_CONFIRMATION'
  const action = { actionId: 'fixture', type: 'REFUND', expiresAt: new Date(Date.now() + 300000).toISOString(),
    snapshot: { items: [{ orderId: 'A', orderItemId: 'A1', product: '隔离测试耳机', quantity: 2, amount: 24.68 }] } }
  const history = []
  await page.route('**/*', async route => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.origin !== origin) return route.abort()
    if (!url.pathname.startsWith('/api/')) return route.continue()
    const path = url.pathname.slice(4)
    const key = request.method() + ' ' + path
    requests.push(key)
    const reply = data => route.fulfill({ json: { code: 200, data } })
    if (path.startsWith('/agent/') && request.headers().token !== token) {
      failures.push('缺少测试身份 ' + key)
      return route.fulfill({ status: 401 })
    }
    if (path === '/account/autoLogin') return reply({ userId: 'TEST26', nickName: '测试用户', token })
    if (path === '/agent/ws-ticket') {
      const ticket = randomBytes(32).toString('base64url')
      tickets.add(ticket)
      return reply({ ticket, expiresInSeconds: 30 })
    }
    if (path === '/agent/conversations') return reply([{ conversationId, title: '验收对话', archived: false }])
    if (path === '/agent/loadHistoryMessage') return reply({ pageNo: 1, pageTotal: 1, list: [...history].reverse() })
    if (path === '/agent/sendMessage') {
      const form = await new Response(request.postDataBuffer(), { headers: request.headers() }).formData()
      const id = history.length + 1
      const record = { messageId: id, conversationId, clientRequestId: form.get('clientRequestId'),
        userMessage: form.get('message'), sendTime: Date.now(), status: 1 }
      if (!record.clientRequestId || form.get('conversationId') !== conversationId) failures.push('发送缺少请求号或会话号')
      const payload = id === 1 ? { bizType: 'product_search', cards: [{ productId: 'P1',
        productName: '星桥 Air13', price: 4299, stock: 3, propertyValueIdHash: 'sku16',
        specifications: [{ name: '内存', value: '16GB' }] }] }
        : { bizType: 'refund_proposal', cards: [{ actionId: 'fixture' }] }
      history.push({ ...record, status: 2, bizType: payload.bizType, assistantMessage: JSON.stringify(payload.cards) })
      if (id === 1) {
        // 真实 Worker 收到重复终态且早于 HTTP 响应。只应展示一张卡。
        const event = JSON.stringify({ ...record, protocolVersion: 1, sequence: 2, status: 2, eventType: 'COMPLETED', payload })
        for (const ws of sockets.clients) { ws.send('bad-json'); ws.send(event); ws.send(event) }
        await page.locator('.product-name').waitFor()
      }
      return reply(record)
    }
    if (key === 'GET /agent/messages/2') return reply(history[1])
    if (key === 'GET /agent/actions/fixture') return reply({ ...action, status })
    if (key === 'POST /agent/actions/fixture/confirm') {
      status = 'SUCCEEDED'
      return reply({ ...action, status: 'UNKNOWN' })
    }
    if (path === '/home/loadLessStockProduct' || path === '/order/loadOrder') {
      return reply({ list: [], pageNo: 1, pageTotal: 0, totalCount: 0 })
    }
    if (path === '/home/getTodayData') return reply(['orderAmount','orderCount','userCount','refundAmount']
      .map(type => ({ type, todayValue: 0, yesterdayValue: 0, increase: 0 })))
    if (path === '/home/loadWeeklyStatisticsData') return reply([1,2,3,4]
      .map(dataType => ({ dataType, dateList: ['2026-01-01'], dataList: [1] })))
    if (path.startsWith('/file/')) return route.fulfill({ status: 204 })
    if (path.startsWith('/product/')) return reply([])
    failures.push('未声明的接口 ' + key)
    return route.fulfill({ status: 404 })
  })
  return { page, origin, sockets, connections: () => connections, count: key => requests.filter(x => x === key).length }
}

test('登录初始化、导购、断线补查和退款确认只执行一次', async t => {
  const { page, origin, sockets, connections, count } = await fixture(t, 'web')
  await page.goto(origin + '/agent')
  const input = page.locator('.send-panel textarea')
  await input.waitFor()
  await page.locator('.connection-status').waitFor({ state: 'hidden' })
  assert.equal(connections(), 1)
  await input.fill('找一台16GB笔记本')
  const response = page.waitForResponse(r => r.url().endsWith('/agent/sendMessage'))
  await page.locator('.icon-send').click()
  await response
  await page.getByText('内存 16GB').waitFor()
  assert.equal(await page.getByText('星桥 Air13').count(), 1)
  assert.equal(count('POST /account/autoLogin'), 1)

  await input.fill('申请退耳机')
  await page.locator('.icon-send').click()
  await page.locator('.icon-stop').waitFor()
  for (const ws of sockets.clients) ws.terminate()
  await page.locator('.connection-status').waitFor()
  await page.locator('.connection-status').waitFor({ state: 'hidden' })
  const confirm = page.getByRole('button', { name: '确认退款 ¥24.68' })
  await confirm.waitFor()
  assert.equal(connections(), 2)
  assert.equal(count('GET /agent/messages/2'), 1)
  const endpoint = 'POST /agent/actions/fixture/confirm'
  assert.equal(count(endpoint), 0)
  await confirm.evaluate(button => { button.click(); button.click() })
  await page.getByText('退款结果确认中').waitFor()
  await page.getByRole('button', { name: '刷新状态' }).click()
  await page.getByText('退款成功', { exact: true }).waitFor()
  await page.reload()
  await page.getByText('退款成功', { exact: true }).waitFor()
  assert.equal(count(endpoint), 1)
  assert.equal(count('POST /agent/sendMessage'), 2)
  assert.equal(await confirm.count(), 0)
})

test('管理端两张周报图均能加载', async t => {
  const { page, origin } = await fixture(t, 'admin')
  await page.goto(origin + '/home')
  await page.locator('.weekly-panel canvas').nth(1).waitFor()
  assert.equal(await page.locator('.weekly-panel canvas').count(), 2)
})
