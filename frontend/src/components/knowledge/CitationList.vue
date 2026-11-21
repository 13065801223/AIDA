<script setup lang="ts">
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getChunk, type Citation } from '@/knowledge/api'

/**
 * 回答下面的"出处"条（M3）。
 *
 * <p>点开看的是**检索当时**命中的那段原文：即使文档后来被改过，
 * 这条历史回答依据的是什么仍然可核对。</p>
 */
const props = defineProps<{ citations: Citation[] }>()

const visible = ref(false)
const title = ref('')
const meta = ref('')
const body = ref('')
const loading = ref(false)

async function open(citation: Citation, index: number) {
  visible.value = true
  title.value = `[${index + 1}] ${citation.docName}`
  meta.value = `第 ${citation.seq + 1} 段 · 相似度 ${citation.score.toFixed(3)}`
  body.value = citation.quote || ''
  loading.value = true
  try {
    const chunk = await getChunk(citation.chunkId)
    body.value = chunk.content
    meta.value = `第 ${chunk.seq + 1} 段 · ${chunk.tokens} tokens` + (chunk.heading ? ` · ${chunk.heading}` : '')
  } catch (error) {
    // 片段可能随文档一起被删了：这时退回到快照里的原文，不能让抽屉空着
    ElMessage.warning(error instanceof Error ? error.message : String(error))
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div v-if="props.citations.length > 0" class="cites">
    <span class="cites__label">出处</span>
    <button
      v-for="(citation, index) in props.citations"
      :key="citation.chunkId"
      type="button"
      class="cites__item"
      @click="open(citation, index)"
    >
      [{{ index + 1 }}] {{ citation.docName }} · 第 {{ citation.seq + 1 }} 段
    </button>
  </div>

  <el-drawer v-model="visible" :title="title" size="44%">
    <p class="cites__meta">{{ meta }}</p>
    <pre v-loading="loading" class="cites__body">{{ body }}</pre>
  </el-drawer>
</template>

<style scoped>
.cites {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin: 6px 0 0 38px;
}

.cites__label {
  font-size: 12px;
  color: var(--aida-muted);
}

.cites__item {
  border: 1px solid #dbeafe;
  background: #eff6ff;
  color: #1d4ed8;
  border-radius: 999px;
  padding: 2px 10px;
  font-size: 12px;
  cursor: pointer;
  max-width: 320px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cites__item:hover {
  background: #dbeafe;
}

.cites__meta {
  margin: 0 0 10px;
  color: var(--aida-muted);
  font-size: 12px;
}

.cites__body {
  margin: 0;
  padding: 12px;
  background: #f8fafc;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  font-size: 13px;
  line-height: 1.75;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 70vh;
  overflow: auto;
}
</style>
