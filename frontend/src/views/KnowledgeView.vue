<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  deleteDocument,
  getChunk,
  listDocuments,
  searchKnowledge,
  uploadFile,
  type ChunkView,
  type DocumentView,
  type SearchHit,
  type UploadProgress,
} from '@/knowledge/api'

/**
 * 知识库管理页（M3）。
 *
 * <p>上传用"分片直传 + 断点续传"：选完文件先问后端要每一片的 URL，然后 3 路并行
 * 把 8MB 的块直接 PUT 到对象存储。这条路径上浏览器只负责搬字节，不做解析，
 * 所以 500MB 的文件也不会把页面卡住。</p>
 *
 * <p>状态刷新用轮询（3 秒）而不是 SSE：解析进度是一条短生命周期的状态，
 * 为它单独造通道的收益低于维护成本；文档数量本来也不会多。</p>
 */
const documents = ref<DocumentView[]>([])
const loading = ref(false)
const uploading = ref<UploadProgress[]>([])
const fileInput = ref<HTMLInputElement | null>(null)

const query = ref('')
const searching = ref(false)
const hits = ref<SearchHit[]>([])
const searched = ref(false)

const chunkVisible = ref(false)
const chunkTitle = ref('')
const chunkBody = ref<ChunkView | null>(null)
const chunkLoading = ref(false)

let timer: number | undefined

const activeCount = computed(
  () => documents.value.filter((doc) => ['PENDING', 'PARSING', 'EMBEDDING'].includes(doc.status)).length,
)

const STATUS_TEXT: Record<string, string> = {
  PENDING: '排队中',
  PARSING: '解析中',
  EMBEDDING: '向量化',
  READY: '可检索',
  FAILED: '失败',
}

const STATUS_TYPE: Record<string, string> = {
  PENDING: 'info',
  PARSING: 'warning',
  EMBEDDING: 'warning',
  READY: 'success',
  FAILED: 'danger',
}

function fmtSize(bytes: number): string {
  if (!bytes) {
    return '0 B'
  }
  const units = ['B', 'KB', 'MB', 'GB']
  let value = bytes
  let index = 0
  while (value >= 1024 && index < units.length - 1) {
    value /= 1024
    index += 1
  }
  return `${value.toFixed(value >= 10 || index === 0 ? 0 : 1)} ${units[index]}`
}

async function load(quiet = false) {
  if (!quiet) {
    loading.value = true
  }
  try {
    documents.value = await listDocuments()
  } catch (error) {
    if (!quiet) {
      ElMessage.error(error instanceof Error ? error.message : String(error))
    }
  } finally {
    loading.value = false
  }
}

function pickFile() {
  fileInput.value?.click()
}

async function onFilePicked(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) {
    return
  }
  const entry: UploadProgress = {
    fileId: '',
    name: file.name,
    percent: 0,
    phase: 'presign',
    uploadedParts: 0,
    totalParts: 0,
  }
  uploading.value = [...uploading.value, entry]
  try {
    const result = await uploadFile(file, (progress) => {
      const index = uploading.value.findIndex((row) => row.name === progress.name)
      if (index >= 0) {
        uploading.value = uploading.value.map((row, i) => (i === index ? progress : row))
      }
    })
    // 知识库用途一定带 documentId（聊天附件才会是 null），这里兜底只是为了类型安全
    const docNo = result.documentId ? result.documentId.slice(0, 8) : '-'
    ElMessage.success(`已上传：${file.name}，开始解析（文档 ${docNo}）`)
    await load(true)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    // 成功的条目留 3 秒让用户看到 100%，失败的留到用户手动关
    setTimeout(() => {
      uploading.value = uploading.value.filter((row) => row.phase === 'error')
    }, 3000)
  }
}

async function remove(doc: DocumentView) {
  try {
    await ElMessageBox.confirm(
      `删除「${doc.name}」后它不会再被检索到（记录保留可追溯）。`,
      '删除文档',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await deleteDocument(doc.id)
    ElMessage.success('已删除')
    await load(true)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  }
}

async function runSearch() {
  const text = query.value.trim()
  if (!text) {
    hits.value = []
    searched.value = false
    return
  }
  searching.value = true
  try {
    const result = await searchKnowledge(text, 5)
    hits.value = result.hits
    searched.value = true
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    searching.value = false
  }
}

async function openChunk(chunkId: string, title: string) {
  chunkVisible.value = true
  chunkTitle.value = title
  chunkBody.value = null
  chunkLoading.value = true
  try {
    chunkBody.value = await getChunk(chunkId)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    chunkLoading.value = false
  }
}

onMounted(async () => {
  await load()
  timer = window.setInterval(() => {
    if (activeCount.value > 0) {
      void load(true)
    }
  }, 3000)
})

onBeforeUnmount(() => {
  if (timer) {
    window.clearInterval(timer)
  }
})
</script>

<template>
  <div class="aida-page">
    <header class="aida-header">
      <div>
        <h2 class="aida-header__title">知识库</h2>
        <p class="kb-sub">
          上传 PDF / Word / Markdown / 代码，AIDA 会切片并向量化。之后提问会自动带上这些资料，并标注出处。
        </p>
      </div>
      <div class="kb-actions">
        <el-button :loading="loading" text @click="load()">刷新</el-button>
        <el-button type="primary" @click="pickFile">上传文件</el-button>
        <input ref="fileInput" type="file" class="kb-file" @change="onFilePicked" />
      </div>
    </header>

    <el-alert
      v-if="activeCount > 0"
      class="kb-alert"
      type="info"
      :closable="false"
      show-icon
      :title="`${activeCount} 份文档正在处理，页面每 3 秒自动刷新`"
    />

    <section v-if="uploading.length > 0" class="kb-uploads">
      <div v-for="row in uploading" :key="row.name" class="kb-upload">
        <div class="kb-upload__head">
          <span class="kb-upload__name">{{ row.name }}</span>
          <span class="kb-upload__meta">
            {{ row.phase === 'presign' ? '申请上传地址…' : `${row.uploadedParts}/${row.totalParts} 片` }}
            · {{ row.percent }}%
          </span>
        </div>
        <el-progress
          :percentage="row.percent"
          :status="row.phase === 'error' ? 'exception' : row.percent === 100 ? 'success' : undefined"
          :stroke-width="6"
        />
      </div>
    </section>

    <section class="kb-list">
      <el-empty v-if="!loading && documents.length === 0" description="还没有文档，先上传一份试试" />
      <el-table v-else v-loading="loading" :data="documents" size="small" style="width: 100%">
        <el-table-column prop="name" label="文档" min-width="220" show-overflow-tooltip />
        <el-table-column label="大小" width="100">
          <template #default="{ row }">{{ fmtSize(row.sizeBytes) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="130">
          <template #default="{ row }">
            <el-tooltip :content="row.error || ''" :disabled="!row.error">
              <el-tag :type="STATUS_TYPE[row.status] || 'info'" size="small" effect="light">
                {{ STATUS_TEXT[row.status] || row.status }}
              </el-tag>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="切片" width="80">
          <template #default="{ row }">{{ row.chunkCount || '-' }}</template>
        </el-table-column>
        <el-table-column label="模型" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">{{ row.vectorModel || '-' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="120" fixed="right">
          <template #default="{ row }">
            <el-button text type="danger" size="small" @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <section class="kb-search">
      <h3 class="kb-search__title">检索测试</h3>
      <p class="kb-sub">用一句话验证"能不能查到"：结果只来自当前账号的资料。</p>
      <div class="kb-search__bar">
        <el-input
          v-model="query"
          placeholder="例如：MOM 项目的 Redis 配置"
          clearable
          @keyup.enter="runSearch"
        />
        <el-button type="primary" :loading="searching" @click="runSearch">检索</el-button>
      </div>
      <div v-if="hits.length > 0" class="kb-hits">
        <div v-for="(hit, index) in hits" :key="hit.chunkId" class="kb-hit">
          <div class="kb-hit__head">
            <span class="kb-hit__index">[{{ index + 1 }}]</span>
            <span class="kb-hit__doc">{{ hit.docName }}</span>
            <span class="kb-hit__seq">第 {{ hit.seq + 1 }} 段</span>
            <span class="kb-hit__score">{{ hit.score.toFixed(3) }}</span>
            <el-button text size="small" type="primary" @click="openChunk(hit.chunkId, hit.docName)">
              看原文
            </el-button>
          </div>
          <p class="kb-hit__quote">{{ hit.quote }}</p>
        </div>
      </div>
      <el-empty
        v-else-if="searched && !searching"
        description="没有命中。确认文档已经「可检索」，或换个关键词"
      />
    </section>

    <el-drawer v-model="chunkVisible" :title="chunkTitle" size="46%">
      <div v-loading="chunkLoading">
        <template v-if="chunkBody">
          <p class="kb-chunk__meta">
            第 {{ chunkBody.seq + 1 }} 段 · {{ chunkBody.tokens }} tokens
            <span v-if="chunkBody.heading"> · {{ chunkBody.heading }}</span>
          </p>
          <pre class="kb-chunk__body">{{ chunkBody.content }}</pre>
        </template>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.kb-sub {
  margin: 6px 0 0;
  color: var(--aida-muted);
  font-size: 13px;
  line-height: 1.6;
}

.kb-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.kb-file {
  display: none;
}

.kb-alert {
  margin-bottom: 12px;
}

.kb-uploads {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-bottom: 16px;
}

.kb-upload {
  padding: 10px 12px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  background: #fff;
}

.kb-upload__head {
  display: flex;
  justify-content: space-between;
  font-size: 13px;
  margin-bottom: 6px;
}

.kb-upload__name {
  font-weight: 600;
}

.kb-upload__meta {
  color: var(--aida-muted);
}

.kb-list {
  background: #fff;
  border: 1px solid #e5e7eb;
  border-radius: 10px;
  padding: 8px 12px;
  margin-bottom: 24px;
}

.kb-search {
  background: #fff;
  border: 1px solid #e5e7eb;
  border-radius: 10px;
  padding: 16px;
}

.kb-search__title {
  margin: 0 0 4px;
  font-size: 15px;
}

.kb-search__bar {
  display: flex;
  gap: 8px;
  margin: 12px 0;
}

.kb-hits {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.kb-hit {
  border: 1px solid #eef2f7;
  border-radius: 8px;
  padding: 10px 12px;
  background: #fafbff;
}

.kb-hit__head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}

.kb-hit__index {
  font-weight: 700;
  color: #4f46e5;
}

.kb-hit__doc {
  font-weight: 600;
}

.kb-hit__seq,
.kb-hit__score {
  color: var(--aida-muted);
  font-size: 12px;
}

.kb-hit__quote {
  margin: 8px 0 0;
  font-size: 13px;
  line-height: 1.7;
  color: #374151;
  white-space: pre-wrap;
}

.kb-chunk__meta {
  color: var(--aida-muted);
  font-size: 12px;
  margin: 0 0 10px;
}

.kb-chunk__body {
  margin: 0;
  padding: 12px;
  background: #f8fafc;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  font-size: 13px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 70vh;
  overflow: auto;
}
</style>
