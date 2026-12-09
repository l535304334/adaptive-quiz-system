// Run only against the independently verified M1 course instance.
import { randomBytes } from 'node:crypto'
import { open, readFile } from 'node:fs/promises'
import { isAbsolute } from 'node:path'
import { pathToFileURL } from 'node:url'
import { isDeepStrictEqual } from 'node:util'

const frontend = 'http://127.0.0.1:5173'
const backend = 'http://127.0.0.1:8080'
const jdbcUrl = 'jdbc:mysql://127.0.0.1:3307/quiz_course_m1'
const api = '/api/v1'
const sessions = api + '/practice/sessions'
const csrfPath = api + '/auth/csrf'
const identityPath = api + '/users/me'
const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i
const id = /^[1-9]\d*$/
const sessionKeys = [
  'completedCount', 'endedAt', 'lastFeedback', 'mode', 'pendingItem', 'sessionId',
  'startedAt', 'status', 'targetCount', 'version',
]
const feedbackKeys = [
  'attemptId', 'correctKeys', 'explanation', 'isCorrect', 'itemId', 'progress', 'selectedKeys', 'submittedAt',
]
const report = { schemaVersion: 1, mode: 'course-m1', status: 'FAIL', learners: [], proxyChecks: [], isolation: [] }
let stage = 'arguments'

class AcceptanceFailure extends Error {}

function check(condition, message) {
  if (!condition) throw new AcceptanceFailure(message)
}

function keys(value, expected) {
  return value !== null && typeof value === 'object' && isDeepStrictEqual(Object.keys(value).sort(), expected)
}

function isId(value) {
  return typeof value === 'string' && id.test(value)
}

function isDate(value) {
  return typeof value === 'string' && Number.isFinite(Date.parse(value))
}

function localPath(value) {
  return typeof value === 'string' && isAbsolute(value) && !/^[\\/]{2}/.test(value)
}

function responseFor(page, path, method = 'GET') {
  return page.waitForResponse(response => response.url() === frontend + path && response.request().method() === method)
}

function clickFor(page, path, button) {
  return Promise.all([responseFor(page, path, 'POST'), page.getByRole('button', { name: button, exact: true }).click()])
    .then(([response]) => response)
}

async function readResponse(response, path, method, expectedStatus, audit) {
  const receipt = { method, path, status: response.status() }
  audit.push(receipt)
  const body = await response.json().catch(() => null)
  if (typeof body?.requestId === 'string' && uuid.test(body.requestId)) receipt.requestId = body.requestId
  if (typeof body?.error?.code === 'string' && /^[A-Z][A-Z0-9_]{2,63}$/.test(body.error.code)) {
    receipt.errorCode = body.error.code
  }
  check(receipt.status === expectedStatus, 'unexpected HTTP status')
  check(receipt.requestId, 'missing or invalid request ID')
  if (path.startsWith(sessions) && expectedStatus < 400) {
    check(response.headers()['cache-control'] === 'no-store', 'missing no-store for practice response')
  }
  if (expectedStatus >= 400) return receipt.errorCode
  check(keys(body, ['data', 'requestId']), 'response envelope differs from the public contract')
  return body.data
}

function protectedActor(value, accountCode) {
  check(keys(value, ['accountCode', 'role', 'userId']) && value.accountCode === accountCode
    && value.role === 'LEARNER' && isId(value.userId), 'invalid learner identity')
  return value.userId
}

function checkItem(item, question, sessionId, sequenceNo) {
  check(keys(item, ['issuedAt', 'itemId', 'question', 'sequenceNo', 'sessionId', 'status']),
    'issued item differs from the public contract')
  check(isId(item.itemId) && item.sessionId === sessionId && item.sequenceNo === sequenceNo
    && item.status === 'ISSUED' && isDate(item.issuedAt), 'invalid issued item')
  const visible = item.question
  check(keys(visible, ['chapterCode', 'difficulty', 'options', 'questionId', 'revision', 'stem', 'type']),
    'issued question differs from the public contract')
  check(isId(visible.questionId) && visible.revision === question.revision && visible.type === question.type
    && visible.chapterCode === question.chapterCode && visible.difficulty === question.difficulty
    && visible.stem === question.stem && isDeepStrictEqual(visible.options, question.options),
  'issued public question or its options differ from the reviewed seed')
}

function checkSession(session, sessionId, completedCount, version, pendingItem, lastFeedback) {
  check(keys(session, sessionKeys), 'session differs from the public contract')
  const status = completedCount === 2 ? 'COMPLETED' : 'ACTIVE'
  check(session.sessionId === sessionId && session.mode === 'SMART' && session.targetCount === 2
    && session.status === status && session.version === version && session.completedCount === completedCount
    && isDate(session.startedAt) && (status === 'COMPLETED' ? isDate(session.endedAt) : session.endedAt === null)
    && isDeepStrictEqual(session.pendingItem, pendingItem) && isDeepStrictEqual(session.lastFeedback, lastFeedback),
  'session progress, pending item or feedback differs from the expected state')
}

function checkFeedback(feedback, question, item, completedCount, isCorrect) {
  check(keys(feedback, feedbackKeys), 'feedback differs from the public contract')
  const correct = Array.isArray(question.answer) ? question.answer : [String(question.answer)]
  check(feedback.itemId === item.itemId && isId(feedback.attemptId) && isDate(feedback.submittedAt)
    && feedback.isCorrect === isCorrect && feedback.explanation === question.explanation
    && isDeepStrictEqual(feedback.correctKeys, correct)
    && isDeepStrictEqual(feedback.selectedKeys, isCorrect ? ['false'] : ['A'])
    && isDeepStrictEqual(feedback.progress, {
      sessionId: item.sessionId, status: isCorrect ? 'COMPLETED' : 'ACTIVE', targetCount: 2, completedCount,
    }), 'answer feedback differs from the expected grading and progress')
}

function checkModel(value, correct) {
  check(keys(value, ['a00', 'b', 'effectiveUpdates', 'version']) && value.version === 1
    && value.effectiveUpdates === 1 && value.a00 === 2 && Array.isArray(value.b)
    && value.b.length === 7 && value.b.every(Number.isFinite)
    && (correct ? value.b[0] > 0 : value.b.every(coefficient => coefficient === 0)),
  'unexpected LinUCB model update')
  return { version: value.version, effectiveUpdates: value.effectiveUpdates, a00: value.a00,
    bZero: value.b.every(coefficient => coefficient === 0) }
}

async function observePhase(observe, learner, phase, item, question, feedback, expected) {
  stage = phase
  const snapshot = await observe({ learnerId: learner.learnerId, sessionId: item.sessionId, itemId: item.itemId, phase })
  check(snapshot && snapshot.attempts === expected.completedCount && snapshot.submitCommands === expected.completedCount
    && snapshot.items === item.sequenceNo && snapshot.sessionVersion === expected.version
    && snapshot.completedCount === expected.completedCount
    && snapshot.sessionStatus === (expected.completedCount === 2 ? 'COMPLETED' : 'ACTIVE'),
  'unexpected database counts or session state')
  const decision = { questionCode: question.code, chapterCode: question.chapterCode,
    status: feedback ? 'ANSWERED' : 'ISSUED', policyVersion: 'linucb-v1',
    issuedModelVersion: 0, chosenChapter: question.chapterCode }
  for (const [key, value] of Object.entries(decision)) {
    check(snapshot.item?.[key] === value, 'database item or private decision differs from the expected state')
  }
  const attempt = feedback ? {
    attemptId: feedback.attemptId, isCorrect: feedback.isCorrect, modelVersionBefore: 0, modelVersionAfter: 1,
  } : null
  check(isDeepStrictEqual(snapshot.attempt, attempt), 'unexpected database attempt or model version transition')
  check(keys(snapshot.models, ['DS01', 'DS02']), 'missing database model observations')
  if (expected.completedCount === 0) check(snapshot.models.DS01 === null, 'fresh learner already has a DS01 model')
  if (expected.completedCount < 2) check(snapshot.models.DS02 === null, 'fresh learner already has a DS02 model')
  const models = {
    DS01: expected.completedCount > 0 ? checkModel(snapshot.models.DS01, false) : null,
    DS02: expected.completedCount === 2 ? checkModel(snapshot.models.DS02, true) : null,
  }
  learner.observations.push({
    phase, itemId: item.itemId, item: decision, attempt, models,
    attempts: snapshot.attempts, items: snapshot.items, submitCommands: snapshot.submitCommands,
    completedCount: snapshot.completedCount, sessionVersion: snapshot.sessionVersion, sessionStatus: snapshot.sessionStatus,
  })
  return snapshot
}

async function checkPending(page, item, question) {
  await page.getByRole('group', { name: '第 ' + item.sequenceNo + ' 题 · ' + question.stem, exact: true }).waitFor()
  await page.locator('fieldset:enabled').waitFor()
  check(await page.locator('.feedback').count() === 0 && await page.getByText(question.explanation, { exact: true }).count() === 0,
    'answer or explanation appeared on the pending question page')
}

async function issue(page, learner, button, question, sequenceNo, previousFeedback) {
  const path = sessions + '/' + learner.sessionId + '/items'
  await page.getByRole('button', { name: button, exact: true }).waitFor()
  const activeResponse = responseFor(page, sessions + '/active').catch(() => null)
  const issuedResponse = await clickFor(page, path, button)
  const issued = await readResponse(issuedResponse, path, 'POST', 200, learner.requests)
  check(keys(issued, ['item', 'kind']) && issued.kind === 'ITEM', 'invalid issue envelope')
  checkItem(issued.item, question, learner.sessionId, sequenceNo)
  const active = await activeResponse
  check(active, 'missing active-session response after issue')
  const recovered = await readResponse(active, sessions + '/active', 'GET', 200, learner.requests)
  checkSession(recovered, learner.sessionId, sequenceNo - 1, sequenceNo * 2 - 1, issued.item, previousFeedback)
  await checkPending(page, issued.item, question)
  return issued.item
}

async function getCsrf(context, audit) {
  const csrf = await readResponse(await context.request.get(frontend + csrfPath, { maxRedirects: 0 }),
    csrfPath, 'GET', 200, audit)
  check(keys(csrf, ['headerName', 'parameterName', 'token']) && csrf.headerName === 'X-CSRF-TOKEN'
    && csrf.parameterName === '_csrf' && typeof csrf.token === 'string' && csrf.token.length > 0,
  'invalid CSRF response')
  return csrf
}

async function submit(page, learner, item, question, key, correct) {
  const option = question.options.find(candidate => candidate.key === key)
  const label = question.type === 'TRUE_FALSE' ? option.text : key + ' ' + option.text
  await page.getByRole('radio', { name: label, exact: true }).check()
  const path = sessions + '/' + item.sessionId + '/items/' + item.itemId + '/answers'
  const response = await clickFor(page, path, '提交答案')
  const feedback = await readResponse(response, path, 'POST', 200, learner.requests)
  const request = response.request()
  const idemKey = await request.headerValue('idempotency-key')
  const body = request.postData()
  check(typeof idemKey === 'string' && uuid.test(idemKey), 'missing submit idempotency key')
  check(body === JSON.stringify(correct ? { answer: false } : { selectedKeys: ['A'] }), 'unexpected submit payload')
  checkFeedback(feedback, question, item, item.sequenceNo, correct)
  await page.getByRole('heading', { name: correct ? '回答正确' : '回答错误', exact: true }).waitFor()
  await page.getByText(question.explanation, { exact: true }).waitFor()
  return { path, idemKey, body, feedback }
}

async function guardedContext(browser) {
  const context = await browser.newContext({ viewport: { width: 375, height: 780 }, serviceWorkers: 'block' })
  await context.route('**/*', async route => {
    const url = new URL(route.request().url())
    if (url.origin !== frontend) {
      await route.abort()
      return
    }
    if (!url.pathname.startsWith(api + '/') && !route.request().isNavigationRequest()) {
      await route.continue()
      return
    }
    // Fetch exactly one upstream hop to keep browser authentication traffic on the approved proxy.
    try {
      const response = await route.fetch({ maxRedirects: 0, timeout: 24000 })
      try {
        if (response.status() >= 300 && response.status() < 400) {
          await route.fulfill({ status: 502 })
        } else {
          await route.fulfill({ response })
        }
      } finally {
        await response.dispose()
      }
    } catch {
      await route.fulfill({ status: 502 }).catch(() => route.abort().catch(() => {}))
    }
  })
  return context
}

async function rehearse(browser, alias, questions, observe) {
  const learner = { alias, requests: [], observations: [] }
  report.learners.push(learner)
  stage = 'open'
  const context = await guardedContext(browser)
  const page = await context.newPage()
  page.setDefaultTimeout(35000)
  let browserErrors = 0
  page.on('pageerror', () => browserErrors++)
  const accountCode = 'm1_' + randomBytes(12).toString('hex')
  const password = randomBytes(24).toString('base64url')
  const navigation = await page.goto(frontend)
  check(navigation?.ok() && new URL(page.url()).origin === frontend, 'could not load the approved frontend')

  stage = 'register'
  await page.getByRole('button', { name: '注册新账号', exact: true }).click()
  await page.getByLabel('账号', { exact: true }).fill(accountCode)
  await page.getByLabel('密码', { exact: true }).fill(password)
  const register = api + '/auth/register'
  learner.learnerId = protectedActor(
    await readResponse(await clickFor(page, register, '注册'), register, 'POST', 201, learner.requests), accountCode)
  await page.getByText('注册成功，请登录。', { exact: true }).waitFor()

  stage = 'login'
  await page.getByLabel('密码', { exact: true }).fill(password)
  const login = api + '/auth/login'
  const actor = await readResponse(await clickFor(page, login, '登录'), login, 'POST', 200, learner.requests)
  check(protectedActor(actor, accountCode) === learner.learnerId, 'login selected the wrong learner')
  const who = await readResponse(await context.request.get(frontend + identityPath, { maxRedirects: 0 }),
    identityPath, 'GET', 200, learner.requests)
  check(isDeepStrictEqual(who, actor), 'login did not create a separate learner session')

  stage = 'start'
  const startedResponse = await clickFor(page, sessions, '开始两题练习')
  const started = await readResponse(startedResponse, sessions, 'POST', 201, learner.requests)
  check(startedResponse.request().postData() === JSON.stringify({ mode: 'SMART', scope: {}, targetCount: 2 }),
    'practice start used an unexpected payload')
  check(isId(started?.sessionId), 'invalid practice session ID')
  learner.sessionId = started.sessionId
  checkSession(started, learner.sessionId, 0, 0, null, null)

  stage = 'first-issue'
  const first = await issue(page, learner, '获取第一题', questions[0], 1, null)

  stage = 'refresh-pending'
  const [activeResponse, refreshed] = await Promise.all([responseFor(page, sessions + '/active'), page.reload()])
  check(refreshed?.ok() && new URL(page.url()).origin === frontend, 'could not reload the approved frontend')
  const recovered = await readResponse(activeResponse, sessions + '/active', 'GET', 200, learner.requests)
  checkSession(recovered, learner.sessionId, 0, 1, first, null)
  await checkPending(page, first, questions[0])
  learner.refreshPreservedItem = true
  await observePhase(observe, learner, 'before-first-submit', first, questions[0], null, { completedCount: 0, version: 1 })

  stage = 'first-submit'
  const wrong = await submit(page, learner, first, questions[0], 'A', false)
  const committed = await observePhase(observe, learner, 'after-first-submit', first, questions[0], wrong.feedback,
    { completedCount: 1, version: 2 })

  stage = 'first-replay'
  const csrf = await getCsrf(context, learner.requests)
  const replay = await context.request.post(frontend + wrong.path, {
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token, 'Idempotency-Key': wrong.idemKey },
    data: wrong.body,
    maxRedirects: 0,
  })
  const replayed = await readResponse(replay, wrong.path, 'POST', 200, learner.requests)
  check(isDeepStrictEqual(replayed, wrong.feedback), 'replay changed the original feedback')
  const afterReplay = await observePhase(observe, learner, 'after-first-replay', first, questions[0], replayed,
    { completedCount: 1, version: 2 })
  check(isDeepStrictEqual(afterReplay, committed), 'replay changed the database snapshot')
  learner.sameKeyReplay = true

  stage = 'second-issue'
  const second = await issue(page, learner, '下一题', questions[1], 2, wrong.feedback)
  check(second.question.questionId !== first.question.questionId && second.itemId !== first.itemId,
    'second issue reused the first question or item')
  await observePhase(observe, learner, 'before-second-submit', second, questions[1], null, { completedCount: 1, version: 3 })

  stage = 'second-submit'
  const correct = await submit(page, learner, second, questions[1], 'false', true)
  await page.getByText('本次练习完成。', { exact: true }).waitFor()
  await page.getByText('2 / 2', { exact: true }).waitFor()
  await page.locator('button:enabled').filter({ hasText: '开始两题练习' }).waitFor()
  await observePhase(observe, learner, 'after-second-submit', second, questions[1], correct.feedback,
    { completedCount: 2, version: 4 })

  stage = 'refresh-completed'
  const sessionPath = sessions + '/' + learner.sessionId
  const [finalResponse, reloaded] = await Promise.all([responseFor(page, sessionPath), page.reload()])
  check(reloaded?.ok() && new URL(page.url()).origin === frontend, 'could not reload the approved frontend')
  const final = await readResponse(finalResponse, sessionPath, 'GET', 200, learner.requests)
  checkSession(final, learner.sessionId, 2, 4, null, correct.feedback)
  await page.getByText('本次练习完成。', { exact: true }).waitFor()
  check(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'mobile layout overflows')
  check(browserErrors === 0, 'browser reported an uncaught page error')
  learner.final = { status: final.status, targetCount: final.targetCount, completedCount: final.completedCount,
    sessionVersion: final.version, viewportWidth: 375 }
  return context
}

async function run(playwrightPath, edgePath, preflightPath, observerPath) {
  stage = 'preflight'
  const preflight = JSON.parse((await readFile(preflightPath, 'utf8')).replace(/^\uFEFF/, ''))
  check(preflight && preflight.status === 'verified' && preflight.mode === 'course-m1' && preflight.jdbcUrl === jdbcUrl
    && preflight.frontendOrigin === frontend && preflight.backendOrigin === backend
    && typeof preflight.serverUuid === 'string' && uuid.test(preflight.serverUuid), 'course preflight evidence is invalid')
  report.course = { frontend, backend, jdbcUrl, serverUuid: preflight.serverUuid }
  const seed = JSON.parse(await readFile(new URL('../../db/seeds/demo-v1.json', import.meta.url), 'utf8'))
  const questions = ['DEMO_DS01_01', 'DEMO_DS02_01'].map(code => seed.questions.find(question => question.code === code))
  check(questions.every(Boolean), 'missing the two expected reviewed question codes')

  stage = 'tools'
  delete process.env.DEBUG
  delete process.env.PWDEBUG
  const { chromium } = await import(pathToFileURL(playwrightPath).href)
  const { observe, verifyCourse } = await import(pathToFileURL(observerPath).href)
  check(typeof observe === 'function' && typeof verifyCourse === 'function', 'missing course observer or preflight verification')
  await verifyCourse(preflightPath)
  const browser = await chromium.launch({ executablePath: edgePath, headless: true, args: ['--no-proxy-server'] })
  try {
    stage = 'proxy-health'
    const probe = await browser.newContext()
    try {
      const path = api + '/health'
      const health = await readResponse(await probe.request.get(frontend + path, { maxRedirects: 0 }),
        path, 'GET', 200, report.proxyChecks)
      check(isDeepStrictEqual(health, { status: 'UP' }), 'approved frontend proxy failed the Java health check')
      stage = 'proxy-csrf'
      await getCsrf(probe, report.proxyChecks)
    } finally {
      await probe.close()
    }

    const first = await rehearse(browser, 'learner-1', questions, observe)
    const second = await rehearse(browser, 'learner-2', questions, observe)
    stage = 'isolation'
    const [one, two] = report.learners
    check(one.learnerId !== two.learnerId && one.sessionId !== two.sessionId, 'learners share an identity or practice session')
    for (const [context, other] of [[first, two], [second, one]]) {
      const path = sessions + '/' + other.sessionId
      const code = await readResponse(await context.request.get(frontend + path, { maxRedirects: 0 }),
        path, 'GET', 404, report.isolation)
      check(code === 'RESOURCE_NOT_FOUND', 'cross-learner session lookup used an unexpected error contract')
    }
  } finally {
    await browser.close()
  }
}

let output
try {
  const [playwrightPath, edgePath, outputPath, preflightPath, observerPath] = process.argv.slice(2)
  check(process.argv.length === 7 && [playwrightPath, edgePath, outputPath, preflightPath, observerPath].every(localPath),
    'provide absolute local Playwright Core, Edge, new evidence JSON, verified preflight JSON and observer module paths')
  check(outputPath.toLowerCase().endsWith('.json'), 'evidence path must end in .json')
  stage = 'open-evidence'
  output = await open(outputPath, 'wx')
  await run(playwrightPath, edgePath, preflightPath, observerPath)
  report.status = 'PASS'
} catch (error) {
  report.failure = { stage, reason: error instanceof AcceptanceFailure ? error.message : 'unexpected operation failure' }
  process.exitCode = 1
} finally {
  try {
    await output?.writeFile(JSON.stringify(report, null, 2) + '\n')
    await output?.close()
  } catch {
    console.error('M1 evidence could not be written')
    process.exitCode = 1
  }
}
if (report.status === 'PASS' && !process.exitCode) {
  console.log('M1 course Edge PASS, two isolated learners with 2/2 and verified replay/model writes')
} else if (report.failure) {
  console.error('M1 course Edge FAIL (' + report.failure.stage + '): ' + report.failure.reason)
}
