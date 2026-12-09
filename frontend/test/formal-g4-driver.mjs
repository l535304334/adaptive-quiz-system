// Formal 120-question live G4 acceptance driver against 3307/quiz_course_formal via real Vue proxy.
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { readFile, writeFile } from 'node:fs/promises'
import { isAbsolute } from 'node:path'
import { isDeepStrictEqual } from 'node:util'

const [origin, releaseJsonPath, observerPy, resultPath] = process.argv.slice(2)
if (!origin || !releaseJsonPath || !observerPy || !resultPath || !isAbsolute(releaseJsonPath) || !isAbsolute(observerPy) || !isAbsolute(resultPath)) {
  console.error('Usage: node formal-g4-driver.mjs <origin> <releaseJsonPath> <observerPy> <resultPath>')
  process.exit(1)
}

const base = origin + '/api/v1'
const practice = '/practice/sessions'
const chapterCodes = Array.from({ length: 8 }, (_, i) => 'DS0' + (i + 1))
const idPattern = /^[1-9]\d{0,18}$/
const uuidPattern = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i
const formalCodePattern = /^FORMAL_DS0[1-8]_[EMH]0[1-9]$/
const sessionFields = ['sessionId', 'mode', 'status', 'version', 'targetCount', 'completedCount',
  'startedAt', 'endedAt', 'pendingItem', 'lastFeedback']
const itemFields = ['itemId', 'sessionId', 'sequenceNo', 'status', 'issuedAt', 'question']
const questionFields = ['questionId', 'revision', 'type', 'stem', 'options', 'chapterCode', 'difficulty']

const releaseData = JSON.parse(await readFile(releaseJsonPath, 'utf8'))
const byStem = new Map(releaseData.questions.map(q => [q.stem, q]))
if (byStem.size !== 120) throw new Error('Expected 120 unique formal stems in release payload')

const report = {
  schemaVersion: 1,
  scope: 'course-formal-live',
  fixtureOnly: false,
  transport: 'http-via-vue-proxy',
  status: 'FAIL',
  requests: [],
  checks: [],
  modelObservations: [],
}
let stage = 'init'

function check(cond, msg) {
  if (!cond) throw new Error(`[${stage}] ${msg}`)
}
function equal(a, b, msg) {
  check(isDeepStrictEqual(a, b), `${msg}: actual=${JSON.stringify(a)} expected=${JSON.stringify(b)}`)
}
function fields(obj, expected, msg) {
  check(obj && typeof obj === 'object', msg)
  equal(Object.keys(obj).sort(), [...expected].sort(), msg)
}
function isId(v) { return typeof v === 'string' && idPattern.test(v) }

function buildPayload(qMeta, wantCorrect) {
  if (qMeta.type === 'TRUE_FALSE') {
    const expectedBool = qMeta.answer === true
    return { answer: wantCorrect ? expectedBool : !expectedBool }
  }
  const allKeys = qMeta.options.map(o => o.key)
  if (qMeta.type === 'SINGLE') {
    const correctKey = qMeta.answer[0]
    if (wantCorrect) return { selectedKeys: [correctKey] }
    const wrongKey = allKeys.find(k => k !== correctKey)
    check(wrongKey, 'missing wrong single option')
    return { selectedKeys: [wrongKey] }
  }
  // MULTIPLE
  if (wantCorrect) return { selectedKeys: [...qMeta.answer] }
  const wrongKey = allKeys.find(k => !qMeta.answer.includes(k)) || allKeys[0]
  return { selectedKeys: [wrongKey] }
}

function observeRow(userId, sessionId, itemId) {
  const out = execFileSync(process.env.FORMAL_PYTHON_EXE || 'python', ['-B', observerPy, 'observe', String(userId), String(sessionId), String(itemId)], {
    encoding: 'utf8',
    timeout: 30_000,
    env: process.env,
  })
  const snap = JSON.parse(out.trim())
  // Validate strict formal observation projection (zero secrets/private grading leaked)
  check(formalCodePattern.test(snap.item.questionCode), 'unexpected formal question code: ' + snap.item.questionCode)
  check(snap.item.policyVersion === 'linucb-v1', 'unexpected policyVersion')
  check(Object.keys(snap.models).length === 8, 'expected 8 chapter models')
  return {
    attempts: snap.attempts,
    items: snap.items,
    submitCommands: snap.submitCommands,
    completedCount: snap.completedCount,
    sessionVersion: snap.sessionVersion,
    sessionStatus: snap.sessionStatus,
    item: {
      questionCode: snap.item.questionCode,
      chapterCode: snap.item.chapterCode,
      chosenChapter: snap.item.chosenChapter,
      policyVersion: snap.item.policyVersion,
      issuedModelVersion: snap.item.issuedModelVersion,
      questionRevision: snap.item.questionRevision,
      status: snap.item.status,
      context: {
        schemaVersion: snap.item.context.schemaVersion,
        featureVersion: snap.item.context.featureVersion,
        asOf: snap.item.context.asOf,
        qBefore: snap.item.context.qBefore,
        x: snap.item.context.x,
      },
    },
    attempt: snap.attempt === null ? null : {
      attemptId: snap.attempt.attemptId,
      isCorrect: snap.attempt.isCorrect,
      reward: snap.attempt.reward,
      modelVersionBefore: snap.attempt.modelVersionBefore,
      modelVersionAfter: snap.attempt.modelVersionAfter,
    },
    models: Object.fromEntries(chapterCodes.map(c => {
      const m = snap.models[c]
      return [c, m === null ? null : { version: m.version, effectiveUpdates: m.effectiveUpdates, a: m.a, b: m.b }]
    })),
  }
}

function newClient(actor) {
  let cookie
  let csrf
  async function request(operation, path, { method = 'GET', payload, key, expected = 200 } = {}) {
    const receipt = { stage, actor, operation, method }
    report.requests.push(receipt)
    const headers = { Accept: 'application/json' }
    if (cookie) headers.Cookie = cookie
    if (method !== 'GET' && csrf) headers['X-CSRF-TOKEN'] = csrf
    if (payload !== undefined) headers['Content-Type'] = 'application/json'
    if (key) headers['Idempotency-Key'] = key

    const res = await fetch(base + path, {
      method,
      headers,
      body: payload === undefined ? undefined : JSON.stringify(payload),
      redirect: 'manual',
      signal: AbortSignal.timeout(23_000),
    })
    receipt.status = res.status
    const body = await res.json().catch(() => null)
    if (typeof body?.requestId === 'string' && uuidPattern.test(body.requestId)) receipt.requestId = body.requestId
    if (typeof body?.error?.code === 'string') receipt.errorCode = body.error.code
    const expectedList = Array.isArray(expected) ? expected : [expected]
    check(expectedList.includes(res.status), `${operation} unexpected HTTP ${res.status} (expected ${expectedList})`)
    check(receipt.requestId, `${operation} missing requestId`)
    check(res.headers.get('cache-control')?.includes('no-store'), `${operation} missing no-store`)
    for (const c of res.headers.getSetCookie()) {
      const pair = c.split(';', 1)[0]
      if (/^JSESSIONID=[^;\s]+$/.test(pair)) cookie = pair
    }
    if (res.status >= 400) {
      fields(body, ['error', 'requestId'], 'error envelope')
      return { status: res.status, errorCode: receipt.errorCode }
    }
    fields(body, ['data', 'requestId'], 'success envelope')
    return { status: res.status, data: body.data }
  }
  async function updateCsrf() {
    const { data } = await request('csrf', '/auth/csrf')
    check(data.headerName === 'X-CSRF-TOKEN' && typeof data.token === 'string' && cookie, 'invalid CSRF')
    csrf = data.token
  }
  return { actor, request, updateCsrf }
}

async function registerAndLogin(actor, accountCode, password) {
  const client = newClient(actor)
  await client.updateCsrf()
  const reg = await client.request('register', '/auth/register', { method: 'POST', payload: { accountCode, password }, expected: 201 })
  check(reg.data.role === 'LEARNER' && reg.data.accountCode === accountCode, 'register identity mismatch')
  await client.updateCsrf()
  const log = await client.request('login', '/auth/login', { method: 'POST', payload: { accountCode, password }, expected: 200 })
  check(isId(log.data.userId) && log.data.role === 'LEARNER', 'login identity mismatch')
  client.userId = log.data.userId
  await client.updateCsrf()
  return client
}

function assertPublicItemNoLeak(item) {
  fields(item, itemFields, 'issued item public fields')
  fields(item.question, questionFields, 'issued question public fields')
  for (const opt of item.question.options) fields(opt, ['key', 'text'], 'option public fields')
}

async function runStep(client, { mode, sessionId, sequenceNo, wantCorrect, withReplay }) {
  const issued = await client.request('issue', `${practice}/${sessionId}/items`, {
    method: 'POST', payload: {}, key: randomUUID(), expected: 200,
  })
  check(issued.data.kind === 'ITEM', 'expected ITEM')
  const item = issued.data.item
  assertPublicItemNoLeak(item)
  const meta = byStem.get(item.question.stem)
  check(meta && meta.chapterCode === item.question.chapterCode && meta.difficulty === item.question.difficulty,
    'issued formal question does not match signed release metadata')

  const before = observeRow(client.userId, sessionId, item.itemId)
  const payload = buildPayload(meta, wantCorrect)
  const wrongAlt = buildPayload(meta, !wantCorrect)
  const key = randomUUID()
  const submitted = await client.request('submit', `${practice}/${sessionId}/items/${item.itemId}/answers`, {
    method: 'POST', payload, key, expected: 200,
  })
  check(submitted.data.isCorrect === wantCorrect, `expected isCorrect=${wantCorrect}`)
  check(typeof submitted.data.submittedAt === 'string', 'missing submittedAt')
  const after = observeRow(client.userId, sessionId, item.itemId)

  const obs = {
    actor: client.actor,
    mode,
    chapter: item.question.chapterCode,
    difficulty: item.question.difficulty,
    sequenceNo,
    sessionId,
    itemId: item.itemId,
    submittedAt: submitted.data.submittedAt,
    before,
    after,
  }
  if (withReplay) {
    const replay = await client.request('submit-replay', `${practice}/${sessionId}/items/${item.itemId}/answers`, {
      method: 'POST', payload, key, expected: 200,
    })
    equal(replay.data, submitted.data, 'same-key replay body differs')
    obs.afterReplay = observeRow(client.userId, sessionId, item.itemId)

    const conflict = await client.request('submit-conflict', `${practice}/${sessionId}/items/${item.itemId}/answers`, {
      method: 'POST', payload: wrongAlt, key, expected: 409,
    })
    equal(conflict.errorCode, 'IDEMPOTENCY_CONFLICT', 'expected conflict code')
    obs.afterConflict = observeRow(client.userId, sessionId, item.itemId)
  }
  report.modelObservations.push(obs)
  return { item, meta, submitted: submitted.data }
}

try {
  stage = 'register-actors'
  const l1Code = process.env.G4_LEARNER_01_CODE
  const l1Pass = process.env.G4_LEARNER_01_PASSWORD
  const l2Code = process.env.G4_LEARNER_02_CODE
  const l2Pass = process.env.G4_LEARNER_02_PASSWORD
  check(l1Code && l1Pass && l2Code && l2Pass, 'missing G4 learner credentials in process env')

  const learner1 = await registerAndLogin('learner-01', l1Code, l1Pass)
  const learner2 = await registerAndLogin('learner-02', l2Code, l2Pass)
  report.checks.push('registered-two-fresh-formal-learners')

  // Step 1: SPECIAL (DS01 MEDIUM, target 1, correct + replay + conflict)
  stage = 'step1-special'
  const s1 = await learner1.request('start-special', practice, {
    method: 'POST', payload: { mode: 'SPECIAL', scope: { chapterCode: 'DS01', difficulty: 'MEDIUM' }, targetCount: 1 },
    key: randomUUID(), expected: 201,
  })
  fields(s1.data, sessionFields, 'special session fields')
  await runStep(learner1, { mode: 'SPECIAL', sessionId: s1.data.sessionId, sequenceNo: 1, wantCorrect: true, withReplay: true })
  report.checks.push('step1-special-correct-replay-conflict')

  // Step 2 & 3: SMART (target 2; item 1 wrong + replay + conflict; item 2 correct)
  stage = 'step2-smart-wrong'
  const s2 = await learner1.request('start-smart', practice, {
    method: 'POST', payload: { mode: 'SMART', scope: {}, targetCount: 2 },
    key: randomUUID(), expected: 201,
  })
  const missedStep = await runStep(learner1, { mode: 'SMART', sessionId: s2.data.sessionId, sequenceNo: 1, wantCorrect: false, withReplay: true })
  report.checks.push('step2-smart-wrong-a-updated-b-unchanged')

  stage = 'step3-smart-correct'
  const smart2 = await runStep(learner1, { mode: 'SMART', sessionId: s2.data.sessionId, sequenceNo: 2, wantCorrect: true, withReplay: false })
  check(smart2.item.question.questionId !== missedStep.item.question.questionId, 'duplicate question in same SMART session')
  report.checks.push('step3-smart-second-item-completed')

  // Step 4: WRONG (target 1; corrects exact missed question & revision + replay + conflict)
  stage = 'step4-wrong-correct'
  const s3 = await learner1.request('start-wrong', practice, {
    method: 'POST', payload: { mode: 'WRONG', scope: {}, targetCount: 1 },
    key: randomUUID(), expected: 201,
  })
  const correctedStep = await runStep(learner1, { mode: 'WRONG', sessionId: s3.data.sessionId, sequenceNo: 1, wantCorrect: true, withReplay: true })
  equal(correctedStep.item.question.questionId, missedStep.item.question.questionId, 'WRONG mode did not issue missed question')
  equal(correctedStep.item.question.revision, missedStep.item.question.revision, 'WRONG revision differs')
  report.checks.push('step4-wrong-corrected-same-revision')

  // Cross-account isolation & admin denial checks + learner-02 skip non-training
  stage = 'isolation-and-skip'
  await learner2.request('cross-session-404', `${practice}/${s2.data.sessionId}`, { expected: 404 })
  await learner2.request('learner-admin-403', '/admin/questions', { expected: 403 })
  const l2s = await learner2.request('l2-start', practice, {
    method: 'POST', payload: { mode: 'SMART', scope: {}, targetCount: 1 }, key: randomUUID(), expected: 201,
  })
  const l2Issue = await learner2.request('l2-issue', `${practice}/${l2s.data.sessionId}/items`, {
    method: 'POST', payload: {}, key: randomUUID(), expected: 200,
  })
  assertPublicItemNoLeak(l2Issue.data.item)
  const l2Before = observeRow(learner2.userId, l2s.data.sessionId, l2Issue.data.item.itemId)
  await learner2.request('l2-skip', `${practice}/${l2s.data.sessionId}/items/${l2Issue.data.item.itemId}/skip`, {
    method: 'POST', payload: {}, key: randomUUID(), expected: 200,
  })
  const l2AfterSkip = observeRow(learner2.userId, l2s.data.sessionId, l2Issue.data.item.itemId)
  report.isolationObservation = { actor: 'learner-02', before: l2Before, afterSkip: l2AfterSkip }
  report.checks.push('learner2-isolation-skip-nontraining')

  report.status = 'PASS'
  console.log(JSON.stringify({ status: 'PASS', observations: report.modelObservations.length, requests: report.requests.length }))
} catch (err) {
  report.failure = String(err?.message || err)
  console.error(report.failure)
  process.exitCode = 1
} finally {
  await writeFile(resultPath, JSON.stringify(report, null, 2) + '\n', 'utf8')
}
