import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { pathToFileURL } from 'node:url'
import { runCorrectionJourney } from './g5-correction-journey.mjs'

const [playwrightPath, browserPath] = process.argv.slice(2)
const { chromium } = await import(pathToFileURL(playwrightPath).href)
const origin = 'https://quiz-learner-offline.invalid'
const actor = { userId: '7', accountCode: 'offline_student', role: 'LEARNER' }
const chapter = { chapterId: '2', code: 'DS02', name: '线性表' }
const date = '2026-11-30T01:15:00Z'
const stem = '离线专项模拟题'
const question = { questionId: '520', revision: 2, type: 'SINGLE', stem, chapterCode: 'DS02',
  difficulty: 'HARD', options: [{ key: 'A', text: '测试选项甲' }, { key: 'B', text: '测试选项乙' }] }
const skipQuestion = { ...question, questionId: '521', stem: '离线专项跳过题' }
const emptyChapter = { chapterId: '1', code: 'DS01', name: '绪论与复杂度' }
const body = (data) => ({ data, requestId: 'offline-learner-receipt' })
const root = '/api/v1/practice/sessions'
const commands = []
const failures = []
let session = null
const history = []
let mistake = null
let sessionId = 10
let itemId = 299
let attemptId = 599
let issuedCount = 0
let smartIssuedCount = 0
let smartAnswerApplied = 0
let smartAnswerPath
let exposeAnswerReceipt
const answerReceipt = new Promise((resolve) => { exposeAnswerReceipt = resolve })

const browser = await chromium.launch({ executablePath: browserPath, headless: true, args: ['--no-proxy-server'] })
console.log('Browser version ' + browser.version())
try {
  const page = await browser.newPage({ viewport: { width: 375, height: 790 }, serviceWorkers: 'block' })
  page.setDefaultTimeout(8_000)
  page.on('pageerror', (error) => failures.push(error.message))
  await page.route('**/*', async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.origin !== origin) return route.abort()
    const { pathname: path } = url
    if (!path.startsWith('/api/')) {
      const asset = path === '/' ? 'index.html' : path.slice(1)
      if (!/^(index\.html|assets\/[A-Za-z0-9_.-]+\.(js|css))$/.test(asset)) return route.fulfill({ status: 404 })
      const content = await readFile(new URL('../dist/' + asset, import.meta.url))
      return route.fulfill({ body: content, contentType: asset.endsWith('.js')
        ? 'text/javascript' : asset.endsWith('.css') ? 'text/css' : 'text/html; charset=utf-8' })
    }
    const respond = (data, status = 200) => route.fulfill({ status, json: body(data) })
    const isGet = request.method() === 'GET'
    if (isGet && path === '/api/v1/users/me') return respond(actor)
    if (isGet && path === '/api/v1/chapters') return respond([emptyChapter, chapter])
    if (isGet && path === '/api/v1/auth/csrf') return respond({ token: 'offline-token', headerName: 'X-CSRF-TOKEN' })
    if (isGet && path === root + '/active') return respond(session?.status === 'ACTIVE' ? session : null)
    if (isGet && path === root + '/' + session?.sessionId) return respond(session)
    if (isGet && path === '/api/v1/learning/history') {
      return respond({ page: 1, pageSize: 20, total: history.length, items: history })
    }
    if (isGet && path === '/api/v1/learning/mistakes') {
      return respond({ items: mistake ? [mistake] : [], page: 1, pageSize: 20, total: mistake ? 1 : 0 })
    }
    if (isGet && path === '/api/v1/learning/chapter-stats') {
      const answered = history.filter((entry) => entry.itemStatus === 'ANSWERED')
      const correct = answered.filter((entry) => entry.feedback.isCorrect).length
      return respond([
        { chapterId: '1', effectiveAttempts: 0, correctAttempts: 0, issuedCount: 0,
          smartIssuedCount: 0, skippedCount: 0, rawAccuracy: null },
        { chapterId: '2', effectiveAttempts: answered.length, correctAttempts: correct, issuedCount,
          smartIssuedCount, skippedCount: history.filter((entry) => entry.itemStatus === 'SKIPPED').length,
          rawAccuracy: answered.length === 0 ? null : correct / answered.length },
      ])
    }
    if (request.method() === 'POST' && path.startsWith(root)) {
      const payload = request.postDataJSON()
      const headers = request.headers()
      assert.equal(headers['x-csrf-token'], 'offline-token')
      assert.match(headers['idempotency-key'], /^[a-f0-9-]{36}$/)
      commands.push({ path, payload, key: headers['idempotency-key'], rawBody: request.postData() })
      if (path === root) {
        session = { sessionId: String(++sessionId), mode: payload.mode, status: 'ACTIVE', targetCount: payload.targetCount,
          completedCount: 0, version: 0, startedAt: date, endedAt: null, pendingItem: null, lastFeedback: null }
        return respond(session, 201)
      }
      if (path === root + '/' + session.sessionId + '/items') {
        if (session.mode === 'SMART' && session.completedCount === 1) {
          session = { ...session, status: 'EXHAUSTED', version: 3, endedAt: date }
          return respond({ kind: 'EXHAUSTED', session: { ...session, lastFeedback: null } })
        }
        const nextQuestion = session.mode === 'WRONG' ? mistake?.question
          : session.mode === 'SPECIAL' && session.completedCount === 1 ? skipQuestion : question
        assert.ok(nextQuestion)
        const pendingItem = { itemId: String(++itemId), sessionId: session.sessionId,
          sequenceNo: session.completedCount + 1, issuedAt: date, status: 'ISSUED', question: nextQuestion }
        session = { ...session, version: session.version + 1, pendingItem }
        issuedCount += 1
        if (session.mode === 'SMART') smartIssuedCount += 1
        return respond({ kind: 'ITEM', item: pendingItem })
      }
      if (path === smartAnswerPath && smartAnswerApplied > 0) return respond(session.lastFeedback)
      const pending = session.pendingItem
      const itemPath = root + '/' + session.sessionId + '/items/' + pending?.itemId
      function recordItem(itemStatus, feedback) {
        const { itemId, sessionId, issuedAt, question } = pending
        history.unshift({ itemId, sessionId, mode: session.mode, itemStatus, issuedAt, question, feedback })
      }
      if (pending && path === itemPath + '/skip') {
        recordItem('SKIPPED', null)
        session = { ...session, version: session.version + 1, pendingItem: null }
        return respond({ ...session, lastFeedback: null })
      }
      if (pending && path === itemPath + '/answers') {
        const completedCount = session.completedCount + 1
        const status = session.targetCount === completedCount ? 'COMPLETED' : 'ACTIVE'
        const isCorrect = payload.selectedKeys[0] === 'A'
        const lastFeedback = { itemId: pending.itemId, attemptId: String(++attemptId),
          selectedKeys: payload.selectedKeys, isCorrect, correctKeys: ['A'],
          explanation: '仅用于已答反馈测试。', submittedAt: date,
          progress: { sessionId: session.sessionId, status, targetCount: session.targetCount, completedCount } }
        if (session.mode === 'SMART') await answerReceipt
        session = { ...session, version: session.version + 1, status, completedCount, pendingItem: null,
          endedAt: status === 'COMPLETED' ? date : null, lastFeedback }
        recordItem('ANSWERED', lastFeedback)
        if (!isCorrect) mistake = { itemId: pending.itemId, question: pending.question, feedback: lastFeedback }
        else if (mistake?.question.questionId === pending.question.questionId) mistake = null
        if (session.mode === 'SMART') {
          smartAnswerApplied += 1
          smartAnswerPath = path
          return route.fulfill({ status: 503, json: {
            error: { code: 'COMMAND_OUTCOME_UNKNOWN', message: 'Recover using the same key and request' }, requestId: 'offline-unknown-answer',
          } })
        }
        return respond(lastFeedback)
      }
      if (path === root + '/' + session.sessionId + '/end') {
        session = { ...session, status: 'FINISHED', pendingItem: null, endedAt: date, version: session.version + 1 }
        return respond({ ...session, lastFeedback: null })
      }
    }
    failures.push(request.method() + ' ' + path)
    return route.fulfill({ status: 501, json: { error: { code: 'UNEXPECTED_OFFLINE_REQUEST' } } })
  })
  await page.goto(origin, { waitUntil: 'domcontentloaded' })
  await runCorrectionJourney(page, { chapterCode: chapter.code, chapterName: chapter.name, difficulty: 'HARD',
    wrongOption: /测试选项乙/, correctOption: /测试选项甲/ })
  await page.getByRole('cell', { name: '无作答' }).waitFor()
  await page.setViewportSize({ width: 370, height: 790 })
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
  assert.deepEqual(commands.map(({ payload }) => payload), [
    { mode: 'SPECIAL', scope: { chapterCode: 'DS02', difficulty: 'HARD' }, targetCount: 2 },
    {}, { selectedKeys: ['B'] }, {}, {}, {}, { mode: 'WRONG', scope: {}, targetCount: 1 }, {}, { selectedKeys: ['A'] },
  ])
  assert.deepEqual(failures, [])
  console.log('P08 offline PASS: SPECIAL wrong answer, read-only feedback reload, skip, end; WRONG exact pending reload and correction; history and chapter counts')

  const option = page.getByRole('radio', { name: /测试选项甲/ })
  const submit = page.getByRole('button', { name: '提交答案' })
  await page.setViewportSize({ width: 375, height: 790 })
  await page.getByRole('button', { name: '练习', exact: true }).click()
  await page.getByLabel('练习模式').selectOption('SMART')
  await page.getByLabel('目标题数').fill('2')
  await page.getByRole('button', { name: '开始两题练习' }).click()
  await page.getByRole('button', { name: '获取第一题' }).click()
  await option.waitFor()
  const pendingPath = root + '/' + session.sessionId + '/items/' + session.pendingItem.itemId + '/answers'
  const answerPosts = () => commands.filter(({ path }) => path === pendingPath)

  await page.getByText(stem, { exact: false }).waitFor()
  const postsBeforePendingReload = commands.length
  await page.reload()
  await page.getByText(stem, { exact: false }).waitFor()
  assert.equal(commands.length, postsBeforePendingReload)
  assert.equal(await page.getByText('正确答案', { exact: false }).count(), 0)
  assert.equal(await page.getByText('仅用于已答反馈测试。').count(), 0)
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)

  await option.focus()
  await page.keyboard.press('Space')
  await page.keyboard.press('Tab')
  assert.equal(await submit.evaluate((button) => button === document.activeElement), true)
  const firstPost = page.waitForRequest((request) => new URL(request.url()).pathname === pendingPath)
  await page.keyboard.press('Enter')
  await firstPost
  await page.getByRole('status').filter({ hasText: '正在处理' }).waitFor()
  assert.equal(await submit.isDisabled(), true)
  assert.equal(await page.getByRole('button', { name: '跳过本题' }).isDisabled(), true)
  await page.keyboard.press('Enter')
  assert.equal(await page.getByText('正确答案', { exact: false }).count(), 0)

  exposeAnswerReceipt()
  const retry = page.getByRole('button', { name: '重试原操作' })
  await retry.waitFor()
  assert.equal(answerPosts().length, 1)
  assert.match(await page.getByRole('alert').innerText(), /操作结果暂未确认.*offline-unknown-answer/)
  assert.equal(await submit.isDisabled(), true)

  const postsBeforeUnknownReload = commands.length
  await page.reload()
  await retry.waitFor()
  await page.getByRole('heading', { name: '回答正确' }).waitFor()
  const issueNext = page.getByRole('button', { name: '下一题', exact: true })
  assert.equal(await issueNext.isDisabled(), true)
  assert.equal(commands.length, postsBeforeUnknownReload)
  assert.equal(answerPosts().length, 1)

  await retry.focus()
  const replayResponse = page.waitForResponse((response) => new URL(response.url()).pathname === pendingPath
    && response.request().method() === 'POST' && response.status() === 200)
  await page.keyboard.press('Enter')
  await replayResponse
  await page.waitForFunction(() => Array.from(document.querySelectorAll('button'))
    .some((button) => button.textContent.trim() === '下一题' && !button.disabled))
  await retry.waitFor({ state: 'detached' })
  const [firstAnswer, repeatedAnswer] = answerPosts()
  assert.equal(answerPosts().length, 2)
  assert.equal(repeatedAnswer.key, firstAnswer.key)
  assert.equal(repeatedAnswer.rawBody, firstAnswer.rawBody)
  assert.deepEqual(firstAnswer.payload, { selectedKeys: ['A'] })
  assert.equal(smartAnswerApplied, 1)
  assert.equal(await page.getByRole('progressbar', { name: '已完成题数' }).getAttribute('value'), '1')

  await issueNext.click()
  await page.getByRole('status').filter({ hasText: '本次练习的可用题目已用完。' }).waitFor()
  assert.equal(await page.getByRole('button', { name: '提前结束' }).count(), 0)
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
  assert.deepEqual(failures, [])
  console.log('G5 SMART offline PASS: 375px read-only reload, Tab/Enter, withheld answers, loading and duplicate suppression, 503 recovery, same-key/body replay, single progress update, and exhaustion')
} finally {
  exposeAnswerReceipt()
  await browser.close()
}
