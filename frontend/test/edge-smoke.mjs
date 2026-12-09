// Run from the development copy. Arguments are a local Playwright Core module and Edge executable.
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { once } from 'node:events'
import { pathToFileURL, fileURLToPath } from 'node:url'
import { createServer as createVite } from 'vite'

const [playwrightPath, edgePath] = process.argv.slice(2)
if (!playwrightPath || !edgePath) throw new Error('Provide local Playwright Core and Edge paths')
const { chromium } = await import(pathToFileURL(playwrightPath))
const clientRoot = fileURLToPath(new URL('../', import.meta.url))

const base = '/api/v1'
const practice = base + '/practice/sessions'
const password = 'FixtureOnly12!'
const accountCodes = ['fixture_learner', 'fixture_learner_b']
const instant = '2026-11-29T04:00:00Z'
const learners = new Map()
const fixtureErrors = []

function session(learner) {
  const { sessionId, answers, issues, pendingItem, lastFeedback } = learner
  return {
    sessionId, mode: 'SMART', status: answers === 2 ? 'COMPLETED' : 'ACTIVE',
    version: answers + issues, targetCount: 2, completedCount: answers, startedAt: instant,
    endedAt: answers === 2 ? instant : null, pendingItem, lastFeedback,
  }
}

function reply(res, data, status = 200) {
  res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
  res.end(JSON.stringify({ data, requestId: 'mock-only' }))
}

function unavailable(res, status, code) {
  res.writeHead(status, { 'Content-Type': 'application/json' })
  res.end(JSON.stringify({ error: { code }, requestId: 'mock-only' }))
}

async function handle(req, res) {
  const { url, method } = req
  const cookie = (req.headers.cookie ?? '').match(/^fixtureSession=(\w+)$/)
  const learner = cookie && learners.get(cookie[1])
  const token = learner ? 'authenticated-' + learner.actor.userId : 'anonymous-token'
  if (url === base + '/health') return reply(res, { status: 'UP' })
  if (url === base + '/auth/csrf') {
    return reply(res, { token, headerName: 'X-Fixture-CSRF' })
  }
  if (url === base + '/users/me') {
    return learner ? reply(res, learner.actor) : unavailable(res, 401, 'UNAUTHENTICATED')
  }
  if (method === 'GET') {
    if (!learner) return unavailable(res, 401, 'UNAUTHENTICATED')
    if (url === practice + '/active') return reply(res, learner.started && learner.answers < 2 ? session(learner) : null)
    return learner.started && url === practice + '/' + learner.sessionId
      ? reply(res, session(learner)) : unavailable(res, 404, 'RESOURCE_NOT_FOUND')
  }
  const chunks = []
  for await (const chunk of req) chunks.push(chunk)
  const body = Buffer.concat(chunks).toString('utf8')
  assert.equal(req.headers['x-fixture-csrf'], token)
  if (url === base + '/auth/register' || url === base + '/auth/login') {
    const credentials = JSON.parse(body)
    const index = accountCodes.indexOf(credentials.accountCode)
    assert.ok(index >= 0)
    assert.deepEqual(credentials, { accountCode: accountCodes[index], password })
    assert.equal(learner, null)
    if (url === base + '/auth/register') {
      assert.equal(learners.has(credentials.accountCode), false)
      const actor = { userId: String(7 + index), accountCode: credentials.accountCode, role: 'LEARNER' }
      learners.set(credentials.accountCode, {
        actor, sessionId: String(10 + index), started: false, pendingItem: null, lastFeedback: null,
        answers: 0, issues: 0, modelVersion: 0, replays: 0, dropFirstReply: true, commits: new Map(),
      })
      return reply(res, actor, 201)
    }
    const account = learners.get(credentials.accountCode)
    assert.ok(account)
    res.setHeader('Set-Cookie', 'fixtureSession=' + account.actor.accountCode + '; HttpOnly; SameSite=Lax; Path=/')
    return reply(res, account.actor)
  }
  if (!learner) return unavailable(res, 401, 'UNAUTHENTICATED')
  const key = req.headers['idempotency-key']
  assert.match(key, /^[A-Za-z0-9_-]{1,64}$/)
  if (learner.commits.has(key)) {
    const prior = learner.commits.get(key)
    assert.equal(url, prior.url)
    assert.equal(body, prior.body)
    learner.replays++
    return reply(res, prior.data)
  }
  if (url === practice) {
    assert.deepEqual(JSON.parse(body), { mode: 'SMART', scope: {}, targetCount: 2 })
    assert.equal(learner.started, false)
    learner.started = true
    return reply(res, session(learner), 201)
  }
  const itemPath = practice + '/' + learner.sessionId + '/items'
  if (url === itemPath) {
    assert.equal(body, '{}')
    assert.equal(learner.pendingItem, null)
    assert.ok(learner.issues < 2)
    learner.issues++
    const question = learner.issues === 1
      ? { questionId: '501', type: 'SINGLE', stem: '队列遵循哪种顺序？',
        options: [{ key: 'A', text: '先进先出' }, { key: 'B', text: '后进先出' }] }
      : { questionId: '502', type: 'TRUE_FALSE', stem: '栈遵循先进先出。',
        options: [{ key: 'true', text: '正确' }, { key: 'false', text: '错误' }] }
    learner.pendingItem = { itemId: String(Number(learner.sessionId) * 10 + learner.issues),
      sessionId: learner.sessionId, sequenceNo: learner.issues, status: 'ISSUED',
      issuedAt: instant, question: { ...question, revision: 1, chapterCode: 'DS02', difficulty: 'MEDIUM' } }
    return reply(res, { kind: 'ITEM', item: learner.pendingItem })
  }
  assert.equal(url, itemPath + '/' + learner.pendingItem?.itemId + '/answers')
  const first = learner.issues === 1
  assert.deepEqual(JSON.parse(body), first ? { selectedKeys: ['B'] } : { answer: false })
  learner.answers++
  learner.modelVersion++
  learner.lastFeedback = {
    itemId: learner.pendingItem.itemId, attemptId: String(Number(learner.sessionId) * 100 + learner.answers),
    selectedKeys: first ? ['B'] : ['false'], isCorrect: !first, correctKeys: first ? ['A'] : ['false'],
    explanation: first ? '队列从队首出队。' : '栈遵循后进先出。', submittedAt: instant,
    progress: { sessionId: learner.sessionId, status: session(learner).status, targetCount: 2, completedCount: learner.answers },
  }
  learner.pendingItem = null
  learner.commits.set(key, { url, body, data: learner.lastFeedback })
  if (learner.dropFirstReply) {
    learner.dropFirstReply = false
    return res.destroy()
  }
  reply(res, learner.lastFeedback)
}

async function data(response) {
  assert.ok(response.ok(), 'expected HTTP success')
  assert.equal(response.headers()['cache-control'], 'no-store')
  const body = await response.json()
  assert.deepEqual(Object.keys(body).sort(), ['data', 'requestId'])
  assert.equal(body.requestId, 'mock-only')
  return body.data
}

function checkPublicItem(item) {
  assert.deepEqual(Object.keys(item).sort(), ['issuedAt', 'itemId', 'question', 'sequenceNo', 'sessionId', 'status'])
  assert.deepEqual(Object.keys(item.question).sort(),
    ['chapterCode', 'difficulty', 'options', 'questionId', 'revision', 'stem', 'type'])
  for (const option of item.question.options) assert.deepEqual(Object.keys(option).sort(), ['key', 'text'])
}

function waitForPost(page, url) {
  return page.waitForRequest(request => request.method() === 'POST' && request.url() === url)
}

function waitForPostResponse(page, url) {
  return page.waitForResponse(response => response.url() === url && response.request().method() === 'POST')
}

async function issue(page, sessionUrl, button) {
  const [response] = await Promise.all([
    waitForPostResponse(page, sessionUrl + '/items'),
    page.getByRole('button', { name: button }).click(),
  ])
  const result = await data(response)
  assert.deepEqual(Object.keys(result).sort(), ['item', 'kind'])
  assert.equal(result.kind, 'ITEM')
  checkPublicItem(result.item)
  return result.item
}

const fixture = createServer((req, res) => {
  handle(req, res).catch((error) => {
    fixtureErrors.push(error)
    res.writeHead(500)
    res.end()
  })
})
fixture.listen(0, '127.0.0.1')
await once(fixture, 'listening')
process.env.QUIZ_BACKEND_PORT = String(fixture.address().port)
async function rehearse(browser, url, accountCode) {
  const page = await browser.newPage({ viewport: { width: 375, height: 780 } })
  page.setDefaultTimeout(10000)
  const browserErrors = []
  page.on('pageerror', (error) => browserErrors.push(error))
  await page.goto(url)
  assert.equal((await data(await page.request.get(url + base + '/health'))).status, 'UP')
  assert.equal((await data(await page.request.get(url + base + '/auth/csrf'))).token, 'anonymous-token')
  await page.getByRole('button', { name: '注册新账号' }).click()
  await page.getByLabel('账号', { exact: true }).fill(accountCode)
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '注册', exact: true }).click()
  await page.getByText('注册成功，请登录。').waitFor()
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.getByRole('button', { name: '开始两题练习' }).click()
  const state = learners.get(accountCode)
  const sessionUrl = url + practice + '/' + state.sessionId
  const first = await issue(page, sessionUrl, '获取第一题')
  await page.getByRole('group', { name: /队列遵循哪种顺序/ }).waitFor()
  assert.equal(await page.getByText('队列从队首出队。').count(), 0)
  const [activeResponse] = await Promise.all([
    page.waitForResponse(response => response.url() === url + practice + '/active' && response.request().method() === 'GET'),
    page.reload(),
  ])
  await page.getByRole('group', { name: /队列遵循哪种顺序/ }).waitFor()
  const recovered = await data(activeResponse)
  assert.deepEqual(Object.keys(recovered).sort(), [
    'completedCount', 'endedAt', 'lastFeedback', 'mode', 'pendingItem',
    'sessionId', 'startedAt', 'status', 'targetCount', 'version',
  ])
  assert.equal(recovered.sessionId, first.sessionId)
  assert.equal(recovered.completedCount, 0)
  assert.equal(recovered.lastFeedback, null)
  assert.deepEqual(recovered.pendingItem, first)
  assert.equal(state.issues, 1)
  const submitUrl = sessionUrl + '/items/' + first.itemId + '/answers'
  const before = state.modelVersion
  await page.getByRole('radio', { name: /后进先出/ }).check()
  const [written] = await Promise.all([
    waitForPost(page, submitUrl),
    page.getByRole('button', { name: '提交答案' }).click(),
  ])
  await page.getByRole('button', { name: '重试原操作' }).waitFor()
  assert.equal(state.answers, 1)
  assert.equal(state.modelVersion, before + 1)
  await page.reload()
  const [replayed, retryResponse] = await Promise.all([
    waitForPost(page, submitUrl),
    waitForPostResponse(page, submitUrl),
    page.getByRole('button', { name: '重试原操作' }).click(),
  ])
  const replayResult = await data(retryResponse)
  assert.equal(replayResult.isCorrect, false)
  assert.equal(replayResult.progress.completedCount, 1)
  await page.getByRole('heading', { name: '回答错误' }).waitFor()
  assert.equal(replayed.headers()['idempotency-key'], written.headers()['idempotency-key'])
  assert.equal(replayed.postData(), written.postData())
  assert.equal(state.replays, 1)
  assert.equal(state.answers, 1)
  assert.equal(state.modelVersion, before + 1)
  const second = await issue(page, sessionUrl, '下一题')
  assert.notEqual(second.question.questionId, first.question.questionId)
  await page.getByRole('radio', { name: '错误', exact: true }).check()
  await page.getByRole('button', { name: '提交答案' }).click()
  await page.getByText('本次练习完成。').waitFor()
  await page.getByText('2 / 2', { exact: true }).waitFor()
  await page.reload()
  await page.getByText('本次练习完成。').waitFor()
  const final = await data(await page.request.get(sessionUrl))
  assert.equal(final.status, 'COMPLETED')
  assert.equal(final.completedCount, 2)
  assert.equal(final.pendingItem, null)
  assert.equal(state.issues, 2)
  assert.equal(state.answers, 2)
  assert.equal(state.modelVersion, before + 2)
  assert.equal(state.replays, 1)
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
  assert.deepEqual(browserErrors, [])
  return { page, sessionUrl, userId: state.actor.userId }
}

let vite
let browser
try {
  vite = await createVite({ root: clientRoot, server: { port: 0, strictPort: true } })
  await vite.listen()
  const url = 'http://127.0.0.1:' + vite.httpServer.address().port
  browser = await chromium.launch({ executablePath: edgePath, headless: true })
  const first = await rehearse(browser, url, accountCodes[0])
  const second = await rehearse(browser, url, accountCodes[1])
  assert.notEqual(first.userId, second.userId)
  assert.notEqual(first.sessionUrl, second.sessionUrl)
  assert.equal((await first.page.request.get(second.sessionUrl)).status(), 404)
  assert.equal((await second.page.request.get(first.sessionUrl)).status(), 404)
  assert.deepEqual(fixtureErrors, [])
  console.log('P05 Edge simulation PASS: 2 isolated learners, 2/2 each, public-only issue, reload, same-key replay, no extra mock write, 375px')
} finally {
  await browser?.close()
  await vite?.close()
  fixture.closeAllConnections()
  await new Promise((resolve) => fixture.close(resolve))
}
