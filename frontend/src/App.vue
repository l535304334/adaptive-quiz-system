<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { answerPayload, createPractice, createQuizApi } from './api/practice'
import type { Chapter, Difficulty, PracticeMode } from './api/practice'
import LearningRecords from './LearningRecords.vue'
import AdminQuestions from './AdminQuestions.vue'

const api = createQuizApi()
const practice = createPractice(api, sessionStorage)
const { state } = practice
const checking = ref(true)
const registering = ref(false)
const accountCode = ref('')
const password = ref('')
const selection = ref<string[]>([])
const stageHeading = ref<HTMLElement | null>(null)
const inputMode = ref<PracticeMode>('SMART')
const inputCount = ref(2)
const inputDifficulty = ref<Difficulty>('MEDIUM')
const inputChapter = ref('')
const chapters = ref<Chapter[]>([])
const chapterError = ref('')
const showRecords = ref(false)
const item = computed(() => state.session?.pendingItem)
const feedback = computed(() => item.value ? null : state.session?.lastFeedback)
const answer = computed(() => item.value ? answerPayload(item.value.question.type, selection.value) : null)
const commandDisabled = computed(() => state.busy || state.hasPending)
const stage = computed(() => {
  if (item.value) return 'item:' + item.value.itemId
  if (feedback.value) return 'feedback:' + feedback.value.attemptId
  return state.session ? 'session:' + state.session.status : state.actor?.role
})
const types = { SINGLE: '单选题', MULTIPLE: '多选题', TRUE_FALSE: '判断题' }
const difficulties = { EASY: '简单', MEDIUM: '中等', HARD: '困难' }
const modes = { SMART: '智能练习', SPECIAL: '专项练习', WRONG: '错题练习' }

watch(() => item.value?.itemId, () => { selection.value = [] })
watch(stage, () => { if (!checking.value) stageHeading.value?.focus() }, { flush: 'post' })
watch(() => state.actor?.userId, () => {
  showRecords.value = false
  inputMode.value = 'SMART'
  inputCount.value = 2
  inputChapter.value = ''
  chapters.value = []
  chapterError.value = ''
})
watch(inputMode, async (mode, _previous, onCleanup) => {
  if (mode !== 'SPECIAL' || chapters.value.length || !state.actor) return
  const owner = state.actor.userId
  let stale = false
  onCleanup(() => { stale = true })
  chapterError.value = ''
  try {
    const list = await api.get<Chapter[]>('/api/v1/chapters')
    await api.confirmActor(owner)
    if (!stale && state.actor?.userId === owner) {
      chapters.value = list
      inputChapter.value = list[0]?.code ?? ''
      if (!inputChapter.value) chapterError.value = '没有可选章节。'
    }
  } catch {
    if (!stale && state.actor?.userId === owner) chapterError.value = '无法读取章节，请切换模式后重试。'
  }
})

onMounted(async () => {
  await practice.restore()
  checking.value = false
})

function changeAuthMode() {
  registering.value = !registering.value
  password.value = ''
  state.problem = ''
  state.notice = ''
}

async function authenticate() {
  const submittedPassword = password.value
  password.value = ''
  await practice.authenticate(registering.value ? 'register' : 'login', accountCode.value, submittedPassword)
  if (state.notice) registering.value = false
}

function select(key: string, checked: boolean) {
  if (item.value?.question.type !== 'MULTIPLE') {
    selection.value = [key]
    return
  }
  selection.value = checked ? [...selection.value, key] : selection.value.filter((value) => value !== key)
}

function submit() {
  if (answer.value) void practice.submit(answer.value)
}

function start() {
  const mode = inputMode.value
  const targetCount = inputCount.value
  void practice.start(mode === 'SPECIAL'
    ? { mode, targetCount, chapterCode: inputChapter.value, difficulty: inputDifficulty.value }
    : { mode, targetCount })
}
</script>

<template>
  <header class="topbar">
    <div class="header-content">
      <h1>自适应刷题系统</h1>
      <div v-if="state.actor" class="account">
        <span>{{ state.actor.accountCode }}</span>
        <button type="button" class="secondary" :disabled="state.busy" @click="practice.logout">退出</button>
      </div>
    </div>
  </header>
  <main>
    <p v-if="state.problem" class="error" role="alert">{{ state.problem }}</p>
    <p v-if="state.notice" class="notice" role="status">{{ state.notice }}</p>
    <p v-if="checking" role="status">正在恢复登录状态…</p>
    <section v-else-if="!state.actor" class="card" aria-labelledby="auth-heading">
      <h2 id="auth-heading">{{ registering ? '注册学习者账号' : '登录' }}</h2>
      <form @submit.prevent="authenticate">
        <label>
          账号
          <input v-model="accountCode" required autocomplete="username" autocapitalize="none" spellcheck="false"
            :disabled="state.busy" :pattern="registering ? '[a-z][a-z0-9_]{3,31}' : undefined">
        </label>
        <label>
          密码
          <input v-model="password" type="password" required :disabled="state.busy"
            :autocomplete="registering ? 'new-password' : 'current-password'">
        </label>
        <p v-if="registering" class="muted">账号以小写字母开头，共 4–32 个小写字母、数字或下划线。密码至少 12 个字符。</p>
        <div class="actions">
          <button type="submit" :disabled="state.busy">{{ registering ? '注册' : '登录' }}</button>
          <button type="button" class="secondary" :disabled="state.busy" @click="changeAuthMode">
            {{ registering ? '返回登录' : '注册新账号' }}
          </button>
        </div>
      </form>
      <button v-if="state.problem" type="button" class="secondary refresh" :disabled="state.busy" @click="practice.restore">
        重新检查登录状态
      </button>
    </section>
    <AdminQuestions v-else-if="state.actor.role === 'ADMIN'" :key="state.actor.userId" :owner-id="state.actor.userId" />
    <template v-else>
    <nav class="actions practice-navigation" aria-label="学习者页面">
      <button type="button" class="secondary" :aria-pressed="!showRecords" @click="showRecords = false">练习</button>
      <button type="button" class="secondary" :aria-pressed="showRecords" @click="showRecords = true">学习记录</button>
    </nav>
    <LearningRecords v-if="showRecords" :key="state.actor.userId" :owner-id="state.actor.userId" />
    <section v-else class="card" aria-labelledby="practice-heading">
      <div class="practice-header">
        <h2 id="practice-heading" ref="stageHeading" tabindex="-1">
          {{ state.session ? modes[state.session.mode] : '智能练习' }}
        </h2>
        <div v-if="state.session" class="progress">
          <progress :value="state.session.completedCount" :max="state.session.targetCount" aria-label="已完成题数"></progress>
          <span>{{ state.session.completedCount }} / {{ state.session.targetCount }}</span>
        </div>
      </div>
      <p v-if="state.busy" role="status" class="muted">正在处理…</p>
      <div v-if="state.hasPending && !state.busy" class="recovery">
        <p>有一项操作等待确认。请先恢复该操作。</p>
        <button type="button" @click="practice.retry">重试原操作</button>
      </div>

      <form v-if="item" @submit.prevent="submit">
        <p class="muted">{{ types[item.question.type] }} · {{ difficulties[item.question.difficulty] }}</p>
        <fieldset :disabled="commandDisabled">
          <legend>第 {{ item.sequenceNo }} 题 · {{ item.question.stem }}</legend>
          <label v-for="option in item.question.options" :key="option.key" class="option">
            <input :type="item.question.type === 'MULTIPLE' ? 'checkbox' : 'radio'" name="answer"
              :checked="selection.includes(option.key)" @change="select(option.key, ($event.target as HTMLInputElement).checked)">
            <span v-if="item.question.type !== 'TRUE_FALSE'" class="option-key">{{ option.key }}</span>
            <span>{{ option.text }}</span>
          </label>
        </fieldset>
        <div class="actions">
          <button type="submit" :disabled="commandDisabled || !answer">提交答案</button>
          <button type="button" class="secondary" :disabled="commandDisabled" @click="practice.skip">跳过本题</button>
        </div>
      </form>
      <template v-else>
        <div v-if="feedback" class="feedback" aria-live="polite">
          <h3>{{ feedback.isCorrect ? '回答正确' : '回答错误' }}</h3>
          <p>你的答案 {{ feedback.selectedKeys.join('、') }}</p>
          <p>正确答案 {{ feedback.correctKeys.join('、') }}</p>
          <p class="explanation">{{ feedback.explanation }}</p>
        </div>
        <p v-if="state.session?.status === 'COMPLETED'" role="status">本次练习完成。</p>
        <p v-else-if="state.session?.status === 'FINISHED'" role="status">本次练习已结束。</p>
        <p v-else-if="state.session?.status === 'EXHAUSTED'" role="status">本次练习的可用题目已用完。</p>
        <button v-if="state.session?.status === 'ACTIVE'" type="button" :disabled="commandDisabled" @click="practice.issue">
          {{ state.session.version ? '下一题' : '获取第一题' }}
        </button>
        <form v-else @submit.prevent="start">
          <label>练习模式
            <select v-model="inputMode" :disabled="commandDisabled">
              <option v-for="(label, mode) in modes" :key="mode" :value="mode">{{ label }}</option>
            </select>
          </label>
          <template v-if="inputMode === 'SPECIAL'">
            <label>章节
              <select v-model="inputChapter" :disabled="commandDisabled || !chapters.length" required>
                <option v-for="chapter in chapters" :key="chapter.chapterId" :value="chapter.code">{{ chapter.name }}</option>
              </select>
            </label>
            <label>难度
              <select v-model="inputDifficulty" :disabled="commandDisabled">
                <option v-for="(label, value) in difficulties" :key="value" :value="value">{{ label }}</option>
              </select>
            </label>
            <p v-if="chapterError" role="status" class="muted">{{ chapterError }}</p>
          </template>
          <label>目标题数
            <input v-model.number="inputCount" type="number" required min="1" max="120" :disabled="commandDisabled">
          </label>
          <button type="submit" :disabled="commandDisabled || (inputMode === 'SPECIAL' && !inputChapter)">
            {{ inputMode === 'SMART' && inputCount === 2 ? '开始两题练习' : '开始练习' }}
          </button>
        </form>
      </template>
      <div class="actions refresh">
        <button v-if="state.session?.status === 'ACTIVE'" type="button" class="secondary"
          :disabled="commandDisabled" @click="practice.end">提前结束</button>
        <button type="button" class="secondary" :disabled="state.busy" @click="practice.restore">重新读取练习进度</button>
      </div>
    </section>
    </template>
  </main>
</template>

<style>
:root {
  font-family: "Segoe UI", "Microsoft YaHei", system-ui, sans-serif;
  color: #193534;
  background: #edf3f0;
  line-height: 1.6;
}
* { box-sizing: border-box; }
body { margin: 0; }
.topbar { background: #173c3a; color: #fff; }
.header-content { max-width: 52rem; margin: auto; padding: 0.85rem 1.25rem; }
.header-content, .account, .actions, .practice-header, .progress { display: flex; align-items: center; gap: 0.8rem; flex-wrap: wrap; }
.header-content, .practice-header { justify-content: space-between; }
.account { overflow-wrap: anywhere; }
main { max-width: 52rem; margin: clamp(1rem, 5vw, 3.25rem) auto; padding: 0 1rem 2rem; }
.card { padding: clamp(1rem, 4vw, 2rem); border: 1px solid #bacdc5; border-top: 0.3rem solid #27786c; background: #fff; }
h1 { margin: 0; font-size: 1.25rem; }
h2 { margin: 0; font-size: clamp(1.4rem, 4vw, 2rem); line-height: 1.3; }
h3 { margin: 0; font-size: 1.12rem; }
form > label { display: grid; gap: 0.3rem; margin: 1rem 0; max-width: 26rem; }
input:not([type="checkbox"], [type="radio"]), select { width: 100%; min-height: 2.75rem; border: 1px solid #779790; padding: 0.35rem 0.65rem; font: inherit; }
.practice-navigation { margin-bottom: 1rem; }
button { min-height: 2.75rem; padding: 0.45rem 1rem; border: 1px solid #175c52; border-radius: 0.25rem; color: #fff; background: #175c52; font: inherit; cursor: pointer; }
button:disabled { opacity: 0.64; cursor: default; }
button.secondary { background: transparent; color: inherit; border-color: currentColor; }
:focus-visible { outline: 3px solid #b65021; outline-offset: 3px; }
.progress { font-variant-numeric: tabular-nums; }
progress { width: min(7rem, 30vw); accent-color: #175c52; }
.muted { color: #4a6560; }
fieldset { min-width: 0; border: 0; padding: 0; margin: 0 0 1rem; }
legend { padding: 0; font-size: 1.12rem; font-weight: 650; white-space: pre-wrap; overflow-wrap: anywhere; }
.option { display: flex; align-items: center; gap: 0.7rem; padding: 0.65rem; min-height: 2.75rem; margin-top: 0.55rem; border: 1px solid #bacdc5; cursor: pointer; overflow-wrap: anywhere; }
.option:has(input:checked) { border-color: #175c52; background: #e4f1eb; }
.option input { flex-shrink: 0; accent-color: #175c52; }
.option-key { font-family: Consolas, monospace; }
.refresh { display: block; margin-top: 1rem; }
.feedback, .recovery, .error, .notice { padding: 0.75rem 1rem; margin: 0.8rem 0; border-inline-start: 3px solid #27786c; background: #edf3f0; }
.feedback p, .recovery p { margin: 0.25rem 0 0.55rem; }
.explanation { white-space: pre-wrap; }
.error { color: #7c3023; border-color: #a74936; background: #fff2ed; }
</style>
