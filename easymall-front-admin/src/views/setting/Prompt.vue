<template>
  <el-tabs v-model="key" :before-leave="beforeLeave" @tab-change="load">
    <el-tab-pane v-for="item in types" :key="item.key" :name="item.key" :label="item.desc" />
  </el-tabs>
  <section v-loading="busy" v-if="key">
    <p>当前生效 V{{ current }} · {{ fields }}。每个占位符使用一次。</p>
    <el-input v-model="content" type="textarea" :rows="12" maxlength="12000" show-word-limit />
    <div class="actions">
      <el-input v-model.trim="note" placeholder="填写修改原因，保存后仍需检查并发布" maxlength="300" />
      <el-button type="primary" :disabled="!note || !content.trim() || !ready" @click="draft"
        >保存为新草稿</el-button
      >
    </div>
    <p>冒烟检查验证固定样本的模板渲染与输出字段。发布前请另行确认实际回答效果。</p>
    <el-table :data="rows" empty-text="正在使用初始模板，首次保存时会保留 V0 供回退">
      <el-table-column label="版本" width="85"
        ><template #default="{ row }">V{{ row.versionNo }}</template></el-table-column
      >
      <el-table-column prop="status" label="状态" width="80" />
      <el-table-column prop="createdBy" label="修改人" width="110" />
      <el-table-column prop="changeNote" label="修改说明" />
      <el-table-column label="模板检查" min-width="165">
        <template #default="{ row }">
          {{ row.smokeResult || '待检查' }}
          <div v-if="row.evaluationId" class="ref">{{ row.evaluationId }}</div>
        </template>
      </el-table-column>
      <el-table-column prop="publishedAt" label="最近发布时间" min-width="155" />
      <el-table-column label="操作" width="210">
        <template #default="{ row }">
          <el-button link @click="preview = row">查看</el-button>
          <el-button v-if="row.status === '草稿'" link type="primary" @click="smoke(row)">冒烟检查</el-button>
          <el-button
            v-if="row.status !== '当前'"
            link
            type="primary"
            :disabled="!row.evaluationId"
            @click="publish(row)"
          >
            {{ row.status === '历史' ? '回退' : '发布' }}
          </el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-dialog :model-value="!!preview" title="历史模板" @close="preview = null">
      <pre>{{ preview?.content }}</pre>
    </el-dialog>
  </section>
</template>
<script setup>
import { ref, computed, getCurrentInstance, onMounted } from 'vue'
import { ElMessageBox } from 'element-plus'
const { proxy } = getCurrentInstance()
const types = ref([]),
  key = ref(''),
  rows = ref([]),
  content = ref(''),
  note = ref(''),
  preview = ref(null)
const busy = ref(false),
  ready = ref(false),
  original = ref('')
const current = computed(() => rows.value.find((v) => v.status === '当前')?.versionNo ?? 0)
const fields = computed(
  () =>
    ({
      global: '无占位符',
      product_search: '{{candidates}}、{{question}}',
      faqV1: '{{sources}}、{{question}}',
    })[key.value] || '{{question}}',
)
const confirm = (message) =>
  ElMessageBox.confirm(message, '提示词管理').then(
    () => true,
    () => false,
  )
// 防止慢请求把其他类型的模板写到新标签，也避免切换时无意丢弃本地编辑。
const beforeLeave = () =>
  !busy.value && ((content.value === original.value && !note.value) || confirm('放弃未保存的修改？'))
// 表单展示已发布的正文。预览草稿不会替换生效模板，也不会把旧的修改说明带到其他标签。
async function load() {
  if (!key.value || busy.value) return
  busy.value = true
  ready.value = false
  rows.value = []
  content.value = original.value = note.value = ''
  try {
    const result = await proxy.Request({ url: proxy.Api.promptVersions, params: { key: key.value } })
    if (!result) return
    rows.value = result.data
    const active = rows.value.find((r) => r.status === '当前')
    const text =
      active?.content ??
      (await proxy.Request({ url: proxy.Api.getPromptDetail, params: { key: key.value } }))?.data
    if (text == null) return
    content.value = original.value = text
    ready.value = true
  } finally {
    busy.value = false
  }
}
// 不从客户端传入操作人。发布请求带上当前版本号，后端持锁检查，避免多人操作静默覆盖。
async function operate(url, params, success) {
  if (busy.value || !ready.value) return
  busy.value = true
  let result
  try {
    result = await proxy.Request({ url, params: { key: key.value, ...params } })
  } finally {
    busy.value = false
  }
  if (result) {
    proxy.Message.success(success)
    await load()
  }
}
const draft = () =>
  operate(proxy.Api.savePrompt, { value: content.value, note: note.value }, '草稿已保存，生效版本未变')
// 冒烟检查只传不可变版本号，服务端从数据库重新读取正文，防止检查对象和发布对象不一致。
const smoke = async (row) => {
  if (await beforeLeave()) await operate(proxy.Api.smokePrompt, { version: row.versionNo }, '模板检查通过')
}
async function publish(row) {
  if (
    (await beforeLeave()) &&
    (await confirm('确认将生效模板从 V' + current.value + ' 切换到 V' + row.versionNo + '？'))
  ) {
    await operate(
      proxy.Api.publishPrompt,
      { version: row.versionNo, expected: current.value },
      '生效版本已切换',
    )
  }
}
onMounted(async () => {
  const result = await proxy.Request({ url: proxy.Api.loadPromptList })
  types.value = result?.data || []
  key.value = types.value[0]?.key || ''
  await load()
})
</script>
<style scoped>
.actions {
  display: flex;
  gap: 12px;
  margin: 16px 0;
}
.ref {
  font-size: 12px;
  overflow-wrap: anywhere;
  color: var(--el-text-color-secondary);
}
pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
</style>
