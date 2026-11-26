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
    <ChatItem v-for="item in dataSource.list" :key="item.messageId" :data="item"></ChatItem>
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
import ChatItem from './ChatItem.vue'
import { ChatStatus, applyChatEvent, isTerminalStatus, messageKey } from './chatMessageState'

const { proxy } = getCurrentInstance()
const props = defineProps({ conversationId: String })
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

const findMessage = (id) => dataSource.value.list.find((item) => messageKey(item.messageId) === id)

const finishActiveMessage = () => {
  activeMessageId = null
  loading.value = false
  clearTimeout(statusTimer)
  mitter.emit('answering', { conversationId: props.conversationId, messageId: null })
}

// 切回会话或错过推送时，从数据库恢复最终状态。实时文字仍走 WebSocket。
const checkActiveStatus = (id) => {
  clearTimeout(statusTimer)
  if (!props.conversationId) return
  statusTimer = setTimeout(async () => {
    const result = await proxy.Request({
      url: proxy.Api.aiMessage(id), method: 'GET', showLoading: false, showError: false,
    })
    if (disposed || activeMessageId !== id) return
    if (result && isTerminalStatus(result.data.status)) applyTerminalSnapshot(result.data)
    if (activeMessageId === id) checkActiveStatus(id)
  }, 4000)
}

const onSocketMessage = (event) => {
  if (!event || !inConversation(event)) return
  const id = messageKey(event.messageId)
  const message = findMessage(id)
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

watch(() => messageStore.message, onSocketMessage, { flush: 'sync' })

const activateMessage = (message) => {
  const id = messageKey(message.messageId)
  if (activeMessageId === id) return
  activeMessageId = id
  loading.value = !message.assistantMessage
  mitter.emit('answering', { conversationId: props.conversationId, messageId: message.messageId })
  const early = earlyEvents.get(id)
  earlyEvents.delete(id)
  if (early) onSocketMessage({ ...early, outPutType: isTerminalStatus(early.status) ? 1 : 0 })
  if (activeMessageId === id) checkActiveStatus(id)
}

const onSendMessage = (message) => {
  if (!inConversation(message)) return
  const id = messageKey(message.messageId)
  const existing = findMessage(id)
  if (!existing) dataSource.value.list.push(message)
  if (isTerminalStatus(message.status)) applyTerminalSnapshot(message)
  else if (!isTerminalStatus(existing?.status)) activateMessage(existing ?? message)
  goBottom(true)
}

const applyTerminalSnapshot = (message) => onSocketMessage({ ...message, outPutType: 1 })

const onMessageSubmitting = (event) => {
  if (!inConversation(event)) return
  awaitingAcceptance = event.submitting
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
      if (!findMessage(messageKey(message.messageId))) return true
      if (isTerminalStatus(message.status)) applyTerminalSnapshot(message)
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

onMounted(() => {
  mitter.on('sendMessage', onSendMessage)
  mitter.on('cancelMessage', applyTerminalSnapshot)
  mitter.on('messageSubmitting', onMessageSubmitting)
  loadHistoryMessage()
})

onUnmounted(() => {
  disposed = true
  clearTimeout(statusTimer)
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
