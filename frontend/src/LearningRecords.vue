<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { createQuizApi } from './api/practice'
import type { Chapter, Feedback, Question } from './api/practice'

type Tab = 'history' | 'mistakes' | 'chapter-stats'
type History = { itemId: string; question: Question; feedback: Feedback | null
  issuedAt: string; itemStatus: 'ISSUED' | 'ANSWERED' | 'SKIPPED' | 'CANCELLED' }
type Mistake = { itemId: string; question: Question; feedback: Feedback }
type Stats = { chapterId: string; effectiveAttempts: number; correctAttempts: number; issuedCount: number
  smartIssuedCount: number; skippedCount: number; rawAccuracy: number | null }
type Page<T> = { items: T[]; page: number; pageSize: number; total: number }

const props = defineProps<{ ownerId: string }>()
const api = createQuizApi()
const tabs = { history: '答题历史', mistakes: '错题本', 'chapter-stats': '章节统计' }
const statusNames = { ISSUED: '待答', ANSWERED: '已答', SKIPPED: '已跳过', CANCELLED: '已取消' }
const date = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
const percent = new Intl.NumberFormat('zh-CN', { style: 'percent', maximumFractionDigits: 1 })
const tab = ref<Tab>('history')
const entries = ref<Page<History | Mistake> | null>(null)
const stats = ref<Stats[] | null>(null)
const chapterNames = ref<Record<string, string>>({})
const loading = ref(false)
const problem = ref('')
const heading = ref<HTMLElement | null>(null)
const requestedPage = ref(1)
let request = 0

async function load(view: Tab, page = 1) {
  const current = ++request
  tab.value = view
  requestedPage.value = page
  entries.value = null
  stats.value = null
  problem.value = ''
  loading.value = true
  try {
    if (view === 'chapter-stats') {
      const [records, chapters] = await Promise.all([
        api.get<Stats[]>('/api/v1/learning/chapter-stats'),
        api.get<Chapter[]>('/api/v1/chapters').catch(() => []),
      ])
      await api.confirmActor(props.ownerId)
      if (current !== request) return
      stats.value = records
      chapterNames.value = Object.fromEntries(chapters.map(({ chapterId, name }) => [chapterId, name]))
    } else {
      const records = await api.get<Page<History | Mistake>>('/api/v1/learning/' + view + '?page=' + page)
      await api.confirmActor(props.ownerId)
      if (current !== request) return
      entries.value = records
    }
  } catch {
    if (current === request) problem.value = '无法读取学习记录。请重新加载，或确认登录状态。'
  } finally {
    if (current === request) loading.value = false
  }
}

function changePage(page: number) {
  heading.value?.focus()
  void load(tab.value, page)
}

onMounted(() => load('history'))
onBeforeUnmount(() => { request++ })
</script>

<template>
  <section class="card" aria-labelledby="records-heading">
    <h2 id="records-heading" ref="heading" tabindex="-1">学习记录</h2>
    <nav class="actions record-tabs" aria-label="记录类型">
      <button v-for="(label, view) in tabs" :key="view" type="button" class="secondary"
        :aria-pressed="tab === view" @click="load(view)">{{ label }}</button>
    </nav>
    <p v-if="loading" role="status">正在读取{{ tabs[tab] }}…</p>
    <template v-else-if="problem">
      <p role="alert" class="error">{{ problem }}</p>
      <button type="button" class="secondary" @click="changePage(requestedPage)">重新加载</button>
    </template>
    <template v-else-if="entries">
      <p v-if="!entries.items.length">{{ tab === 'mistakes' ? '当前没有活跃错题。' : '当前没有历史记录。' }}</p>
      <ol v-else class="record-list">
        <li v-for="entry in entries.items" :key="entry.itemId">
          <h3>{{ entry.question.stem }}</h3>
          <p class="muted">
            {{ entry.question.chapterCode }} · 修订 {{ entry.question.revision }}
            <template v-if="'itemStatus' in entry"> · {{ statusNames[entry.itemStatus] }} · {{ date.format(new Date(entry.issuedAt)) }}</template>
          </p>
          <details v-if="entry.feedback">
            <summary>{{ entry.feedback.isCorrect ? '回答正确' : '回答错误' }}，查看反馈</summary>
            <p>你的答案 {{ entry.feedback.selectedKeys.join('、') }}</p>
            <p>正确答案 {{ entry.feedback.correctKeys.join('、') }}</p>
            <p>{{ entry.feedback.explanation }}</p>
          </details>
        </li>
      </ol>
      <div v-if="entries.total > entries.pageSize" class="actions">
        <button type="button" class="secondary" :disabled="entries.page === 1"
          @click="changePage(entries!.page - 1)">上一页</button>
        <span>第 {{ entries.page }} 页，共 {{ entries.total }} 条</span>
        <button type="button" class="secondary" :disabled="entries.page * entries.pageSize >= entries.total"
          @click="changePage(entries!.page + 1)">下一页</button>
      </div>
    </template>
    <template v-else-if="stats">
      <p v-if="!stats.length">当前没有章节统计。</p>
      <div v-else class="stats-table" tabindex="0">
        <table>
          <caption>按章节统计</caption>
          <thead><tr><th scope="col">章节</th><th scope="col">作答</th><th scope="col">正确</th>
            <th scope="col">正确率</th><th scope="col">发题</th><th scope="col">跳过</th></tr></thead>
          <tbody>
            <tr v-for="row in stats" :key="row.chapterId">
              <th scope="row">{{ chapterNames[row.chapterId] ?? '章节 ' + row.chapterId }}</th>
              <td>{{ row.effectiveAttempts }}</td><td>{{ row.correctAttempts }}</td>
              <td>{{ row.rawAccuracy === null ? '无作答' : percent.format(row.rawAccuracy) }}</td>
              <td>{{ row.issuedCount }}</td><td>{{ row.skippedCount }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
  </section>
</template>

<style scoped>
.record-tabs { margin-top: 1rem; }
.record-list { padding: 0; list-style: none; }
.record-list li { padding: 1rem 0; border-bottom: 1px solid #bacdc5; }
.record-list h3 { overflow-wrap: anywhere; font-weight: 550; }
.record-list p { margin: 0.4rem 0; }
summary { cursor: pointer; font-weight: 600; }
.stats-table { max-width: 100%; overflow: auto; margin-top: 1rem; }
table { width: 100%; border-collapse: collapse; text-align: left; }
caption { text-align: left; font-weight: 600; margin-bottom: 0.6rem; }
th, td { padding: 0.6rem 0.7rem; border-bottom: 1px solid #bacdc5; white-space: nowrap; }
</style>
