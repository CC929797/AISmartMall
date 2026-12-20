<template>
  <article v-if="answer" class="faq">
    <h4>商城政策</h4>
    <!-- 逐条并列展示适用范围及原文。只渲染普通文本，绝不把文档中的 HTML 和网址当作页面链接。 -->
    <section v-for="source in answer.sources" :key="source.sourceId">
      <strong v-if="source.applicableConditions">适用条件 · {{ source.applicableConditions }}</strong>
      <p>{{ source.content }} [{{ source.sourceId }}]</p>
      <details>
        <summary>
          [{{ source.sourceId }}] {{ source.title }} · {{ source.updateTime.replace('T', ' ') }} 更新
        </summary>
        <small
          >回答时的知识快照 · FAQ {{ source.questionId }} · V{{ source.version }} · 第
          {{ source.chunkIndex + 1 }} 段</small
        >
        <p>{{ source.question }}</p>
        <p>{{ source.content }}</p>
      </details>
    </section>
    <small>依据回答时的政策。再次询问可核对最新规则。</small>
  </article>
  <p v-else>暂时无法展示政策依据，请重新提问。</p>
</template>
<script setup>
import { computed } from 'vue'
const props = defineProps({ data: { type: Array, default: () => [] } })
// 旧记录或损坏的卡片不直接输出 JSON，防止渲染错误影响整段聊天历史。
const answer = computed(() => {
  const value = props.data[0]
  return Array.isArray(value?.sources) &&
    value.sources.length &&
    value.sources.every(
      (s) =>
        typeof s?.content === 'string' &&
        typeof s?.updateTime === 'string' &&
        typeof s?.title === 'string' &&
        /^F[1-9]\d*$/.test(s.sourceId) &&
        Number.isInteger(s.chunkIndex) &&
        s.chunkIndex >= 0,
    )
    ? value
    : null
})
</script>
<style scoped>
.faq {
  border: 1px solid var(--el-border-color);
  border-radius: 8px;
  padding: 12px 16px;
  overflow-wrap: anywhere;
  line-height: 1.6;
}
h4 {
  margin: 0 0 8px;
}
p {
  white-space: pre-wrap;
  margin: 6px 0;
}
details {
  border-top: 1px solid var(--el-border-color-lighter);
  padding: 8px 0;
}
summary {
  cursor: pointer;
  color: var(--el-color-primary);
}
small {
  color: var(--el-text-color-secondary);
}
</style>
