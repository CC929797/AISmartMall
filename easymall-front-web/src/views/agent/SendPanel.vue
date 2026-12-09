<template>
  <div class="send-panel">
    <div class="tips-panel">
      <div class="tip-title">
        试试这样说
      </div>
      <el-tag v-for="tip in tips" class="tip-tag" type="success" @click="addTip(tip)">{{ tip }}</el-tag>
    </div>
    <el-form :model="formData" :rules="rules" ref="formDataRef" @submit.prevent>
      <!--input输入-->
      <el-form-item label="" prop="">
        <el-input clearable placeholder="请输入你的问题" type="textarea" v-model.trim="formData.message" resize="none"
          :maxlength="1000" :autosize="{ minRows: 3, maxRows: 5 }" @keyup.enter="sendMessage"></el-input>
      </el-form-item>
      <div class="op-panel">
        <div class="op-panel-right">
          <div class="iconfont icon-send" @click="sendMessage" v-if="!answering">
          </div>
          <div class="iconfont icon-stop" @click="stop" v-else></div>
        </div>
      </div>
    </el-form>
  </div>
</template>

<script setup>
import { computed, getCurrentInstance, onMounted, onUnmounted, reactive, ref } from 'vue'
import { mitter } from '@/eventbus/eventBus'
import { connectionState } from '@/utils/worker/websocket.manager.js'
import { ChatStatus } from './chatMessageState'

const { proxy } = getCurrentInstance()
const props = defineProps({ conversationId: String, attempts: Map })
const attempts = props.attempts ?? reactive(new Map())
const scope = props.conversationId
const tips = [
  '推荐一些新颖的玩具',
  '我的订单',
  '怎么查看物流',
  '怎么申请退款',
  '你是谁',
]
const formData = ref({ message: attempts.get(scope)?.text ?? '' })
const formDataRef = ref()
const rules = { message: [{ required: true, message: '请输入内容' }] }
const answering = ref(false)
const submitting = computed(() => Boolean(attempts.get(scope)?.submitting))
const messageId = ref()
let disposed = false

const newRequestId = () => {
  if (globalThis.crypto.randomUUID) return globalThis.crypto.randomUUID()
  const bytes = globalThis.crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6] & 15) | 64
  bytes[8] = (bytes[8] & 63) | 128
  const hex = [...bytes].map(byte => byte.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}

const sendMessage = async () => {
  const text = formData.value.message?.trim()
  if (submitting.value || answering.value || !text || text.length > 1000) return
  if (connectionState.value.status !== 'connected') {
    proxy.Message.warning('连接尚未恢复，请稍后发送')
    return
  }
  const previous = attempts.get(scope)
  const clientRequestId = previous?.text === text ? previous.clientRequestId : newRequestId()
  if (previous && previous.clientRequestId !== clientRequestId) {
    mitter.emit('messageSubmitting', { conversationId: scope, clientRequestId: previous.clientRequestId, rejected: true })
  }
  attempts.set(scope, { text, clientRequestId, submitting: true })
  mitter.emit('messageSubmitting', { conversationId: scope, clientRequestId, text, submitting: true })
  try {
    const result = await proxy.Request({
      url: proxy.Api.sendMessage,
      showLoading: false,
      showError: false,
      params: { message: text, ...(scope ? { conversationId: scope, clientRequestId } : {}) },
      errorCallback: (error) => {
        if (attempts.get(scope)?.clientRequestId !== clientRequestId) return
        attempts.delete(scope)
        mitter.emit('messageSubmitting', { conversationId: scope, clientRequestId, rejected: true })
        if (!disposed) proxy.Message.error(error?.info || '请求失败，请稍后重试')
      },
    })
    if (!result || attempts.get(scope)?.clientRequestId !== clientRequestId) return
    attempts.delete(scope)
    mitter.emit('sendMessage', { ...result.data, clientRequestId: result.data.clientRequestId ?? clientRequestId,
      userMessage: result.data.userMessage ?? text, assistantMessage: result.data.assistantMessage ?? '' })
  } finally {
    const current = attempts.get(scope)
    if (current?.clientRequestId === clientRequestId) current.submitting = false
    mitter.emit('messageSubmitting', { conversationId: scope, clientRequestId, submitting: false })
  }
}

const stop = async () => {
  const targetId = messageId.value
  const result = await proxy.Request({
    url: proxy.Api.cancelMessage,
    showLoading: true,
    params: { messageId: targetId, ...(scope ? { conversationId: scope } : {}) },
  })
  if (!disposed && result) {
    mitter.emit('cancelMessage', result.data ?? { conversationId: scope, messageId: targetId, status: ChatStatus.CANCELLED })
  }
}

const addTip = (tip) => {
  formData.value.message = tip
}

const onAnswering = (event) => {
  if (event.conversationId !== scope) return
  messageId.value = event.messageId
  answering.value = event.messageId != null
}
const onAccepted = (message) => {
  if (message.conversationId === scope && message.userMessage === formData.value.message) formData.value.message = ''
}
onMounted(() => {
  mitter.on('answering', onAnswering)
  mitter.on('sendMessage', onAccepted)
  mitter.on('messageAccepted', onAccepted)
})
onUnmounted(() => {
  disposed = true
  mitter.off('answering', onAnswering)
  mitter.off('sendMessage', onAccepted)
  mitter.off('messageAccepted', onAccepted)
})
</script>

<style lang="scss" scoped>
.send-panel {
  border-top: 1px solid #e0e0e0;
  padding: 10px;

  :deep(.el-textarea__inner) {
    border: none;
    box-shadow: none;
  }

  .tips-panel {
    display: flex;
    align-items: center;
    margin-bottom: 5px;

    .tip-title {
      padding-left: 10px;
      margin-right: 10px;
      color: var(--text2);
    }

    .tip-tag {
      margin-right: 5px;
      cursor: pointer;
    }
  }

  .op-panel {
    display: flex;
    align-items: center;
    justify-content: flex-end;

    .iconfont {
      cursor: pointer;
    }

    .icon-send {
      color: #fff;
      border-radius: 50%;
      padding: 5px;
      font-size: 20px;
      background: var(--green);
    }

    .icon-stop {
      font-size: 31px;
      color: red;
      border-radius: 50%;
    }
  }
}
</style>
