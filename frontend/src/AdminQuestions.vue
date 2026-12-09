<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { ApiError, createQuizApi } from './api/practice'
import type { Chapter, QuestionType } from './api/practice'
import { createAdminQuestionsApi, draftFrom, questionPayload } from './api/admin-questions'
import type { AdminQuestion, Draft, ReviewStatus } from './api/admin-questions'

const props = defineProps<{ ownerId: string }>()
const transport = createQuizApi()
type AdminApi = ReturnType<typeof createAdminQuestionsApi>
type QuestionPage = Awaited<ReturnType<AdminApi['list']>>

const chapters = ref<Chapter[]>([])
const chapterFilter = ref('')
const statusFilter = ref<ReviewStatus | ''>('')
const page = ref<QuestionPage | null>(null)
const currentQuestion = ref<AdminQuestion | null>(null)
const draft = ref<Draft | null>(null)
const busy = ref(false)
const problem = ref('')
const notice = ref('')
const revisionConflict = ref(false)
const disableConfirm = ref(false)
const focusHeading = ref<HTMLElement | null>(null)
let generation = 0

const statuses = { DRAFT: '草稿', APPROVED: '已审核', DISABLED: '已停用' }
const difficulties = { EASY: '简单', MEDIUM: '中等', HARD: '困难' }
const types = { SINGLE: '单选题', MULTIPLE: '多选题', TRUE_FALSE: '判断题' }
const errors: Record<string, string> = {
  UNAUTHENTICATED: '会话已失效，请重新登录。',
  IDENTITY_CHANGED: '账号已切换，请重新确认身份。',
  FORBIDDEN: '当前账号或环境没有执行此操作的权限。',
  CSRF_INVALID: '安全令牌已失效，请重试。',
  INVALID_REQUEST: '请求格式无效，请检查输入。',
  INVALID_QUESTION: '题目或审核记录不符合要求。请核对题目内容、来源和对应版本。',
  RESOURCE_NOT_FOUND: '题目不存在，或当前环境未启用题库管理。',
  REVISION_CONFLICT: '题目版本已变更，请重新读取最新版本后再操作。',
}

function reset() {
  chapters.value = []
  page.value = null
  currentQuestion.value = null
  draft.value = null
  disableConfirm.value = false
  revisionConflict.value = false
}

async function run(work: (api: AdminApi, current: () => boolean) => Promise<void>) {
  if (busy.value) return
  const identity = props.ownerId
  const request = generation
  const current = () => request === generation && identity === props.ownerId
  busy.value = true
  problem.value = ''
  notice.value = ''
  try {
    await work(createAdminQuestionsApi(transport, identity), current)
  } catch (error) {
    if (!current()) return
    if (error instanceof ApiError) {
      if (error.status === 401) reset()
      revisionConflict.value = error.code === 'REVISION_CONFLICT' || revisionConflict.value
      const reference = /^[a-z0-9-]{1,64}$/i.test(error.requestId) ? '（请求编号 ' + error.requestId + '）' : ''
      problem.value = (errors[error.code] ?? '题库请求失败，请重试。') + reference
    } else {
      problem.value = '暂时无法读取或确认题库操作。请重新查询后再操作。'
    }
  } finally {
    if (current()) busy.value = false
  }
}

function readPage(number: number, loadChapters = false) {
  return run(async (api, current) => {
    if (loadChapters) {
      const values = await api.chapters()
      if (!current()) return
      chapters.value = values
    }
    await updatePage(api, current, number)
  })
}

async function updatePage(api: AdminApi, current: () => boolean, requested: number) {
  const chapter = chapterFilter.value
  const status = statusFilter.value
  let result = await api.list(requested, chapter, status)
  if (!current()) return
  const last = Math.max(1, Math.ceil(result.total / result.pageSize))
  if (requested > last) result = await api.list(last, chapter, status)
  if (current()) page.value = result
}

function openQuestion(id: string) {
  return run(async (api, current) => {
    const question = await api.detail(id)
    if (!current()) return
    currentQuestion.value = question
    draft.value = null
    revisionConflict.value = false
    disableConfirm.value = false
  })
}

function edit(question?: AdminQuestion) {
  currentQuestion.value = question ?? null
  draft.value = draftFrom(chapterFilter.value || chapters.value[0]?.chapterId || '', question)
  problem.value = ''
  notice.value = ''
  revisionConflict.value = false
  disableConfirm.value = false
}

function switchType(type: QuestionType) {
  const form = draft.value
  if (!form || form.type === type) return
  if (type === 'TRUE_FALSE') {
    form.options = [{ key: 'true', text: '正确' }, { key: 'false', text: '错误' }]
    form.selected = []
  } else if (form.type === 'TRUE_FALSE') {
    form.options = [{ key: 'A', text: '' }, { key: 'B', text: '' }]
    form.selected = []
  } else if (type === 'SINGLE' && form.selected.length > 1) {
    form.selected = []
  }
  form.type = type
}

function selectAnswer(index: number, checked: boolean) {
  const form = draft.value
  if (!form) return
  if (form.type !== 'MULTIPLE') form.selected = [index]
  else if (checked) form.selected = [...form.selected, index]
  else form.selected = form.selected.filter((item) => item !== index)
}

function addOption() {
  const form = draft.value
  if (!form) return
  const keys = new Set(form.options.map((option) => option.key))
  let count = form.options.length + 1
  let key = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ'.split('').find((letter) => !keys.has(letter))
  if (!key) {
    do { key = 'option_' + count++ } while (keys.has(key))
  }
  form.options.push({ key, text: '' })
}

function removeOption(index: number) {
  const form = draft.value
  if (!form || form.options.length <= 2) return
  form.options.splice(index, 1)
  form.selected = form.selected.filter((item) => item !== index).map((item) => item > index ? item - 1 : item)
}

function save() {
  if (!draft.value || busy.value || revisionConflict.value) return
  let payload: ReturnType<typeof questionPayload>
  try {
    payload = questionPayload(draft.value)
  } catch (error) {
    problem.value = error instanceof Error ? error.message : '请检查题目内容。'
    return
  }
  const existing = currentQuestion.value
  return run(async (api, current) => {
    const saved = existing
      ? await api.update(existing.questionId, existing.revision, payload)
      : await api.create(payload)
    if (!current()) return
    draft.value = null
    currentQuestion.value = saved
    notice.value = '已保存版本 ' + saved.revision + '。'
    await updatePage(api, current, page.value?.page ?? 1)
  })
}

function disable() {
  const target = currentQuestion.value
  if (!target || revisionConflict.value || !disableConfirm.value) return
  return run(async (api, current) => {
    const result = await api.disable(target.questionId, target.revision)
    if (!current()) return
    currentQuestion.value = { ...target, revision: result.revision, reviewStatus: result.status }
    disableConfirm.value = false
    notice.value = '题目已停用。'
    await updatePage(api, current, page.value?.page ?? 1)
  })
}

function chapterLabel(id: string) {
  const chapter = chapters.value.find((item) => item.chapterId === id)
  return chapter ? chapter.code + ' ' + chapter.name : '章节 ' + id
}

function answerLabel(question: AdminQuestion) {
  if (typeof question.answerKeys === 'boolean') {
    return question.options.find((option) => option.key === String(question.answerKeys))?.text ?? String(question.answerKeys)
  }
  return question.answerKeys.join('、')
}

watch(() => props.ownerId, () => {
  generation++
  busy.value = false
  reset()
  chapterFilter.value = ''
  statusFilter.value = ''
  void readPage(1, true)
}, { immediate: true })

watch([draft, currentQuestion], () => focusHeading.value?.focus(), { flush: 'post' })
onBeforeUnmount(() => { generation++ })
</script>

<template>
  <section class="card" aria-labelledby="admin-questions-heading">
    <h2 id="admin-questions-heading">题库管理</h2>
    <p v-if="problem" class="error" role="alert">{{ problem }}</p>
    <p v-if="notice" class="notice" role="status">{{ notice }}</p>
    <p v-if="busy" class="muted" role="status">正在处理题库请求…</p>

    <form class="filters actions" @submit.prevent="readPage(1)">
      <label>章节
        <select v-model="chapterFilter" :disabled="busy || Boolean(draft)">
          <option value="">全部章节</option>
          <option v-for="chapter in chapters" :key="chapter.chapterId" :value="chapter.chapterId">
            {{ chapter.code }} {{ chapter.name }}
          </option>
        </select>
      </label>
      <label>状态
        <select v-model="statusFilter" :disabled="busy || Boolean(draft)">
          <option value="">全部状态</option>
          <option v-for="(label, status) in statuses" :key="status" :value="status">{{ label }}</option>
        </select>
      </label>
      <button type="submit" :disabled="busy || Boolean(draft)">筛选</button>
      <button type="button" class="secondary" :disabled="busy || Boolean(draft) || !chapters.length" @click="edit()">
        新建题目
      </button>
    </form>
    <button v-if="!page && !busy" type="button" class="secondary" @click="readPage(1, true)">重新读取题库</button>

    <template v-if="page">
      <p v-if="!page.items.length" class="muted">当前条件下没有题目。</p>
      <ul v-else class="question-list">
        <li v-for="question in page.items" :key="question.questionId">
          <div>
            <strong>{{ question.code }}</strong>
            <p>{{ question.stem }}</p>
            <small>{{ chapterLabel(question.chapterId) }} · {{ difficulties[question.difficulty] }} ·
              {{ statuses[question.reviewStatus] }} · 版本 {{ question.revision }}</small>
          </div>
          <button type="button" class="secondary" :disabled="busy || Boolean(draft)"
            :aria-label="'查看题目 ' + question.code" @click="openQuestion(question.questionId)">查看</button>
        </li>
      </ul>
      <div v-if="page.total > page.pageSize" class="actions pagination">
        <button type="button" class="secondary" :disabled="busy || Boolean(draft) || page.page <= 1"
          @click="readPage(page.page - 1)">上一页</button>
        <span>第 {{ page.page }} 页，共 {{ page.total }} 道题</span>
        <button type="button" class="secondary"
          :disabled="busy || Boolean(draft) || page.page * page.pageSize >= page.total"
          @click="readPage(page.page + 1)">下一页</button>
      </div>
    </template>

    <section v-if="draft" class="detail" aria-labelledby="admin-edit-heading">
      <h3 id="admin-edit-heading" ref="focusHeading" tabindex="-1">
        {{ currentQuestion ? '编辑 ' + currentQuestion.code : '新建题目' }}
      </h3>
      <p v-if="currentQuestion" class="muted">当前版本 {{ currentQuestion.revision }}，保存后生成新版本。</p>
      <p v-if="revisionConflict && currentQuestion">
        <button type="button" class="secondary" :disabled="busy" @click="openQuestion(currentQuestion.questionId)">
          重新读取最新版本
        </button>
      </p>
      <form @submit.prevent="save">
        <fieldset :disabled="busy">
          <div class="editor-grid">
            <label>题目编码
              <input v-model="draft.code" :readonly="Boolean(currentQuestion)" pattern="[A-Za-z0-9_\-]{1,64}" required>
            </label>
            <label>章节
              <select v-model="draft.chapterId" required>
                <option value="" disabled>请选择</option>
                <option v-if="draft.chapterId && !chapters.some((chapter) => chapter.chapterId === draft?.chapterId)"
                  :value="draft.chapterId">{{ chapterLabel(draft.chapterId) }}</option>
                <option v-for="chapter in chapters" :key="chapter.chapterId" :value="chapter.chapterId">
                  {{ chapter.code }} {{ chapter.name }}
                </option>
              </select>
            </label>
            <label>题型
              <select :value="draft.type" @change="switchType(($event.target as HTMLSelectElement).value as QuestionType)">
                <option v-for="(label, type) in types" :key="type" :value="type">{{ label }}</option>
              </select>
            </label>
            <label>难度
              <select v-model="draft.difficulty">
                <option v-for="(label, level) in difficulties" :key="level" :value="level">{{ label }}</option>
              </select>
            </label>
          </div>
          <label>题干<textarea v-model="draft.stem" rows="3" required></textarea></label>

          <fieldset class="options-group">
            <legend>选项和正确答案</legend>
            <div v-for="(option, index) in draft.options" :key="index" class="editor-option">
              <label>编号
                <input v-model="option.key" :readonly="draft.type === 'TRUE_FALSE'" pattern="[A-Za-z0-9_\-]+" required
                  :aria-label="'选项 ' + (index + 1) + ' 编号'">
              </label>
              <label>选项文字
                <input v-model="option.text" required :aria-label="'选项 ' + (index + 1) + ' 文字'">
              </label>
              <label class="answer-choice">
                <input name="question-correct" :type="draft.type === 'MULTIPLE' ? 'checkbox' : 'radio'"
                  :checked="draft.selected.includes(index)"
                  @change="selectAnswer(index, ($event.target as HTMLInputElement).checked)"
                  :aria-label="'选项 ' + (index + 1) + ' 是正确答案'">
                正确项
              </label>
              <button v-if="draft.type !== 'TRUE_FALSE' && draft.options.length > 2" type="button" class="secondary"
                :aria-label="'移除选项 ' + (index + 1)" @click="removeOption(index)">移除</button>
            </div>
            <button v-if="draft.type !== 'TRUE_FALSE'" type="button" class="secondary" @click="addOption">添加选项</button>
          </fieldset>

          <label>解析<textarea v-model="draft.explanation" rows="3" required></textarea></label>
          <div class="editor-grid">
            <label>来源引用 <input v-model="draft.sourceRef" maxlength="255" required></label>
            <label>保存状态
              <select v-model="draft.reviewStatus">
                <option v-for="(label, status) in statuses" :key="status" :value="status">{{ label }}</option>
              </select>
            </label>
            <label v-if="draft.reviewStatus === 'APPROVED'">新版本审核编号
              <input v-model="draft.reviewRef" maxlength="255" required>
            </label>
          </div>
          <div class="actions">
            <button type="submit" :disabled="revisionConflict">保存题目</button>
            <button type="button" class="secondary" @click="draft = null">取消编辑</button>
          </div>
        </fieldset>
      </form>
    </section>

    <section v-else-if="currentQuestion" class="detail" aria-labelledby="admin-question-heading">
      <h3 id="admin-question-heading" ref="focusHeading" tabindex="-1">{{ currentQuestion.code }}</h3>
      <p class="muted">{{ chapterLabel(currentQuestion.chapterId) }} · {{ types[currentQuestion.type] }} ·
        {{ difficulties[currentQuestion.difficulty] }} · {{ statuses[currentQuestion.reviewStatus] }} ·
        版本 {{ currentQuestion.revision }}</p>
      <p class="verbatim">{{ currentQuestion.stem }}</p>
      <ul>
        <li v-for="option in currentQuestion.options" :key="option.key">
          {{ option.key }} · {{ option.text }}
        </li>
      </ul>
      <dl>
        <dt>答案</dt><dd>{{ answerLabel(currentQuestion) }}</dd>
        <dt>解析</dt><dd class="verbatim">{{ currentQuestion.explanation }}</dd>
        <dt>来源</dt><dd>{{ currentQuestion.sourceRef }}</dd>
        <template v-if="currentQuestion.reviewRef">
          <dt>审核编号</dt><dd>{{ currentQuestion.reviewRef }}</dd>
        </template>
      </dl>
      <div v-if="revisionConflict" class="actions">
        <button type="button" class="secondary" :disabled="busy" @click="openQuestion(currentQuestion.questionId)">
          重新读取最新版本
        </button>
      </div>
      <div v-else-if="disableConfirm" class="actions">
        <p>停用后，学习者的既有作答记录仍可查看。</p>
        <button type="button" :disabled="busy" @click="disable">确认停用</button>
        <button type="button" class="secondary" :disabled="busy" @click="disableConfirm = false">取消</button>
      </div>
      <div v-else class="actions">
        <button type="button" :disabled="busy" @click="edit(currentQuestion)">编辑题目</button>
        <button v-if="currentQuestion.reviewStatus !== 'DISABLED'" type="button" class="secondary"
          :disabled="busy" @click="disableConfirm = true">停用题目</button>
      </div>
    </section>
  </section>
</template>

<style scoped>
.filters { align-items: end; margin: 1rem 0; }
.filters > label { margin: 0; }
label { display: grid; gap: .3rem; }
select, textarea { min-height: 2.75rem; max-width: 100%; border: 1px solid #779790; padding: .35rem .65rem; font: inherit; }
textarea { width: 100%; resize: vertical; }
.question-list { padding: 0; list-style: none; }
.question-list li { display: flex; gap: 1rem; justify-content: space-between; align-items: center; padding: .8rem 0; border-bottom: 1px solid #bacdc5; }
.question-list p { margin: .2rem 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.question-list button { flex-shrink: 0; }
.detail { margin-top: 1.25rem; padding-top: 1rem; border-top: 1px solid #bacdc5; overflow-wrap: anywhere; }
.detail > form > fieldset > label, .editor-grid, .options-group { margin: .8rem 0; }
.editor-grid { display: grid; gap: .75rem; grid-template-columns: repeat(auto-fit, minmax(min(100%, 11rem), 1fr)); }
.editor-option { display: grid; grid-template-columns: minmax(4rem, .35fr) minmax(6rem, 1fr) auto auto; align-items: end; gap: .55rem; margin-bottom: .6rem; }
.answer-choice { display: flex; align-items: center; min-height: 2.75rem; }
.verbatim { white-space: pre-wrap; }
dt { font-weight: 600; margin-top: .35rem; }
dd { margin-left: 0; }
@media (max-width: 36rem) {
  .editor-option { grid-template-columns: minmax(4rem, .35fr) minmax(0, 1fr); }
}
</style>
