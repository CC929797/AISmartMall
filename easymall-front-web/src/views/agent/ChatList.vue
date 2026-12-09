<template>
  <div class="message-list" @scroll="handleScroll" ref="scrollbarRef">
    <div v-if="
      dataSource.pageNo >= dataSource.pageTotal &&
      !loadingHistory &&
      dataSource.list.length > 0
    " class="reach-top">
      没有更多数据了
    </div>
    <div class="loading-data" v-if="loadingHistory">
      <img :src="proxy.Utils.getLocalResource('loading.gif')" />数据加载中....
    </div>
    <ChatItem v-for="item in dataSource.list" :key="item.clientRequestId ?? item.messageId" :data="item"></ChatItem>
    <img :src="proxy.Utils.getLocalResource('loading.gif')" v-if="loading" class="loading">
    <div class="no-data-tips" v-if="historyFailed">
      <el-button text @click="loadHistoryMessage">重新加载历史</el-button>
    </div>
    <div class="no-data-tips" v-else-if="!loadingHistory && dataSource.list.length === 0">我是您的专属购物助手，有什么可以帮您？</div>
  </div>
</template>

<script setup>
import { getCurrentInstance, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { mitter } from '@/eventbus/eventBus'
import { useMessageStore } from '@/stores/messageStore'
import { connectionState } from '@/utils/worker/websocket.manager.js'
import ChatItem from './ChatItem.vue'
import { ChatStatus, applyChatEvent, isTerminalStatus, messageKey } from './chatMessageState'

const { proxy } = getCurrentInstance()
const props = defineProps({ conversationId: String, attempts: Map })
const messageStore = useMessageStore()
const scrollbarRef = ref()
const loading = ref(false)
const loadingHistory = ref(false)
const historyFailed = ref(false)
const dataSource = ref({ list: [] })
const earlyEvents = new Map()
let awaitingAcceptance = false
let activeMessageId = null
let maxMessageId = null
let disposed = false
let statusTimer
let snapshotRequest
let pendingLookup

const inConversation = (event) => event?.conversationId === props.conversationId

const goBottom = async (forceBottom = false) => {
  await nextTick()
  const scrollbar = scrollbarRef.value
  if (!scrollbar) return
  const distanceToBottom = scrollbar.scrollHeight - scrollbar.scrollTop - scrollbar.clientHeight
  if (forceBottom || distanceToBottom <= 200) {
    scrollbar.scrollTo({ top: scrollbar.scrollHeight })
  }
}

const findMessage = (id) => dataSource.value.list.find((item) => item.messageId != null && messageKey(item.messageId) === id)
const findByRequest = (id) => id && dataSource.value.list.find((item) => item.clientRequestId === id)

const bindMessage = (record) => {
  const existing = findMessage(messageKey(record.messageId)) || findByRequest(record.clientRequestId)
  const message = existing ?? {
    conversationId: props.conversationId, clientRequestId: record.clientRequestId,
    status: ChatStatus.RUNNING, assistantMessage: '', sendTime: Date.now(),
  }
  message.messageId = record.messageId
  message.userMessage = record.userMessage ?? message.userMessage
  message.sendTime = record.sendTime ?? message.sendTime
  message.clientRequestId = record.clientRequestId ?? message.clientRequestId
  message.pending = false
  if (!existing) dataSource.value.list.push(message)
  if (message.clientRequestId && props.attempts?.get(props.conversationId)?.clientRequestId === message.clientRequestId) {
    props.attempts.delete(props.conversationId)
    mitter.emit('messageAccepted', message)
  }
  return existing ?? findMessage(messageKey(record.messageId))
}

const finishActiveMessage = () => {
  activeMessageId = null
  loading.value = false
  clearTimeout(statusTimer)
  snapshotRequest?.controller.abort()
  snapshotRequest = null
  mitter.emit('answering', { conversationId: props.conversationId, messageId: null })
}

// 切回会话或错过推送时，从数据库恢复最终状态。实时文字仍走 WebSocket。
const checkActiveStatus = (id, immediate = false) => {
  if (!props.conversationId || activeMessageId !== id || snapshotRequest?.id === id) return
  clearTimeout(statusTimer)
  statusTimer = setTimeout(async () => {
    if (disposed || activeMessageId !== id) return
    const request = { id, controller: new AbortController() }
    snapshotRequest = request
    try {
      const result = await proxy.Request({
        url: proxy.Api.aiMessage(id), method: 'GET', showLoading: false, showError: false,
        signal: request.controller.signal,
      })
      if (!disposed && activeMessageId === id && isTerminalStatus(result?.data?.status)) {
        applyTerminalSnapshot(result.data)
      }
    } finally {
      if (snapshotRequest === request) snapshotRequest = null
      if (!disposed && activeMessageId === id) checkActiveStatus(id)
    }
  }, immediate ? 0 : 4000)
}

const onSocketMessage = (event) => {
  if (!event || !inConversation(event)) return
  const id = messageKey(event.messageId)
  let message = findMessage(id)
  if (event.protocolVersion === 1) {
    const pending = findByRequest(event.clientRequestId)
    if (pending?.messageId != null && messageKey(pending.messageId) !== id) return
    if (message?.clientRequestId && message.clientRequestId !== event.clientRequestId) return
    message = bindMessage({ ...event, userMessage: event.userMessage ?? event.payload?.question })
    const hadGap = message.needsSnapshot
    if (!applyChatEvent(message, event)) return
    if (isTerminalStatus(message.status)) {
      if (id === activeMessageId) finishActiveMessage()
    } else {
      activateMessage(message)
      if (activeMessageId === id) {
        if (!hadGap && message.needsSnapshot) checkActiveStatus(id, true)
        loading.value = !message.assistantMessage && !message.phase
      }
    }
    goBottom()
    return
  }
  if (!message) {
    if (awaitingAcceptance || (loadingHistory.value && maxMessageId == null)) {
      let pending = earlyEvents.get(id)
      if (!pending) {
        pending = { conversationId: event.conversationId, messageId: event.messageId, status: ChatStatus.RUNNING, assistantMessage: '' }
        earlyEvents.set(id, pending)
      }
      applyChatEvent(pending, event)
    }
    return
  }
  if (!applyChatEvent(message, event)) return
  if (id === activeMessageId) {
    loading.value = false
    if (isTerminalStatus(message.status)) finishActiveMessage()
  }
  goBottom()
}

const activateMessage = (message) => {
  const id = messageKey(message.messageId)
  if (activeMessageId != null && Number(activeMessageId) >= Number(id)) return
  snapshotRequest?.controller.abort()
  snapshotRequest = null
  activeMessageId = id
  loading.value = !message.assistantMessage
  mitter.emit('answering', { conversationId: props.conversationId, messageId: message.messageId })
  const early = earlyEvents.get(id)
  earlyEvents.delete(id)
  if (early) onSocketMessage({ ...early, outPutType: isTerminalStatus(early.status) ? 1 : 0 })
  if (activeMessageId === id) checkActiveStatus(id)
}

const onSendMessage = (message) => {
  if (!inConversation(message) || message.messageId == null) return
  const existing = bindMessage(message)
  if (isTerminalStatus(message.status)) applyTerminalSnapshot(message)
  else if (!isTerminalStatus(existing.status)) activateMessage(existing)
  goBottom(true)
}

const applyTerminalSnapshot = (message) => {
  if (!inConversation(message) || message.messageId == null) return
  bindMessage(message)
  onSocketMessage({ ...message, protocolVersion: null, outPutType: 1 })
}

const recoverPending = async () => {
  const id = props.conversationId
  const attempt = props.attempts?.get(id)
  if (!attempt || pendingLookup?.id === attempt.clientRequestId || !proxy.Api.aiMessageByRequest) return
  pendingLookup?.controller.abort()
  const request = { id: attempt.clientRequestId, controller: new AbortController() }
  pendingLookup = request
  try {
    const result = await proxy.Request({ url: proxy.Api.aiMessageByRequest(id, request.id),
      method: 'GET', showLoading: false, showError: false, signal: request.controller.signal })
    if (!disposed && props.attempts?.get(id)?.clientRequestId === request.id && result?.data) {
      onSendMessage(result.data)
    }
  } finally {
    if (pendingLookup === request) pendingLookup = null
  }
}

const onMessageSubmitting = (event) => {
  if (!inConversation(event)) return
  const pending = findByRequest(event.clientRequestId)
  if (event.rejected) {
    if (pending?.pending) dataSource.value.list.splice(dataSource.value.list.indexOf(pending), 1)
    return
  }
  awaitingAcceptance = event.submitting
  if (props.conversationId && event.submitting && !pending) {
    dataSource.value.list.push({ conversationId: event.conversationId, clientRequestId: event.clientRequestId,
      userMessage: event.text, assistantMessage: '', sendTime: Date.now(), pending: true, submitting: true })
    goBottom(true)
  } else if (pending?.pending) {
    pending.submitting = event.submitting
  }
  if (!event.submitting) recoverPending()
  if (!awaitingAcceptance && !loadingHistory.value) earlyEvents.clear()
}

const loadHistoryMessage = async () => {
  const pageNo = (dataSource.value.pageNo || 0) + 1
  if (loadingHistory.value || pageNo > dataSource.value.pageTotal) return
  const oldScrollHeight = scrollbarRef.value?.scrollHeight ?? 0
  loadingHistory.value = true
  try {
    const result = await proxy.Request({
      url: proxy.Api.loadHistoryMessage,
      params: { pageNo, maxMessageId, ...(props.conversationId ? { conversationId: props.conversationId } : {}) },
      showLoading: false,
    })
    if (disposed) return
    historyFailed.value = !result
    if (!result) return
    const { data } = result
    if (data.pageNo === 1 && data.list.length > 0) maxMessageId = data.list[0].messageId
    const olderMessages = data.list.filter((message) => {
      if (!findMessage(messageKey(message.messageId)) && !findByRequest(message.clientRequestId)) return true
      onSendMessage(message)
      return false
    }).sort((a, b) => a.messageId - b.messageId)
    dataSource.value = { ...data, list: [...olderMessages, ...dataSource.value.list] }
    if (data.pageNo === 1 && activeMessageId == null) {
      const running = olderMessages.find(message => Number(message.status) === ChatStatus.RUNNING)
      if (running) activateMessage(running)
    }
    if (data.pageNo > 1) {
      await nextTick()
      if (scrollbarRef.value) scrollbarRef.value.scrollTop = scrollbarRef.value.scrollHeight - oldScrollHeight - 40
    } else {
      goBottom(true)
    }
  } finally {
    loadingHistory.value = false
    if (!awaitingAcceptance) earlyEvents.clear()
  }
}

const handleScroll = (event) => {
  if (event.target.scrollTop === 0) loadHistoryMessage()
}

watch(() => messageStore.message, onSocketMessage, { flush: 'sync' })
watch(() => connectionState.value.status, (status, previous) => {
  if (previous === 'connected' && status !== 'connected' && activeMessageId != null) {
    const message = findMessage(activeMessageId)
    if (message) message.needsSnapshot = true
  }
  if (status === 'connected') {
    if (activeMessageId != null) checkActiveStatus(activeMessageId, true)
    recoverPending()
  }
})

onMounted(() => {
  mitter.on('sendMessage', onSendMessage)
  mitter.on('cancelMessage', applyTerminalSnapshot)
  mitter.on('messageSubmitting', onMessageSubmitting)
  const attempt = props.attempts?.get(props.conversationId)
  if (attempt) {
    dataSource.value.list.push({ conversationId: props.conversationId, clientRequestId: attempt.clientRequestId,
      userMessage: attempt.text, assistantMessage: '', sendTime: Date.now(), pending: true, submitting: attempt.submitting })
    recoverPending()
  }
  loadHistoryMessage()
})

onUnmounted(() => {
  disposed = true
  clearTimeout(statusTimer)
  snapshotRequest?.controller.abort()
  pendingLookup?.controller.abort()
  mitter.off('sendMessage', onSendMessage)
  mitter.off('cancelMessage', applyTerminalSnapshot)
  mitter.off('messageSubmitting', onMessageSubmitting)
})
</script>

<style lang="scss" scoped>
.message-list {
  height: 100%;
  padding: 10px 15px;
  overflow: auto;

  &::-webkit-scrollbar {
    width: 4px;
    height: 4px;
  }

  .reach-top {
    text-align: center;
    height: 30px;
    color: var(--text3);
  }

  .loading-data {
    height: 40px;
    display: flex;
    align-items: center;
    justify-content: center;
    color: var(--text);
    font-size: 13px;

    img {
      width: 16px;
      margin-right: 5px;
    }
  }

  .loading {
    width: 16px;
    height: 16px;
  }
}

.no-data-tips {
  text-align: center;
  color: var(--text2);
}
</style>
