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
import ProductList from './ProductList.vue'
import ProductComparison from './ProductComparison.vue'
import FaqAnswer from './FaqAnswer.vue'
import MarkdownView from '@/components/markdown/MarkdownView.vue'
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
