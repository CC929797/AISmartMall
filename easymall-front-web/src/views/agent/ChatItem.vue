<template>
  <div class="message-item">
    <div class="user-item">
      {{ data.userMessage }}
    </div>
    <div class="time">{{ proxy.Utils.formatTimeFriendly(data.sendTime) }}</div>
  </div>
  <div class="message-item">
    <div v-if="data.pending" class="ai-item">{{ data.submitting ? '正在发送…' : '发送结果待确认，可重试同一次发送。' }}</div>
    <div v-else-if="status === ChatStatus.CANCELLED" class="user-cancel">用户取消</div>
    <div v-else-if="status === ChatStatus.FAILED || status === ChatStatus.TIMED_OUT" class="ai-item">
      {{ data.assistantMessage || (status === ChatStatus.TIMED_OUT ? '回答超时，请重新发送。' : '暂时无法回答，请稍后重试。') }}
    </div>
    <template v-else>
      <!--商品搜索-->
      <ProductList :data="cards" v-if="data.bizType === 'product_search'">
      </ProductList>
      <!-- 比较卡复用实时与历史消息的结构化卡片。 -->
      <ProductComparison v-else-if="data.bizType === 'product_comparison'" :data="cards" />
      <!-- FAQ 卡片使用已核验的来源快照，历史消息与实时完成事件共用同一组件。 -->
      <FaqAnswer v-else-if="data.bizType === 'faq'" :data="cards" />
      <!--订单信息-->
      <OrderList :data="cards" v-else-if="data.bizType === 'query_order'"></OrderList>
      <!-- 评价编辑需要整条候选消息落库后才能校验归属。切换消息时销毁旧编辑状态。 -->
      <template v-else-if="data.bizType === 'review_proposal'">
        <ReviewCard v-if="status === ChatStatus.COMPLETE" :key="data.messageId"
          :message-id="data.messageId" :card="cards[0]" />
        <span v-else>正在查找待评价商品…</span>
      </template>
      <!-- 实时消息和历史记录都只保存候选或提案编号，实际状态由本人动作接口重新读取。 -->
      <template v-else-if="['cancel_proposal', 'refund_proposal', 'receipt_proposal'].includes(data.bizType)">
        <ActionCard v-if="status === ChatStatus.COMPLETE" :key="data.messageId"
          :message-id="data.messageId" :card="cards[0]" :refund="data.bizType === 'refund_proposal'"
          :receipt="data.bizType === 'receipt_proposal'" />
        <span v-else>正在核对订单…</span>
      </template>
      <div class="ai-item" v-else>
        <MarkdownView class="markdown-view" :modelValue="data.assistantMessage" v-if="data.assistantMessage">
        </MarkdownView>
        <span v-else-if="status === ChatStatus.RUNNING && phaseLabel">{{ phaseLabel }}</span>
      </div>
    </template>
  </div>
</template>

<script setup>
import OrderList from './OrderList.vue'
import ActionCard from './ActionCard.vue'
import ReviewCard from './ReviewCard.vue'
import ProductList from './ProductList.vue'
import ProductComparison from './ProductComparison.vue'
import FaqAnswer from './FaqAnswer.vue'
import { defineAsyncComponent } from 'vue'
const MarkdownView = defineAsyncComponent(() => import('@/components/markdown/MarkdownView.vue'))
import { computed, getCurrentInstance } from "vue"
import { ChatStatus } from './chatMessageState'
const { proxy } = getCurrentInstance();

const props = defineProps({
  data: {
    type: Object,
    default: () => ({}),
  },
})
const status = computed(() => props.data.status == null ? null : Number(props.data.status))
const phaseLabel = computed(() => ({
  QUERY: '正在读取数据…', INTENT: '正在识别意图…', RETRIEVAL: '正在检索…', GENERATION: '正在生成回答…',
})[props.data.phase])
const cards = computed(() => {
  try {
    const parsed = JSON.parse(props.data.assistantMessage)
    return Array.isArray(parsed) ? parsed : []
  } catch {
    return []
  }
})

</script>

<style lang="scss" scoped>
.message-item {
  margin-top: 10px;
  display: flex;
  flex-direction: column;

  .user-item {
    padding: 8px 10px;
    align-self: flex-end;
    background: #6e8efb;
    color: #fff;
    border-radius: 10px 10px 0px 10px;
  }

  .time {
    align-self: flex-end;
    font-size: 13px;
    color: var(--text3);
  }

  .ai-item {
    padding: 10px;
    border-radius: 10px 10px 10px 0px;
    color: var(--text);
    position: relative;
    min-height: 40px;
    display: flex;

    .markdown-view {
      flex: 1;
      width: 0;

      :deep(.md-editor-preview) {
        background: #fff;
      }
    }
  }

  .user-cancel {
    color: var(--text2);
  }
}
</style>
