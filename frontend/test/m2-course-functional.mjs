// M2 functional acceptance against the independently verified course instance.
import { randomUUID } from 'node:crypto'
import { open } from 'node:fs/promises'
import { isAbsolute } from 'node:path'
import { pathToFileURL } from 'node:url'
import { isDeepStrictEqual } from 'node:util'
import { modelObservation } from './m2-model-observation.mjs'

const base = 'http://127.0.0.1:18082/api/v1'
const practice = '/practice/sessions'
const learning = '/learning'
const questions = '/admin/questions'
const chapterCodes = Array.from({ length: 8 }, (_, index) => 'DS0' + (index + 1))
const idPattern = /^[1-9]\d{0,18}$/
const uuidPattern = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i
const fixturePattern = /^M2_FIX_(DS0[1-8])_(EASY|MEDIUM|HARD)_0[1-5]$/
const sessionFields = ['sessionId', 'mode', 'status', 'version', 'targetCount', 'completedCount',
  'startedAt', 'endedAt', 'pendingItem', 'lastFeedback']
const questionFields = ['questionId', 'revision', 'type', 'stem', 'options', 'chapterCode', 'difficulty']
const report = { schemaVersion: 1, scope: 'course-m2-synthetic', transport: 'http-via-vue-proxy',
  status: 'FAIL', requests: [], checks: [], modelTransitions: [], modelObservations: [] }
let stage = 'arguments'

class AcceptanceFailure extends Error {}

function check(condition, message) {
  if (!condition) throw new AcceptanceFailure(message)
}

function equal(actual, expected, message) {
  check(isDeepStrictEqual(actual, expected), message)
}

function fields(value, expected, message) {
  check(value && typeof value === 'object', message)
  equal(Object.keys(value).sort(), [...expected].sort(), message)
}

function id(value) {
  return typeof value === 'string' && idPattern.test(value)
}

function date(value) {
  return typeof value === 'string' && Number.isFinite(Date.parse(value))
}

function localPath(value) {
  return typeof value === 'string' && isAbsolute(value) && !/^[\\/]{2}/.test(value)
}

function newClient(actor) {
  let sessionCookie
  let csrf
  async function request(operation, path, { method = 'GET', payload, key, expected = 200 } = {}) {
    const receipt = { stage, actor, operation, method }
    report.requests.push(receipt)
    const headers = { Accept: 'application/json' }
    if (sessionCookie) headers.Cookie = sessionCookie
    if (method !== 'GET' && csrf) headers['X-CSRF-TOKEN'] = csrf
    if (payload !== undefined) headers['Content-Type'] = 'application/json'
    if (key) headers['Idempotency-Key'] = key

    const response = await fetch(base + path, {
      method, headers, body: payload === undefined ? undefined : JSON.stringify(payload),
      redirect: 'manual', signal: AbortSignal.timeout(23_000),
    }).catch(() => { throw new AcceptanceFailure('request failed before an HTTP response') })
    receipt.status = response.status
    const body = await response.json().catch(() => null)
    if (typeof body?.requestId === 'string' && uuidPattern.test(body.requestId)) receipt.requestId = body.requestId
    if (typeof body?.error?.code === 'string' && /^[A-Z][A-Z0-9_]{2,63}$/.test(body.error.code)) {
      receipt.errorCode = body.error.code
    }
    const expectedStatuses = Array.isArray(expected) ? expected : [expected]
    check(expectedStatuses.includes(receipt.status), 'unexpected HTTP status')
    check(receipt.requestId, 'missing or invalid request ID')
    check(response.headers.get('cache-control')?.includes('no-store'), 'missing no-store response directive')

    for (const cookie of response.headers.getSetCookie()) {
      const pair = cookie.split(';', 1)[0]
      if (/^JSESSIONID=[^;\s]+$/.test(pair)) sessionCookie = pair
    }
    if (receipt.status >= 400) {
      fields(body, ['error', 'requestId'], 'unexpected error envelope')
      fields(body.error, ['code', 'message'], 'unexpected error body fields')
      check(receipt.errorCode, 'missing or invalid error code')
      return { status: receipt.status, errorCode: receipt.errorCode }
    }
    fields(body, ['data', 'requestId'], 'unexpected success envelope')
    return { status: receipt.status, data: body.data }
  }

  async function updateCsrf() {
    const { data } = await request('csrf', '/auth/csrf')
    fields(data, ['token', 'headerName', 'parameterName'], 'unexpected CSRF fields')
    check(data.headerName === 'X-CSRF-TOKEN' && data.parameterName === '_csrf'
      && typeof data.token === 'string' && data.token.length > 0 && sessionCookie, 'missing CSRF session')
    csrf = data.token
  }

  return { actor, request, updateCsrf }
}

async function get(client, operation, path) {
  return (await client.request(operation, path)).data
}

async function reject(client, operation, path, status, expectedCode, options = {}) {
  const { errorCode } = await client.request(operation, path, { ...options, expected: status })
  equal(errorCode, expectedCode, 'unexpected error code')
}

async function login(actor, accountCode, password, role) {
  const client = newClient(actor)
  await client.updateCsrf()
  const { data } = await client.request('login', '/auth/login', { method: 'POST', payload: { accountCode, password } })
  fields(data, ['accountCode', 'role', 'userId'], 'unexpected identity fields')
  check(id(data.userId) && data.accountCode === accountCode && data.role === role, 'unexpected login identity')
  client.userId = data.userId
  equal(await get(client, 'identity', '/users/me'), data, 'authenticated identity differs from login')
  await client.updateCsrf()
  return client
}

function command(client, operation, path, payload = {}, { key = randomUUID(), expected = 200 } = {}) {
  return client.request(operation, path, { method: 'POST', payload, key, expected })
}

function sessionShape(session, { mode, status, count, version, pending = null, feedback = null, target = 1 }) {
  fields(session, sessionFields, 'unexpected session fields')
  check(id(session.sessionId) && session.mode === mode && session.status === status && session.targetCount === target
    && session.completedCount === count && session.version === version && date(session.startedAt)
    && (status === 'ACTIVE' ? session.endedAt === null : date(session.endedAt)), 'session state differs from contract')
  equal(session.pendingItem, pending, 'unexpected pending item')
  equal(session.lastFeedback, feedback, 'unexpected last feedback')
}

function publicQuestion(question, detail, chapter) {
  fields(question, questionFields, 'public question fields differ from the answer-free contract')
  check(id(question.questionId) && question.questionId === detail.questionId && question.revision === detail.revision
    && question.type === 'SINGLE' && question.chapterCode === chapter && question.difficulty === detail.difficulty
    && question.stem === detail.stem, 'issued question differs from the approved synthetic fixture')
  equal(question.options, detail.options, 'public options differ from the synthetic fixture')
  for (const option of question.options) fields(option, ['key', 'text'], 'unexpected public option fields')
  check(!JSON.stringify(question).includes(detail.explanation), 'grading explanation leaked before answer')
}

function gradeShape(feedback, session, item, fixture, selectedKeys, completedCount) {
  fields(feedback, ['itemId', 'attemptId', 'selectedKeys', 'isCorrect', 'correctKeys', 'explanation',
    'submittedAt', 'progress'], 'unexpected grading fields')
  check(feedback.itemId === item.itemId && id(feedback.attemptId) && date(feedback.submittedAt)
    && feedback.isCorrect === (selectedKeys[0] === 'B') && feedback.explanation === fixture.explanation,
  'grading differs from the original synthetic fixture')
  equal(feedback.selectedKeys, selectedKeys, 'answer selection was altered')
  equal(feedback.correctKeys, ['B'], 'grading used a different revision or answer')
  equal(feedback.progress, { sessionId: session.sessionId, status: completedCount === session.targetCount
    ? 'COMPLETED' : 'ACTIVE', targetCount: session.targetCount, completedCount }, 'unexpected grade progress')
}

function checkPage(page, count) {
  fields(page, ['items', 'page', 'pageSize', 'total'], 'unexpected learning-page fields')
  check(page.page === 1 && page.pageSize === 20 && page.total === count && Array.isArray(page.items)
    && page.items.length === count, 'learning-page counts differ from expected owned records')
}

function historyEntry(entry, session, item, status, feedback = null) {
  equal(entry, { itemId: item.itemId, sessionId: session.sessionId, mode: session.mode, itemStatus: status,
    issuedAt: item.issuedAt, question: item.question, feedback }, 'history did not preserve the issued snapshot')
}

function chapterStatistics(actual, chapters, issued) {
  equal(actual.length, chapterCodes.length, 'chapter statistics omitted chapters')
  for (const chapter of chapters) {
    const entries = issued.filter(entry => entry.item.question.chapterCode === chapter.code)
    const effectiveAttempts = entries.filter(entry => entry.feedback).length
    const correctAttempts = entries.filter(entry => entry.feedback?.isCorrect).length
    const expected = {
      chapterId: chapter.chapterId, effectiveAttempts, correctAttempts, issuedCount: entries.length,
      smartIssuedCount: entries.filter(entry => entry.session.mode === 'SMART').length,
      skippedCount: entries.filter(entry => entry.status === 'SKIPPED').length,
      rawAccuracy: effectiveAttempts === 0 ? null : correctAttempts / effectiveAttempts,
    }
    equal(actual.find(value => value.chapterId === chapter.chapterId), expected, 'chapter statistics differ from attempts')
  }
}

async function start(client, mode, scope = {}, targetCount = 1) {
  const { data } = await command(client, 'start', practice, { mode, scope, targetCount }, { expected: 201 })
  sessionShape(data, { mode, status: 'ACTIVE', count: 0, version: 0, target: targetCount })
  return data
}

async function issue(client, session, count) {
  const sessionPath = practice + '/' + session.sessionId
  const { data } = await command(client, 'issue', sessionPath + '/items')
  return issuedItem(data, session, count)
}

function issuedItem(data, session, count) {
  fields(data, ['kind', 'item'], 'unexpected issue fields')
  const item = data.item
  fields(item, ['itemId', 'sessionId', 'sequenceNo', 'status', 'issuedAt', 'question'], 'unexpected issued item fields')
  check(data.kind === 'ITEM' && id(item.itemId) && item.sessionId === session.sessionId
    && item.sequenceNo === count && item.status === 'ISSUED' && date(item.issuedAt) && id(item.question?.questionId),
  'issued item or sequence differs from the expected state')
  return item
}

async function observe(observer, client, session, item) {
  try {
    return await observer.observe({ learnerId: client.userId, sessionId: session.sessionId, itemId: item.itemId })
  } catch {
    throw new AcceptanceFailure('read-only MySQL observation failed')
  }
}

function modelShape(model) {
  if (model === null) return
  check(model && Number.isSafeInteger(model.version) && model.version > 0
    && model.version === model.effectiveUpdates && model.a00 === model.version + 1
    && Array.isArray(model.a) && model.a.length === 7 && model.a.every(isVector)
    && isVector(model.b) && model.a[0][0] === model.a00, 'unexpected persisted model shape')
}

function isVector(value) {
  return Array.isArray(value) && value.length === 7 && value.every(Number.isFinite)
}

function checkDbState(snapshot, item, { count, version, status, itemStatus, attempts = count }) {
  fields(snapshot.models, chapterCodes, 'model observation must cover all eight arms')
  Object.values(snapshot.models).forEach(modelShape)
  check(snapshot.completedCount === count && snapshot.attempts === attempts && snapshot.submitCommands === attempts
    && snapshot.items === item.sequenceNo && snapshot.sessionVersion === version && snapshot.sessionStatus === status
    && snapshot.item?.status === itemStatus && snapshot.item.questionRevision === item.question.revision
    && snapshot.item.chapterCode === item.question.chapterCode && snapshot.item.chosenChapter === item.question.chapterCode
    && snapshot.item.policyVersion === 'linucb-v1', 'persisted counts or issued revision differ from the current state')
}

function checkPendingModel(snapshot, item) {
  const context = snapshot.item.context
  check(context?.featureVersion === 'context-v1' && isVector(context.x) && context.x[0] === 1
    && context.x.every(value => value >= 0 && value <= 1) && context.qBefore === context.x[3]
    && context.asOf === item.issuedAt, 'invalid issued feature or reward snapshot')
  check(snapshot.item.issuedModelVersion === (snapshot.models[item.question.chapterCode]?.version ?? 0),
    'issue snapshot model version differs from the chosen persisted arm')
  equal(snapshot.attempt, null, 'an attempt appeared before a valid answer')
}

function close(actual, expected) {
  return Number.isFinite(actual) && Math.abs(actual - expected) <= 1e-9 * Math.max(1, Math.abs(expected))
}

function checkModelUpdate(client, session, item, before, after, feedback) {
  const chapter = item.question.chapterCode
  const old = before.models[chapter]
  const updated = after.models[chapter]
  const version = old?.version ?? 0
  const x = before.item.context.x
  const difficulty = { EASY: .25, MEDIUM: .50, HARD: .75 }[item.question.difficulty]
  const challenge = .35 * difficulty + .65 * (1 - Math.abs(difficulty - before.item.context.qBefore))
  const reward = feedback.isCorrect ? .70 + .30 * challenge : 0
  const attempt = after.attempt
  check(attempt?.attemptId === feedback.attemptId && attempt.isCorrect === feedback.isCorrect
    && attempt.modelVersionBefore === version && attempt.modelVersionAfter === version + 1
    && close(attempt.reward, reward), 'attempt reward or model versions differ from the issued context')
  check(updated && updated.version === version + 1 && updated.effectiveUpdates === version + 1,
    'the chosen model did not advance exactly once')
  for (let row = 0; row < 7; row += 1) {
    check(close(updated.b[row], (old?.b[row] ?? 0) + reward * x[row]), 'the model b increment differs from r times x')
    for (let column = 0; column < 7; column += 1) {
      const initial = old?.a[row][column] ?? Number(row === column)
      check(close(updated.a[row][column], initial + x[row] * x[column]), 'the model A increment differs from x outer x')
    }
  }
  for (const code of chapterCodes.filter(code => code !== chapter)) {
    equal(after.models[code], before.models[code], 'a non-chosen model changed')
  }
  report.modelTransitions.push({ actor: client.actor, mode: session.mode, chapter,
    beforeVersion: version, afterVersion: updated.version, correct: feedback.isCorrect,
    attemptCount: after.attempts, submitCommandCount: after.submitCommands,
    policyVersion: before.item.policyVersion, featureVersion: before.item.context.featureVersion,
    difficulty: item.question.difficulty, features: x, qBefore: before.item.context.qBefore,
    reward: attempt.reward, tolerance: 1e-9, matrixMatches: true, vectorMatches: true, unaffectedArms: 7 })
}

async function prepare(observer, admin, client, session, item, completed, version, chapters) {
  const before = await observe(observer, client, session, item)
  checkDbState(before, item, { count: completed, version, status: 'ACTIVE', itemStatus: 'ISSUED' })
  checkPendingModel(before, item)
  const fixture = await get(admin, 'question-detail', questions + '/' + item.question.questionId)
  const match = fixturePattern.exec(fixture.code)
  check(match && fixture.code === before.item.questionCode && fixture.reviewStatus === 'APPROVED'
    && match[1] === item.question.chapterCode && match[2] === item.question.difficulty
    && fixture.sourceRef === 'synthetic-m2-fixture:' + fixture.code
    && chapters.some(chapter => chapter.code === match[1] && chapter.chapterId === fixture.chapterId),
  'issued question is outside the approved synthetic fixture')
  equal(fixture.answerKeys, ['B'], 'synthetic fixture answer differs from the acceptance data')
  equal(fixture.options.map(option => option.key), ['A', 'B', 'C', 'D'], 'unexpected synthetic option keys')
  publicQuestion(item.question, fixture, match[1])
  return { item, session, fixture, before, version }
}

async function recoverPending(client, prepared, lastFeedback = null) {
  const { session, item, version } = prepared
  const active = await get(client, 'recover-active', practice + '/active')
  equal(await get(client, 'recover-by-id', practice + '/' + session.sessionId), active, 'recovery routes returned different state')
  equal(active.sessionId, session.sessionId, 'recovery returned a different session')
  sessionShape(active, { mode: session.mode, status: 'ACTIVE', target: session.targetCount,
    count: item.sequenceNo - 1, version, pending: item, feedback: lastFeedback })
  const history = await get(client, 'pending-history', learning + '/history?sessionId=' + session.sessionId)
  checkPage(history, item.sequenceNo)
  historyEntry(history.items[0], session, item, 'ISSUED')
}

async function submit(observer, client, prepared, selected, repeat = false) {
  const { session, item, fixture, before, version } = prepared
  const payload = { selectedKeys: [selected] }
  const path = practice + '/' + session.sessionId + '/items/' + item.itemId + '/answers'
  const key = randomUUID()
  const { data: feedback } = await command(client, 'submit', path, payload, { key })
  gradeShape(feedback, session, item, fixture, payload.selectedKeys, item.sequenceNo)
  const after = await observe(observer, client, session, item)
  const rows = { actor: client.actor, mode: session.mode, chapter: item.question.chapterCode,
    difficulty: item.question.difficulty, sequenceNo: item.sequenceNo, sessionId: session.sessionId, itemId: item.itemId,
    submittedAt: feedback.submittedAt, before: modelObservation(before), after: modelObservation(after) }
  report.modelObservations.push(rows)
  checkDbState(after, item, { count: item.sequenceNo, version: version + 1,
    status: feedback.progress.status, itemStatus: 'ANSWERED' })
  checkModelUpdate(client, session, item, before, after, feedback)
  if (repeat) {
    const replay = await command(client, 'replay-submit', path, payload, { key })
    const afterReplay = await observe(observer, client, session, item)
    rows.afterReplay = modelObservation(afterReplay)
    equal(replay.data, feedback, 'same-key replay changed original feedback')
    equal(afterReplay, after, 'same-key replay changed durable data')
    await reject(client, 'changed-submit-key', path, 409, 'IDEMPOTENCY_CONFLICT', {
      method: 'POST', key, payload: { selectedKeys: [selected === 'B' ? 'A' : 'B'] },
    })
    const afterConflict = await observe(observer, client, session, item)
    rows.afterConflict = modelObservation(afterConflict)
    equal(afterConflict, after, 'same-key conflict changed durable data')
  }
  return { item, session, feedback, status: 'ANSWERED', path, key }
}

async function editAndDisable(admin, fixture) {
  const path = questions + '/' + fixture.questionId
  const payload = {
    expectedRevision: fixture.revision, code: fixture.code, chapterId: fixture.chapterId,
    type: fixture.type, difficulty: fixture.difficulty, stem: fixture.stem + ' [M2 revised]',
    options: fixture.options, answerKeys: ['A'], explanation: 'M2 revised synthetic explanation',
    sourceRef: fixture.sourceRef, reviewRef: null, reviewStatus: 'DRAFT',
  }
  const { data: edited } = await admin.request('edit-question', path, { method: 'PUT', payload })
  check(edited.questionId === fixture.questionId && edited.revision === fixture.revision + 1
    && edited.reviewStatus === 'DRAFT' && edited.stem === payload.stem && edited.explanation === payload.explanation,
  'admin edit did not advance the expected revision')
  equal(edited.answerKeys, ['A'], 'admin edit did not change the new revision answer')
  await reject(admin, 'stale-question-edit', path, 409, 'REVISION_CONFLICT', { method: 'PUT', payload })
  const disable = await admin.request('disable-question', path + '/disable', {
    method: 'POST', payload: { expectedRevision: edited.revision },
  })
  equal(disable.data, { questionId: fixture.questionId, revision: fixture.revision + 2, status: 'DISABLED' },
    'administrative disable failed to advance revision')
  const current = await get(admin, 'disabled-question-detail', path)
  check(current.questionId === fixture.questionId && current.reviewStatus === 'DISABLED'
    && current.revision === fixture.revision + 2 && current.explanation === edited.explanation,
  'disabled revision did not persist')
}

async function listMistakes(client, record) {
  const page = await get(client, 'mistakes', learning + '/mistakes')
  checkPage(page, record ? 1 : 0)
  if (record) equal(page.items[0], { itemId: record.item.itemId, question: record.item.question,
    feedback: record.feedback }, 'active mistakes did not use the most recent valid answer')
}

async function run(observer) {
  stage = 'login'
  const passwords = ['M2_ADMIN_PASSWORD', 'M2_LEARNER_01_PASSWORD', 'M2_LEARNER_02_PASSWORD']
    .map(name => process.env[name])
  check(passwords.every(value => typeof value === 'string' && value.trim()), 'required account credential is unavailable')
  const admin = await login('admin', 'm2_course_admin', passwords[0], 'ADMIN')
  const learner = await login('learner-01', 'm2_learner_01', passwords[1], 'LEARNER')
  const other = await login('learner-02', 'm2_learner_02', passwords[2], 'LEARNER')
  equal(new Set([admin.userId, learner.userId, other.userId]).size, 3, 'actors are not independent')

  stage = 'fresh-learner-baseline'
  const chapters = await get(learner, 'chapters', '/chapters')
  equal(chapters.map(chapter => chapter.code).sort(), chapterCodes, 'course chapters differ from the fixture')
  for (const chapter of chapters) {
    fields(chapter, ['chapterId', 'code', 'name'], 'unexpected chapter directory fields')
    check(id(chapter.chapterId), 'invalid chapter ID')
  }
  for (const client of [learner, other]) {
    equal(await get(client, 'recover-active', practice + '/active'), null, 'learner already has an active session')
    checkPage(await get(client, 'initial-history', learning + '/history'), 0)
    await listMistakes(client, null)
    chapterStatistics(await get(client, 'initial-statistics', learning + '/chapter-stats'), chapters, [])
    await reject(client, 'learner-admin-denied', questions, 403, 'FORBIDDEN')
  }
  await reject(admin, 'admin-practice-denied', practice + '/active', 403, 'FORBIDDEN')
  report.checks.push(stage)

  stage = 'special-admin-snapshot'
  const scope = { chapterCode: 'DS01', difficulty: 'MEDIUM' }
  const special = await start(learner, 'SPECIAL', scope)
  const specialItem = await issue(learner, special, 1)
  const pinned = await prepare(observer, admin, learner, special, specialItem, 0, 1, chapters)
  check(specialItem.question.chapterCode === scope.chapterCode && specialItem.question.difficulty === scope.difficulty,
    'SPECIAL issued outside the requested chapter or difficulty')
  check(Object.values(pinned.before.models).every(model => model === null), 'fresh learner already has a model')
  await recoverPending(learner, pinned)
  await editAndDisable(admin, pinned.fixture)
  await recoverPending(learner, pinned)
  const oldGrade = await submit(observer, learner, pinned, 'B', true)
  const oldHistory = await get(learner, 'old-revision-history', learning + '/history?sessionId=' + special.sessionId)
  checkPage(oldHistory, 1)
  historyEntry(oldHistory.items[0], special, specialItem, 'ANSWERED', oldGrade.feedback)
  await reject(learner, 'disabled-excluded-from-capacity', practice, 422, 'INSUFFICIENT_CANDIDATES', {
    method: 'POST', key: randomUUID(), payload: { mode: 'SPECIAL', scope, targetCount: 5 },
  })
  report.checks.push(stage)

  stage = 'smart-two-grades'
  const smart = await start(learner, 'SMART', {}, 2)
  const smartFirst = await prepare(observer, admin, learner, smart, await issue(learner, smart, 1), 0, 1, chapters)
  await recoverPending(learner, smartFirst)
  const wrong = await submit(observer, learner, smartFirst, 'A', true)
  const smartSecond = await prepare(observer, admin, learner, smart, await issue(learner, smart, 2), 1, 3, chapters)
  check(smartSecond.item.question.questionId !== smartFirst.item.question.questionId
    && [smartFirst, smartSecond].every(prepared => prepared.item.question.questionId !== specialItem.question.questionId),
  'SMART reissued a question within the session or selected a disabled question')
  await recoverPending(learner, smartSecond, wrong.feedback)
  const right = await submit(observer, learner, smartSecond, 'B')
  await listMistakes(learner, wrong)
  report.checks.push(stage)

  stage = 'wrong-correction'
  const redo = await start(learner, 'WRONG')
  const redoItem = await issue(learner, redo, 1)
  equal(redoItem.question, wrong.item.question, 'WRONG selected a question outside this learner’s mistakes')
  const correction = await submit(observer, learner,
    await prepare(observer, admin, learner, redo, redoItem, 0, 1, chapters), 'B', true)
  await listMistakes(learner, null)
  await reject(learner, 'wrong-empty-capacity', practice, 422, 'INSUFFICIENT_CANDIDATES', {
    method: 'POST', key: randomUUID(), payload: { mode: 'WRONG', scope: {}, targetCount: 1 },
  })
  const learnerRecords = [oldGrade, wrong, right, correction]
  const history = await get(learner, 'final-history', learning + '/history')
  checkPage(history, learnerRecords.length)
  for (const record of learnerRecords) {
    historyEntry(history.items.find(entry => entry.itemId === record.item.itemId),
      record.session, record.item, 'ANSWERED', record.feedback)
  }
  chapterStatistics(await get(learner, 'final-statistics', learning + '/chapter-stats'), chapters, learnerRecords)
  equal(await get(learner, 'recover-active', practice + '/active'), null, 'learner retained an active session')
  report.checks.push(stage)

  stage = 'second-learner-isolation'
  await reject(other, 'foreign-session', practice + '/' + smart.sessionId, 404, 'RESOURCE_NOT_FOUND')
  await reject(other, 'foreign-session-history', learning + '/history?sessionId=' + smart.sessionId, 404, 'RESOURCE_NOT_FOUND')
  await reject(other, 'foreign-submit-replay', wrong.path, 404, 'RESOURCE_NOT_FOUND', {
    method: 'POST', key: wrong.key, payload: { selectedKeys: ['A'] },
  })
  await reject(newClient('anonymous'), 'anonymous-history', learning + '/history', 401, 'UNAUTHENTICATED')
  checkPage(await get(other, 'isolated-history', learning + '/history'), 0)
  await listMistakes(other, null)
  chapterStatistics(await get(other, 'isolated-statistics', learning + '/chapter-stats'), chapters, [])
  report.checks.push(stage)

  stage = 'same-learner-concurrency'
  const attempts = await Promise.all([1, 2].map(() => command(other, 'concurrent-start', practice,
    { mode: 'SPECIAL', scope, targetCount: 1 }, { expected: [201, 409] })))
  equal(attempts.map(result => result.status).sort(), [201, 409], 'parallel START did not produce exactly one active session')
  equal(attempts.find(result => result.status === 409).errorCode, 'ACTIVE_SESSION_EXISTS', 'wrong parallel START error')
  const session = attempts.find(result => result.status === 201).data
  sessionShape(session, { mode: 'SPECIAL', status: 'ACTIVE', count: 0, version: 0 })
  const sessionPath = practice + '/' + session.sessionId
  const parallel = await Promise.all([1, 2].map(() => issue(other, session, 1)))
  equal(parallel[1], parallel[0], 'parallel ISSUE produced more than one pending item')
  const skipped = parallel[0]
  const first = await prepare(observer, admin, other, session, skipped, 0, 1, chapters)
  check(first.item.question.questionId !== specialItem.question.questionId, 'disabled fixture was issued to another learner')
  check(Object.values(first.before.models).every(model => model === null), 'model state leaked across learners')
  const skip = await command(other, 'skip', sessionPath + '/items/' + skipped.itemId + '/skip')
  sessionShape(skip.data, { mode: 'SPECIAL', status: 'ACTIVE', count: 0, version: 2 })
  const skipDb = await observe(observer, other, session, skipped)
  checkDbState(skipDb, skipped, { count: 0, version: 2, status: 'ACTIVE', itemStatus: 'SKIPPED' })
  equal(skipDb.attempt, null, 'skip wrote an attempt')
  equal(skipDb.models, first.before.models, 'skip updated a model')
  report.isolationObservation = { actor: other.actor, before: modelObservation(first.before),
    afterSkip: modelObservation(skipDb) }

  const second = await issue(other, session, 2)
  const prepared = await prepare(observer, admin, other, session, second, 0, 3, chapters)
  const [answer, ended] = await Promise.all([
    command(other, 'race-submit', sessionPath + '/items/' + second.itemId + '/answers', { selectedKeys: ['B'] },
      { expected: [200, 409] }),
    command(other, 'race-end', sessionPath + '/end'),
  ])
  const answerWon = answer.status === 200
  const status = answerWon ? 'COMPLETED' : 'FINISHED'
  const itemStatus = answerWon ? 'ANSWERED' : 'CANCELLED'
  const feedback = answerWon ? answer.data : null
  if (answerWon) gradeShape(feedback, session, second, prepared.fixture, ['B'], 1)
  else equal(answer.errorCode, 'SESSION_TERMINAL', 'END-first race did not reject the stale answer')
  sessionShape(ended.data, { mode: 'SPECIAL', status, count: Number(answerWon), version: 4 })
  const after = await observe(observer, other, session, second)
  checkDbState(after, second, { count: Number(answerWon), version: 4, status, itemStatus })
  if (answerWon) checkModelUpdate(other, session, second, prepared.before, after, feedback)
  else {
    equal(after.attempt, null, 'cancelled item had a persisted attempt')
    equal(after.models, prepared.before.models, 'cancelled item changed a model')
  }
  equal(await get(other, 'recover-active', practice + '/active'), null, 'second learner retained an active session')
  sessionShape(await get(other, 'race-final-session', sessionPath), {
    mode: 'SPECIAL', status, count: Number(answerWon), version: 4, feedback,
  })
  const otherHistory = await get(other, 'race-final-history', learning + '/history')
  checkPage(otherHistory, 2)
  historyEntry(otherHistory.items[0], session, second, itemStatus, feedback)
  historyEntry(otherHistory.items[1], session, skipped, 'SKIPPED')
  chapterStatistics(await get(other, 'race-final-statistics', learning + '/chapter-stats'), chapters, [
    { item: skipped, session, feedback: null, status: 'SKIPPED' },
    { item: second, session, feedback, status: itemStatus },
  ])
  const settledLearnerHistory = await get(learner, 'history-after-other-writes', learning + '/history')
  equal(settledLearnerHistory, history, 'another learner’s writes altered existing history')
  report.race = { winner: answerWon ? 'SUBMIT' : 'END', finalSessionStatus: status, finalItemStatus: itemStatus }
  report.checks.push(stage)
}

async function main() {
  const [observerPath, outputPath] = process.argv.slice(2)
  check(process.argv.length === 4 && localPath(observerPath) && localPath(outputPath),
    'usage: node m2-course-functional.mjs <absolute observer module> <new absolute receipt file>')
  const output = await open(outputPath, 'wx')
  try {
    stage = 'course-preflight'
    const observer = await import(pathToFileURL(observerPath).href)
    check(typeof observer.verifyCourse === 'function' && typeof observer.observe === 'function', 'invalid observer module')
    check(await observer.verifyCourse() !== false, 'course preflight rejected the target')
    report.checks.push(stage)
    await run(observer)
    report.status = 'PASS'
  } catch (error) {
    report.failure = { stage, reason: error instanceof AcceptanceFailure ? error.message : 'operation failed' }
    process.exitCode = 1
  } finally {
    await output.writeFile(JSON.stringify(report, null, 2) + '\n', 'utf8')
    await output.sync()
    await output.close()
  }
  if (report.failure) console.error('M2 HTTP acceptance failed at ' + report.failure.stage + ': ' + report.failure.reason)
  else console.log('M2 HTTP acceptance passed')
}

main().catch(error => {
  console.error(error instanceof AcceptanceFailure ? error.message : 'Unable to reserve or save the M2 acceptance receipt')
  process.exitCode = 1
})

