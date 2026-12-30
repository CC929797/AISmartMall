import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { readFileSync } from 'node:fs'
import { fileURLToPath, pathToFileURL } from 'node:url'
import path from 'node:path'
import { applyChatEvent, ChatStatus } from '../easymall-front-web/src/views/agent/chatMessageState.js'

const project = fileURLToPath(new URL('../easymall-front-web/', import.meta.url))
const require = createRequire(path.join(project, 'package.json'))
const { JSDOM } = require('jsdom')
const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost/' })
for (const key of ['window', 'document', 'Element', 'HTMLElement', 'SVGElement', 'Node']) {
  globalThis[key] = dom.window[key]
}
dom.window.HTMLElement.prototype.scrollTo = function () {}
const vue = await import(pathToFileURL(require.resolve('vue')).href)
const { createServer } = await import(pathToFileURL(require.resolve('vite')).href)
const { default: plugin } = await import(pathToFileURL(require.resolve('@vitejs/plugin-vue')).href)

function createChatServer(plugins = []) {
  return createServer({
    root: project,
    configFile: false,
    logLevel: 'error',
    appType: 'custom',
    optimizeDeps: { noDiscovery: true, include: [] },
    plugins: [...plugins, {
      name: 'isolate-chat-item',
      enforce: 'pre',
      load(id) {
        if (id.replaceAll('\\', '/').endsWith('/ChatItem.vue')) return '<template><div /></template>'
      },
    }, plugin()],
    resolve: { alias: { '@': path.join(project, 'src') } },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null },
  })
}

async function mountChat(conversationId, { recover = false } = {}) {
  const server = await createChatServer()
  const { createPinia } = await server.ssrLoadModule('pinia')
  const pinia = createPinia()
  const { useMessageStore } = await server.ssrLoadModule('/src/stores/messageStore.js')
  const { connectionState } = await server.ssrLoadModule('/src/utils/worker/websocket.manager.js')
  connectionState.value = { status: 'connected' }
  const list = (await server.ssrLoadModule('/src/views/agent/ChatList.vue')).default
  const panel = (await server.ssrLoadModule('/src/views/agent/SendPanel.vue')).default
  const listView = { ...list, render: () => vue.h('div', { ref: 'scrollbarRef' }) }
  const panelView = { ...panel, render: () => vue.h('div') }
  const state = {}
  const selected = vue.ref(conversationId)
  const attempts = vue.reactive(new Map())
  const getRef = (name) => (instance) => {
    if (instance) state[name] = instance.$.setupState
  }
  const app = vue.createApp({
    render: () => vue.h('div', [
      vue.h(listView, { key: 'list:' + selected.value, conversationId: selected.value, attempts, ref: getRef('list') }),
      vue.h(panelView, { key: 'panel:' + selected.value, conversationId: selected.value, attempts, ref: getRef('panel') }),
    ]),
  })
  app.use(pinia)
  app.provide(vue.ssrContextKey, { modules: new Set() })
  const requests = []
  Object.assign(app.config.globalProperties, {
    Api: { loadHistoryMessage: 'history', sendMessage: 'send', cancelMessage: 'cancel', aiMessage: id => 'message/' + id,
      ...(recover ? { aiMessageByRequest: (scope, id) => `request/${scope}/${id}` } : {}) },
    Request(config) {
      if (config.url === 'history') return Promise.resolve({ data: { pageNo: 1, pageTotal: 1, list: [] } })
      return new Promise((resolve) => requests.push({ config, resolve }))
    },
  })
  const node = document.createElement('div')
  document.body.append(node)
  app.mount(node)
  await vue.nextTick()
  return {
    state, requests, connectionState, socket: useMessageStore(pinia).onMessage,
    async select(id) { selected.value = id; await vue.nextTick() },
    async close() { app.unmount(); node.remove(); await server.close() },
  }
}

test('WebSocket终态先到也能绑定当前消息，失败后立即可再次发送', async () => {
  const h = await mountChat()
  try {
    h.state.panel.formData.message = '测试意图'
    const send = h.state.panel.sendMessage()
    await h.state.panel.sendMessage()
    assert.equal(h.requests.length, 1)
    h.socket({ messageId: '12', outPutType: 0, assistantMessage: '未完成片段' })
    h.socket({ messageId: '12', outPutType: 2, status: 3, errorCode: 'RETRIEVAL_FAILED', assistantMessage: '请稍后重试' })
    h.requests[0].resolve({ data: { messageId: 12, status: 1 } })
    await send
    const message = h.state.list.dataSource.list[0]
    assert.equal(message.status, ChatStatus.FAILED)
    assert.equal(message.errorCode, 'RETRIEVAL_FAILED')
    assert.equal(message.assistantMessage, '请稍后重试')
    assert.equal(h.state.panel.answering, false)
    assert.equal(h.state.list.loading, false)

    h.state.panel.formData.message = '再发一条'
    const next = h.state.panel.sendMessage()
    h.requests[1].resolve({ data: { messageId: 13, status: 1 } })
    await next
    h.socket({ messageId: 12, outPutType: 0, assistantMessage: '迟到片段' })
    assert.equal(h.state.list.dataSource.list[1].assistantMessage, '')
    assert.equal(h.state.panel.answering, true)

    const stop = h.state.panel.stop()
    h.requests[2].resolve({ data: { messageId: 13, status: 2, bizType: 'chat', assistantMessage: '先完成的答案' } })
    await stop
    assert.equal(h.state.list.dataSource.list[1].status, ChatStatus.COMPLETE)
    assert.equal(h.state.list.dataSource.list[1].assistantMessage, '先完成的答案')
    assert.equal(h.state.panel.answering, false)
  } finally {
    await h.close()
  }
})

test('新版终态携带完整正文，旧版完成信号保留已拼接的正文', () => {
  const legacy = { messageId: 2, status: 1, assistantMessage: '完整正文' }
  assert.equal(applyChatEvent(legacy, { messageId: 2, outPutType: 1, assistantMessage: '文' }), true)
  assert.equal(legacy.assistantMessage, '完整正文')
  const current = { messageId: 3, status: 1, assistantMessage: '' }
  applyChatEvent(current, { messageId: '3', outPutType: 1, status: 2, assistantMessage: '完整正文' })
  assert.equal(current.assistantMessage, '完整正文')
})

test('结构化卡片和售后指引都能作为完成状态的结果显示', () => {
  const order = { messageId: 3, status: ChatStatus.RUNNING, assistantMessage: '' }
  const base = { protocolVersion: 1, messageId: 3 }
  const payload = { bizType: 'query_order', cards: [{ orderId: 'synthetic' }] }
  assert.equal(applyChatEvent(order, { ...base, sequence: 1, eventType: 'BUSINESS_CARD', payload }), true)
  assert.equal(applyChatEvent(order, { ...base, sequence: 2, eventType: 'COMPLETED', status: 2, payload }), true)
  assert.equal(order.status, ChatStatus.COMPLETE)
  assert.deepEqual(JSON.parse(order.assistantMessage), payload.cards)
  const guidance = { messageId: 3, status: ChatStatus.RUNNING }
  assert.equal(applyChatEvent(guidance, { ...base, sequence: 1, eventType: 'COMPLETED', status: 2,
    payload: { action: { success: false, userMessage: '请在订单页操作。' } } }), true)
  assert.equal(guidance.status, ChatStatus.COMPLETE)
  assert.equal(guidance.assistantMessage, '请在订单页操作。')
})

test('切换会话隔离迟到的 HTTP 和推送，回到原会话继续使用未确认的请求 ID', async () => {
  const h = await mountChat('session-a')
  try {
    h.state.panel.formData.message = '话题 A'
    const failed = h.state.panel.sendMessage()
    const original = h.requests[0].config.params.clientRequestId
    assert.match(original, /^[0-9a-f-]{36}$/)
    await h.select('session-b')
    h.requests[0].resolve(null)
    await failed
    const submitB = h.state.panel.sendMessage
    h.state.panel.formData.message = '话题 B'
    const sendB = submitB()
    h.socket({ conversationId: 'session-a', messageId: 11, outPutType: 1, status: 2, assistantMessage: '旧话题回复' })
    assert.equal(h.state.list.dataSource.list.length, 1)
    assert.equal(h.state.list.dataSource.list[0].userMessage, '话题 B')
    assert.equal(h.state.list.dataSource.list[0].pending, true)
    h.requests[1].resolve({ data: { conversationId: 'session-b', messageId: 12, status: 1, userMessage: '话题 B' } })
    await sendB
    h.socket({ conversationId: 'session-a', messageId: 12, outPutType: 0, assistantMessage: '不属于 B' })
    assert.equal(h.state.list.dataSource.list[0].assistantMessage, '')

    await h.select('session-a')
    assert.equal(h.state.panel.formData.message, '话题 A')
    const retry = h.state.panel.sendMessage()
    assert.equal(h.requests[2].config.params.clientRequestId, original)
    await h.select('session-b')
    h.requests[2].resolve({ data: { conversationId: 'session-a', messageId: 11, status: 2 } })
    await retry
    assert.equal(h.state.list.dataSource.list.length, 0)
    assert.equal(h.state.panel.answering, false)
  } finally {
    await h.close()
  }
})

test('WS 抢先认领占位且 HTTP 回包丢失，重复分片只追加一次，缺口用终态恢复', async () => {
  const h = await mountChat('session-a')
  try {
    h.state.panel.formData.message = '话题'
    const send = h.state.panel.sendMessage()
    const clientRequestId = h.requests[0].config.params.clientRequestId
    const identity = { protocolVersion: 1, conversationId: 'session-a', clientRequestId, messageId: 15 }
    const message = h.state.list.dataSource.list[0]
    assert.equal(message.pending, true)
    h.socket({ ...identity, sequence: 1, eventType: 'ACCEPTED', payload: { question: '话题' } })
    assert.equal(message.pending, false)
    assert.equal(message.messageId, 15)
    const delta = { ...identity, sequence: 2, eventType: 'TEXT_DELTA', payload: { text: '首段' } }
    h.socket(delta)
    h.socket({ ...delta })
    h.requests[0].resolve(null)
    await send
    assert.equal(message.assistantMessage, '首段')
    h.socket({ ...delta, sequence: 4, payload: { text: '尾段' } })
    assert.equal(message.needsSnapshot, true)
    assert.equal(message.assistantMessage, '首段')
    h.socket({ ...identity, sequence: 5, eventType: 'COMPLETED', status: 2, payload: { text: '首段中段尾段' } })
    assert.equal(h.state.list.dataSource.list.length, 1)
    assert.equal(message.assistantMessage, '首段中段尾段')
    h.socket({ ...delta, sequence: 6, payload: { text: '迟到' } })
    assert.equal(message.assistantMessage, '首段中段尾段')
  } finally {
    await h.close()
  }
})

test('未收到推送也未收到发送回包时，按原请求 ID 取回已保存的消息', async () => {
  const h = await mountChat('session-a', { recover: true })
  try {
    h.state.panel.formData.message = '话题'
    const send = h.state.panel.sendMessage()
    const clientRequestId = h.requests[0].config.params.clientRequestId
    h.requests[0].resolve(null)
    await send
    assert.equal(h.requests[1].config.url, `request/session-a/${clientRequestId}`)
    h.requests[1].resolve({ data: { clientRequestId, conversationId: 'session-a', messageId: 8,
      status: 2, assistantMessage: '保存的正文' } })
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(h.state.list.dataSource.list.length, 1)
    assert.equal(h.state.list.dataSource.list[0].assistantMessage, '保存的正文')
  } finally {
    await h.close()
  }
})

test('重连后立即查询活动消息快照并恢复断线时完成的正文', async () => {
  const h = await mountChat('session-a')
  try {
    h.state.panel.formData.message = '话题'
    const send = h.state.panel.sendMessage()
    h.requests[0].resolve({ data: { conversationId: 'session-a', messageId: 9, status: 1 } })
    await send
    h.connectionState.value = { status: 'reconnecting' }
    await vue.nextTick()
    h.connectionState.value = { status: 'connected' }
    await new Promise(resolve => setTimeout(resolve, 20))
    assert.equal(h.requests[1].config.url, 'message/9')
    h.requests[1].resolve({ data: { conversationId: 'session-a', messageId: 9, status: 2, assistantMessage: '断线后保存' } })
    await vue.nextTick()
    assert.equal(h.state.list.dataSource.list[0].assistantMessage, '断线后保存')
  } finally {
    await h.close()
  }
})

test('同会话旧消息的迟到分片不切换当前正在回答的消息', async () => {
  const h = await mountChat('session-a')
  try {
    const base = { protocolVersion: 1, conversationId: 'session-a', sequence: 1, eventType: 'ACCEPTED' }
    h.socket({ ...base, messageId: 7, clientRequestId: 'old', payload: { question: '旧问题' } })
    h.socket({ ...base, messageId: 8, clientRequestId: 'new', payload: { question: '新问题' } })
    h.socket({ ...base, messageId: 7, clientRequestId: 'old', sequence: 2, eventType: 'TEXT_DELTA', payload: { text: '旧分片' } })
    assert.equal(h.state.panel.messageId, 8)
    assert.equal(h.state.list.dataSource.list[1].assistantMessage, '')
  } finally {
    await h.close()
  }
})

test('购物助手页面切换历史会话、刷新恢复选中项，并通过页面弹窗创建会话', async () => {
  const { compileScript, parse } = require('vue/compiler-sfc')
  const file = path.join(project, 'src/views/agent/Agent.vue')
  const entry = path.join(path.dirname(file), 'agent-client-test.mjs').replaceAll('\\', '/')
  const { descriptor } = parse(readFileSync(file, 'utf8'), { filename: file })
  const server = await createChatServer([{
    name: 'compile-agent-client-template',
    resolveId(id) { if (id === '/src/views/agent/agent-client-test.mjs') return entry },
    load(id) {
      if (id === entry) return compileScript(descriptor, { id: 'agent-test', inlineTemplate: true, isProd: true }).content
    },
  }])
  const node = document.createElement('div')
  document.body.append(node)
  let app
  try {
    globalThis.localStorage = dom.window.localStorage
    const { createPinia } = await server.ssrLoadModule('pinia')
    const { useLoginStore } = await server.ssrLoadModule('/src/stores/loginStore.js')
    const { default: list } = await server.ssrLoadModule('/src/views/agent/ChatList.vue')
    const { default: panel } = await server.ssrLoadModule('/src/views/agent/SendPanel.vue')
    list.render = (_ctx, _cache, _props, setup) => {
      return vue.h('div', { ref: 'scrollbarRef' }, setup.dataSource.list.map(row => row.userMessage))
    }
    panel.render = (_ctx, _cache, _props, setup) => {
      return vue.h('div', { 'data-send-scope': setup.scope })
    }
    const { default: Agent } = await server.ssrLoadModule('/src/views/agent/agent-client-test.mjs')
    const histories = []
    const creates = []
    const mount = (userId = 'synthetic-owner') => {
      const pinia = createPinia()
      useLoginStore(pinia).saveUserInfo({ userId })
      app = vue.createApp(Agent)
      app.use(pinia)
      app.provide(vue.ssrContextKey, { modules: new Set() })
      // 以原生下拉框代替 Element Plus 的弹出层，保留真实页面的选中事件。
      app.component('el-select', {
        props: ['modelValue'],
        emits: ['update:modelValue'],
        setup(props, { slots, emit }) {
          return () => vue.h('select', { value: props.modelValue,
            onChange: event => emit('update:modelValue', event.target.value) }, slots.default())
        },
      })
      app.component('el-option', { props: ['value', 'label'], render() { return vue.h('option', { value: this.value }, this.label) } })
      app.component('el-button', {
        props: ['nativeType', 'loading', 'disabled'],
        setup(props, { slots }) {
          return () => vue.h('button', { type: props.nativeType ?? 'button', disabled: props.loading || props.disabled }, slots.default())
        },
      })
      app.component('el-dialog', {
        props: ['modelValue', 'title'],
        setup(props, { slots }) {
          return () => props.modelValue ? vue.h('section', { role: 'dialog', 'aria-label': props.title }, [
            slots.default(), slots.footer(),
          ]) : null
        },
      })
      app.component('el-input', {
        props: ['modelValue'],
        emits: ['update:modelValue'],
        setup(props, { emit }) {
          return () => vue.h('input', { value: props.modelValue, onInput: event => emit('update:modelValue', event.target.value) })
        },
      })
      Object.assign(app.config.globalProperties, {
        Api: { aiConversations: 'conversations', loadHistoryMessage: 'history' },
        Request({ url, method, params }) {
          if (url === 'conversations' && method === 'GET') return Promise.resolve({ data: [
            { conversationId: 'current', title: '新会话' },
            { conversationId: 'legacy', title: '历史会话' },
          ] })
          if (url === 'conversations') return new Promise(resolve => creates.push({ params, resolve }))
          return new Promise(resolve => histories.push({ params, resolve }))
        },
      })
      app.mount(node)
    }
    const page = (row) => ({ data: { pageNo: 1, pageTotal: 1, list: [row] } })
    const flush = () => new Promise(resolve => setImmediate(resolve))
    mount()
    await flush()
    assert.equal(histories[0].params.conversationId, 'current')
    histories[0].resolve(page({ messageId: 20, conversationId: 'current', userMessage: '新会话中的问题', status: 2 }))
    await flush()
    assert.match(node.textContent, /新会话中的问题/)

    const select = node.querySelector('select')
    select.value = 'legacy'
    select.dispatchEvent(new window.Event('change', { bubbles: true }))
    await flush()
    assert.deepEqual(histories.map(({ params }) => params), [
      { pageNo: 1, maxMessageId: null, conversationId: 'current' },
      { pageNo: 1, maxMessageId: null, conversationId: 'legacy' },
    ])
    assert.doesNotMatch(node.textContent, /新会话中的问题/)
    assert.equal(node.querySelector('[data-send-scope]').dataset.sendScope, 'legacy')
    histories[1].resolve(page({ messageId: 10, conversationId: 'legacy', userMessage: '迁移前的问题', status: 2 }))
    await flush()
    assert.match(node.textContent, /迁移前的问题/)

    // 刷新会创建新的 Vue 应用，当前标签页的会话存储仍可读取。
    app.unmount()
    mount()
    await flush()
    assert.equal(node.querySelector('select').value, 'legacy')
    assert.equal(histories[2].params.conversationId, 'legacy')
    histories[2].resolve(page({ messageId: 10, conversationId: 'legacy', userMessage: '迁移前的问题', status: 2 }))
    await flush()
    assert.match(node.textContent, /迁移前的问题/)

    app.unmount()
    mount('synthetic-other-owner')
    await flush()
    assert.equal(node.querySelector('select').value, 'current')
    assert.equal(histories[3].params.conversationId, 'current')

    const open = [...node.querySelectorAll('button')].find(button => button.textContent.trim() === '新建会话')
    open.click()
    await flush()
    const dialog = () => node.querySelector('[role="dialog"]')
    assert.equal(dialog().querySelector('input').value, '新会话')
    const cancel = [...dialog().querySelectorAll('button')].find(button => button.textContent.trim() === '取消')
    cancel.click()
    await flush()
    assert.equal(dialog(), null)
    assert.equal(creates.length, 0)
    assert.equal(node.querySelector('select').value, 'current')

    open.click()
    await flush()
    const input = dialog().querySelector('input')
    input.value = '售后问题'
    input.dispatchEvent(new window.Event('input', { bubbles: true }))
    await flush()
    const create = dialog().querySelector('button[type="submit"]')
    assert.equal(create.form, dialog().querySelector('form'))
    create.click()
    assert.deepEqual(creates[0].params, { title: '售后问题' })
    creates[0].resolve(null)
    await flush()
    assert.equal(dialog().querySelector('input').value, '售后问题')
    assert.equal(node.querySelector('select').value, 'current')

    create.click()
    creates[1].resolve({ data: { conversationId: 'created', title: '售后问题' } })
    await flush()
    assert.equal(dialog(), null)
    assert.equal(node.querySelector('select').value, 'created')
    assert.equal(histories[4].params.conversationId, 'created')
  } finally {
    app?.unmount()
    node.remove()
    await server.close()
  }
})
