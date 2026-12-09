<template>
  <div class="chat-body">
    <div class="chat-header">
      <div class="ai-avatar iconfont icon-robot"></div>
      <div class="ai-title">AI智能购物助手</div>
    </div>
    <div v-if="connectionState.status !== 'connected'" class="connection-status" role="status" aria-live="polite">
      <span>{{ connectionTip }}</span>
      <el-button v-if="connectionState.status === 'failed'" size="small" @click="initWs({ force: true })">重新连接</el-button>
    </div>
    <div v-if="ownerId" class="conversation-bar">
      <el-select
        :model-value="selectedId"
        @update:model-value="selectConversation"
        aria-label="会话"
        placeholder="选择会话"
        :loading="loadingConversations"
      >
        <el-option
          v-for="conversation in conversations"
          :key="conversation.conversationId"
          :value="conversation.conversationId"
          :label="conversation.archived ? conversation.title + '（已归档）' : conversation.title"
        />
      </el-select>
      <el-button :disabled="loadingConversations || creating" @click="openCreateDialog">新建会话</el-button>
      <el-button v-if="selected && !selected.archived" :loading="archiving" @click="archiveConversation">归档</el-button>
      <el-button v-if="listFailed" @click="loadConversations">重试</el-button>
    </div>
    <template v-if="selected">
      <!-- 切换会话时重建列表和发送面板，重新加载第一页并重置当前会话的发送状态。 -->
      <ChatList :key="'history-' + selectedId" class="chat-list-panel" :conversation-id="selectedId" :attempts="attempts" />
      <SendPanel v-if="!selected.archived" :key="'send-' + selectedId" :conversation-id="selectedId" :attempts="attempts" />
      <p v-else class="conversation-notice">会话已归档，可以查看历史消息。</p>
    </template>
    <p v-else class="conversation-notice">{{ ownerId ? '选择一个会话或新建会话。' : '登录后即可使用购物助手。' }}</p>
    <el-dialog
      v-model="createDialogVisible"
      title="新建会话"
      width="min(420px, calc(100% - 32px))"
      align-center
      :close-on-click-modal="false"
      :close-on-press-escape="!creating"
      :show-close="!creating"
      @open-auto-focus="focusConversationTitle"
    >
      <form id="create-ai-conversation" class="conversation-form" @submit.prevent="createConversation">
        <label for="ai-conversation-title">会话名称</label>
        <el-input
          id="ai-conversation-title"
          ref="conversationTitleInput"
          v-model="conversationTitle"
          :maxlength="100"
          :disabled="creating"
          show-word-limit
        />
      </form>
      <template #footer>
        <el-button :disabled="creating" @click="createDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" native-type="submit" form="create-ai-conversation">
          创建
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import ChatList from './ChatList.vue'
import SendPanel from './SendPanel.vue'
import { computed, getCurrentInstance, onUnmounted, reactive, ref, watch } from 'vue'
import { useLoginStore } from '@/stores/loginStore'
const { proxy } = getCurrentInstance()

import { initWs, closeWebSocket, connectionState } from '@/utils/worker/websocket.manager.js'

const login = useLoginStore()
const ownerId = computed(() => login.userInfo?.userId)
const conversations = ref([])
const selectedId = ref('')
const selected = computed(() => conversations.value.find(item => item.conversationId === selectedId.value))
const attempts = reactive(new Map())
const loadingConversations = ref(false)
const createDialogVisible = ref(false)
const conversationTitle = ref('')
const conversationTitleInput = ref()
const creating = ref(false)
const archiving = ref(false)
const listFailed = ref(false)
let sessionVersion = 0
let pendingOwner

const selectionKey = (owner) => `easymall.agent.conversation.${owner}`
const pendingKey = (owner) => `easymall.agent.pending.${owner}`

// 仅暂存尚未确认的发送。同一页签刷新后仍按原请求 ID 查找或重试。
watch(attempts, () => {
  if (!pendingOwner) return
  try {
    if (!attempts.size) window.sessionStorage.removeItem(pendingKey(pendingOwner))
    else window.sessionStorage.setItem(pendingKey(pendingOwner), JSON.stringify(Array.from(attempts,
      ([id, { text, clientRequestId }]) => [id, { text, clientRequestId }])))
  } catch { /* 存储不可用时使用内存中的发送记录。 */ }
}, { flush: 'sync' })

const restoreAttempts = (owner) => {
  try {
    const saved = JSON.parse(window.sessionStorage.getItem(pendingKey(owner)) ?? '[]')
    if (!Array.isArray(saved)) return
    for (const [id, request] of saved) {
      if (typeof id === 'string' && typeof request?.clientRequestId === 'string' && typeof request.text === 'string') {
        attempts.set(id, { ...request, submitting: false })
      }
    }
  } catch { /* 单个页签的无效暂存无需阻塞聊天页面。 */ }
}

const selectConversation = (id) => {
  selectedId.value = id
  if (!ownerId.value || !id) return
  // 同一标签页刷新时可以恢复选中项，登录账号各自保存会话 ID。
  try {
    window.sessionStorage.setItem(selectionKey(ownerId.value), id)
  } catch {
    // 浏览器禁止存储时，仍可在当前页面正常切换。
  }
}

const readLastConversationId = (owner) => {
  try {
    return window.sessionStorage.getItem(selectionKey(owner))
  } catch {
    return null
  }
}

const connectionTip = computed(() => {
  if (connectionState.value.status === 'failed') return '连接暂时不可用，请检查网络后重新连接'
  if (connectionState.value.status === 'reconnecting') return `连接已断开，正在进行第 ${connectionState.value.retryCount} 次重连`
  return '正在连接购物助手…'
})

const loadConversations = async () => {
  if (loadingConversations.value) return
  const session = sessionVersion
  const owner = ownerId.value
  loadingConversations.value = true
  const result = await proxy.Request({ url: proxy.Api.aiConversations, method: 'GET', showLoading: false })
  if (session !== sessionVersion || owner !== ownerId.value) return
  loadingConversations.value = false
  listFailed.value = !result
  if (!result) return
  conversations.value = result.data
  const lastId = readLastConversationId(owner)
  const lastConversation = conversations.value.find(item => item.conversationId === lastId)
  selectConversation(selected.value?.conversationId ?? lastConversation?.conversationId ?? conversations.value[0]?.conversationId ?? '')
}

const openCreateDialog = () => {
  if (!ownerId.value || loadingConversations.value || creating.value) return
  conversationTitle.value = '新会话'
  createDialogVisible.value = true
}

const focusConversationTitle = () => {
  conversationTitleInput.value?.focus()
  conversationTitleInput.value?.select()
}

const createConversation = async () => {
  if (!ownerId.value || !createDialogVisible.value || creating.value) return
  const title = conversationTitle.value
  if (title.trim().length > 100) {
    proxy.Message.warning('会话名称最多 100 个字符')
    return
  }
  const session = sessionVersion
  const owner = ownerId.value
  creating.value = true
  const result = await proxy.Request({
    url: proxy.Api.aiConversations, params: { title }, showLoading: false,
  })
  if (session !== sessionVersion || owner !== ownerId.value) return
  creating.value = false
  if (result) {
    conversations.value.unshift(result.data)
    selectConversation(result.data.conversationId)
    createDialogVisible.value = false
  }
}

const archiveConversation = async () => {
  if (!selected.value || archiving.value) return
  const session = sessionVersion
  const conversation = selected.value
  archiving.value = true
  const result = await proxy.Request({
    url: proxy.Api.archiveAiConversation(conversation.conversationId), showLoading: false,
  })
  if (session !== sessionVersion) return
  archiving.value = false
  if (result) conversation.archived = true
}

watch([ownerId, () => login.userInfo?.token], ([owner], [previous]) => {
  sessionVersion++
  pendingOwner = null
  if (previous && previous !== owner) {
    try { window.sessionStorage.removeItem(pendingKey(previous)) } catch { /* 存储可能不可用。 */ }
  }
  attempts.clear()
  conversations.value = []
  selectedId.value = ''
  createDialogVisible.value = false
  loadingConversations.value = creating.value = archiving.value = listFailed.value = false
  if (owner) {
    restoreAttempts(owner)
    pendingOwner = owner
    initWs()
    loadConversations()
  }
}, { immediate: true })

onUnmounted(() => {
  sessionVersion++
  pendingOwner = null
  attempts.clear()
  closeWebSocket()
})
</script>

<style lang="scss" scoped>
.conversation-form {
  display: grid;
  gap: 8px;
}

.chat-body {
  .connection-status {
    padding: 8px 12px;
    display: flex;
    gap: 12px;
    align-items: center;
    background: #fff7e6;
    color: #704600;
  }
  width: min(800px, 100%);
  margin: 10px auto;
  background-color: white;
  border-radius: 12px;
  box-shadow: 0 5px 20px rgba(0, 0, 0, 0.1);
  overflow: hidden;

  .chat-header {
    background: linear-gradient(135deg, #ff6b6b, #a777e3);
    color: white;
    padding: 10px;
    display: flex;
    align-items: center;

    .ai-avatar {
      width: 36px;
      height: 36px;
      border-radius: 50%;
      display: flex;
      align-items: center;
      justify-content: center;
      font-size: 30px;
    }

    .ai-title {
      font-size: 18px;
      font-weight: 600;
      margin-left: 10px;
    }
  }

  .chat-list-panel {
    height: max(240px, calc(100vh - 350px));
  }

  .conversation-bar {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    padding: 10px 15px;
    border-bottom: 1px solid #eee;

    .el-select { flex: 1; min-width: 160px; }
    .el-button { margin-left: 0; }
  }

  .conversation-notice {
    padding: 12px 15px;
    color: var(--text2);
  }
}
</style>
