// Runs the P09 load scenario only through the pinned M2 course frontend proxy.
import { createHash, randomUUID } from 'node:crypto'
import { open, readFile } from 'node:fs/promises'
import { arch, cpus, platform, release, totalmem } from 'node:os'
import { isAbsolute } from 'node:path'
import { pathToFileURL } from 'node:url'

const proxy = 'http://127.0.0.1:18082'
const api = '/api/v1'
const sessions = `${api}/practice/sessions`
const stats = `${api}/learning/chapter-stats`
const history = `${api}/learning/history`
const learnerCount = 10
const measuredRounds = 8
const targetCount = 2
const timeoutMs = 25_000
const thresholds = { ordinary: 1_000, smartIssue: 2_000 }
const operations = ['START', 'ISSUE_1', 'SUBMIT_1', 'ISSUE_2', 'SUBMIT_2', 'RECOVER', 'SESSION_HISTORY']
const counters = ['effectiveAttempts', 'correctAttempts', 'issuedCount', 'smartIssuedCount', 'skippedCount']
const expectedPerLearner = (1 + measuredRounds) * targetCount
const id = /^[1-9]\d*$/
const requestId = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i
const started = performance.now()
const inFlight = new Map()
const learners = []
const report = {
  schemaVersion: 1,
  scenario: 'P09 course M2 ten learners',
  status: 'FAIL',
  startedAt: new Date().toISOString(),
  proxy,
  configuration: {
    learnerCount, warmupRounds: 1, measuredRounds, mode: 'SMART', targetCount, timeoutMs, thresholds,
    operations, scheduling: 'Consecutive waves of ten independent learner requests at each step',
    timing: 'Monotonic elapsed milliseconds from fetch dispatch through complete response body read',
    percentile: 'Successful measured responses sorted ascending, nearest rank ceil(0.95 * count)',
    success: 'Expected HTTP status, JSON envelope and operation assertions',
    retries: 0,
  },
  runtime: {
    platform: platform(), osRelease: release(), arch: arch(), node: process.version,
    logicalCpuCount: cpus().length, cpuModel: cpus()[0]?.model ?? null, ramBytes: totalmem(),
  },
  deployment: { preflight: 'NOT_RUN', postflight: 'NOT_RUN' },
  peakInFlight: {},
  samples: [],
}

class LoadFailure extends Error {}

function ensure(condition, code) {
  if (!condition) throw new LoadFailure(code)
}

function safeFailure(error) {
  return error instanceof LoadFailure ? error.message : 'UNEXPECTED_HARNESS_FAILURE'
}

function digest(bytes) {
  return createHash('sha256').update(bytes).digest('hex')
}

function localAbsolutePath(value) {
  return typeof value === 'string' && isAbsolute(value) && !/^[\\/]{2}/.test(value)
}

function buildLearners() {
  return Array.from({ length: learnerCount }, (_, index) => {
    const suffix = String(index + 1).padStart(2, '0')
    const password = process.env[`M2_LEARNER_${suffix}_PASSWORD`]
    ensure(password, `MISSING_LEARNER_${suffix}_PASSWORD`)
    return { account: `m2_learner_${suffix}`, alias: `learner-${suffix}`, password, warmupCompleted: 0, measuredCompleted: 0 }
  })
}

async function call(learner, context, operation, path, { body, key, expectedStatus = 200, validate }) {
  const method = body === undefined ? 'GET' : 'POST'
  const category = operation === 'ISSUE_1' || operation === 'ISSUE_2' ? 'smartIssue' : 'ordinary'
  const headers = { Accept: 'application/json' }
  if (learner.cookie) headers.Cookie = learner.cookie
  if (method === 'POST') {
    headers['Content-Type'] = 'application/json'
    headers['X-CSRF-TOKEN'] = learner.csrf
  }
  if (key) headers['Idempotency-Key'] = randomUUID()

  const payload = body === undefined ? undefined : JSON.stringify(body)
  const signal = AbortSignal.timeout(timeoutMs)
  const before = performance.now()
  const receipt = {
    ...context, operation, category, method, learner: learner.alias, startOffsetMs: before - started,
    httpStatus: null, ok: false,
  }
  report.samples.push(receipt)
  const concurrent = (inFlight.get(context.phase) ?? 0) + 1
  inFlight.set(context.phase, concurrent)
  report.peakInFlight[context.phase] = Math.max(report.peakInFlight[context.phase] ?? 0, concurrent)

  try {
    let raw
    let response
    try {
      response = await fetch(proxy + path, { method, headers, body: payload, signal, redirect: 'error', cache: 'no-store' })
      receipt.httpStatus = response.status
      raw = await response.text()
    } catch {
      throw new LoadFailure(signal.aborted ? 'REQUEST_TIMEOUT' : 'TRANSPORT_FAILURE')
    } finally {
      receipt.durationMs = performance.now() - before
      inFlight.set(context.phase, inFlight.get(context.phase) - 1)
    }

    let envelope
    try {
      envelope = JSON.parse(raw)
    } catch {
      throw new LoadFailure('INVALID_RESPONSE_JSON')
    }
    if (typeof envelope?.requestId === 'string' && requestId.test(envelope.requestId)) {
      receipt.requestId = envelope.requestId
    }
    const code = envelope?.error?.code
    if (typeof code === 'string' && /^[A-Z][A-Z0-9_]{2,63}$/.test(code)) receipt.apiCode = code
    ensure(response.status === expectedStatus, 'UNEXPECTED_HTTP_STATUS')
    ensure(receipt.requestId && Object.hasOwn(envelope, 'data'), 'INVALID_RESPONSE_ENVELOPE')
    if (path.startsWith(sessions) || path.startsWith(`${api}/learning/`)) {
      ensure(response.headers.get('cache-control') === 'no-store', 'MISSING_CACHE_CONTROL')
    }
    for (const cookie of response.headers.getSetCookie()) {
      const [pair] = cookie.split(';', 1)
      if (pair.startsWith('JSESSIONID=')) learner.cookie = pair
    }
    validate(envelope.data)
    receipt.ok = true
  } catch (error) {
    receipt.failure = safeFailure(error)
    throw error
  }
}

async function wave(context, operation, action) {
  const results = await Promise.allSettled(learners.map(learner => action(learner, context, operation)))
  const failed = results.filter(result => result.status === 'rejected')
  if (failed.length) {
    report.failedWave = { ...context, operation, failures: failed.length }
    throw new LoadFailure('REQUEST_WAVE_FAILED')
  }
}

function csrf(learner, context, operation) {
  return call(learner, context, operation, `${api}/auth/csrf`, { validate(data) {
    ensure(data?.headerName === 'X-CSRF-TOKEN' && typeof data.token === 'string' && data.token.length > 0
      && learner.cookie?.length > 'JSESSIONID='.length, 'INVALID_CSRF_SESSION')
    learner.csrf = data.token
  } })
}

function confirmActor(learner, data) {
  ensure(data?.accountCode === learner.account && data.role === 'LEARNER' && id.test(data.userId), 'INVALID_LEARNER')
  ensure(!learner.userId || learner.userId === data.userId, 'LEARNER_ID_CHANGED')
  learner.userId = data.userId
}

function noActiveSession(learner, context, operation) {
  return call(learner, context, operation, `${sessions}/active`, { validate(data) {
    ensure(data === null, 'ACTIVE_SESSION_PRESENT')
    learner[context.phase === 'setup' ? 'initialNoActive' : 'finalNoActive'] = true
  } })
}

function chapterCounts(learner, context, operation) {
  return call(learner, context, operation, stats, { validate(data) {
    ensure(Array.isArray(data) && data.length === 8, 'INVALID_CHAPTER_COUNT')
    const totals = Object.fromEntries(counters.map(name => [name, 0]))
    for (const chapter of data) {
      for (const name of counters) {
        const value = chapter?.[name]
        ensure(Number.isSafeInteger(value) && value >= 0, 'INVALID_CHAPTER_COUNTER')
        totals[name] += value
      }
    }
    if (context.phase === 'setup') {
      learner.before = totals
      return
    }
    learner.after = totals
    for (const name of counters) {
      const expected = name === 'skippedCount' ? 0 : expectedPerLearner
      ensure(totals[name] - learner.before[name] === expected, 'CHAPTER_COUNTER_DELTA_MISMATCH')
    }
  } })
}

async function round(phase, index) {
  const context = { phase, round: index }
  await wave(context, 'START', (learner, step, op) => call(learner, step, op, sessions, {
    body: { mode: 'SMART', scope: {}, targetCount }, key: true, expectedStatus: 201, validate(data) {
      ensure(data?.mode === 'SMART' && data.status === 'ACTIVE' && data.version === 0
        && data.targetCount === targetCount && data.completedCount === 0 && id.test(data.sessionId)
        && data.pendingItem === null, 'INVALID_START')
      learner.sessionId = data.sessionId
      learner.items = []
    },
  }))
  for (const sequenceNo of [1, 2]) {
    const terminal = sequenceNo === targetCount ? 'COMPLETED' : 'ACTIVE'
    await wave(context, `ISSUE_${sequenceNo}`, (learner, step, op) => call(learner, step, op,
      `${sessions}/${learner.sessionId}/items`, { body: {}, key: true, validate(data) {
        const item = data?.item
        const question = item?.question
        ensure(data?.kind === 'ITEM' && item.status === 'ISSUED' && item.sessionId === learner.sessionId
          && item.sequenceNo === sequenceNo && id.test(item.itemId) && id.test(question?.questionId)
          && question.type === 'SINGLE' && question.options?.some(option => option.key === 'B')
          && !learner.items.some(previous => previous.questionId === question.questionId), 'INVALID_SMART_ISSUE')
        learner.items.push({ itemId: item.itemId, questionId: question.questionId })
      } }))
    await wave(context, `SUBMIT_${sequenceNo}`, (learner, step, op) => {
      const item = learner.items[sequenceNo - 1]
      return call(learner, step, op, `${sessions}/${learner.sessionId}/items/${item.itemId}/answers`, {
        body: { selectedKeys: ['B'] }, key: true, validate(data) {
          const progress = data?.progress
          ensure(data?.itemId === item.itemId && id.test(data.attemptId) && data.isCorrect === true
            && progress?.sessionId === learner.sessionId && progress.targetCount === targetCount
            && progress.completedCount === sequenceNo && progress.status === terminal, 'INVALID_SUBMIT')
          item.attemptId = data.attemptId
        },
      })
    })
  }
  await wave(context, 'RECOVER', (learner, step, op) => call(learner, step, op, `${sessions}/${learner.sessionId}`, {
    validate(data) {
      ensure(data?.sessionId === learner.sessionId && data.mode === 'SMART' && data.status === 'COMPLETED'
        && data.targetCount === targetCount && data.completedCount === targetCount && data.pendingItem === null
        && data.lastFeedback?.attemptId === learner.items.at(-1).attemptId, 'INVALID_COMPLETED_SESSION')
    },
  }))
  await wave(context, 'SESSION_HISTORY', (learner, step, op) => call(learner, step, op,
    `${history}?page=1&pageSize=2&sessionId=${learner.sessionId}`, { validate(data) {
      ensure(data?.total === targetCount && data.items?.length === targetCount && learner.items.every(item =>
        data.items.some(row => row.itemId === item.itemId && row.sessionId === learner.sessionId
          && row.mode === 'SMART' && row.itemStatus === 'ANSWERED' && row.feedback?.attemptId === item.attemptId)),
      'HISTORY_DELTA_MISMATCH')
      learner[phase === 'warmup' ? 'warmupCompleted' : 'measuredCompleted']++
    } }))
}

function summarize() {
  const measured = report.samples.filter(sample => sample.phase === 'measured')
  return Object.fromEntries(Object.entries(thresholds).map(([category, thresholdMs]) => {
    const samples = measured.filter(sample => sample.category === category)
    const successful = samples.filter(sample => sample.ok).map(sample => sample.durationMs).sort((a, b) => a - b)
    const perRound = category === 'smartIssue' ? targetCount : operations.length - targetCount
    const planned = learnerCount * measuredRounds * perRound
    const p95Ms = successful.length ? successful[Math.ceil(successful.length * 0.95) - 1] : null
    return [category, {
      planned, attempted: samples.length, missing: planned - samples.length, successful: successful.length,
      failed: samples.length - successful.length, successRate: samples.length ? successful.length / samples.length : null,
      p95Ms, thresholdMs, passed: successful.length === planned && samples.length === planned && p95Ms <= thresholdMs,
    }]
  }))
}

async function run(observerPath, preflightPath) {
  learners.push(...buildLearners())
  report.deployment.preflight = 'FAIL'
  report.deployment.harnessSha256 = digest(await readFile(new URL(import.meta.url)))
  const preflightSha256 = digest(await readFile(preflightPath))
  report.deployment.pinnedEvidenceSha256 = preflightSha256
  const { verifyCourse } = await import(pathToFileURL(observerPath).href)
  ensure(typeof verifyCourse === 'function', 'MISSING_COURSE_OBSERVER')
  try {
    ensure(await verifyCourse(preflightPath) !== false, 'DEPLOYMENT_PREFLIGHT_FAILED')
  } catch {
    throw new LoadFailure('DEPLOYMENT_PREFLIGHT_FAILED')
  }
  report.deployment.preflight = 'PASS'

  try {
    const setup = { phase: 'setup' }
    await wave(setup, 'CSRF_LOGIN', csrf)
    await wave(setup, 'LOGIN', (learner, step, op) => call(learner, step, op, `${api}/auth/login`, {
      body: { accountCode: learner.account, password: learner.password }, validate(data) { confirmActor(learner, data) },
    }))
    await wave(setup, 'IDENTITY', (learner, step, op) => call(learner, step, op, `${api}/users/me`, {
      validate(data) { confirmActor(learner, data) },
    }))
    ensure(new Set(learners.map(learner => learner.userId)).size === learnerCount, 'DUPLICATE_LEARNER_ID')
    await wave(setup, 'CSRF_PRACTICE', csrf)
    await wave(setup, 'ACTIVE_BEFORE', noActiveSession)
    await wave(setup, 'CHAPTER_COUNTS_BEFORE', chapterCounts)

    await round('warmup', 1)
    for (let index = 1; index <= measuredRounds; index++) await round('measured', index)

    const final = { phase: 'final' }
    await wave(final, 'ACTIVE_AFTER', noActiveSession)
    await wave(final, 'CHAPTER_COUNTS_AFTER', chapterCounts)
  } finally {
    report.deployment.postflight = 'FAIL'
    try {
      ensure(digest(await readFile(preflightPath)) === preflightSha256, 'PINNED_EVIDENCE_CHANGED')
      ensure(await verifyCourse(preflightPath) !== false, 'DEPLOYMENT_POSTFLIGHT_FAILED')
      report.deployment.postflight = 'PASS'
    } catch {
      report.deployment.postflight = 'FAIL'
    }
  }
  ensure(report.deployment.postflight === 'PASS', 'DEPLOYMENT_POSTFLIGHT_FAILED')
  ensure(report.peakInFlight.measured === learnerCount, 'TEN_REQUEST_CONCURRENCY_NOT_OBSERVED')
}

const args = process.argv.slice(2)
if (args.length !== 3 || !args.every(localAbsolutePath)) {
  console.error('Usage: node m2-course-load.mjs <new-absolute-evidence.json> <absolute-observer.mjs> <absolute-preflight.json>')
  process.exitCode = 2
} else {
  const [outputPath, observerPath, preflightPath] = args
  let output
  try {
    output = await open(outputPath, 'wx')
    await run(observerPath, preflightPath)
  } catch (error) {
    report.failure = output ? safeFailure(error) : (error?.code === 'EEXIST' ? 'EVIDENCE_EXISTS' : 'EVIDENCE_OPEN_FAILED')
  }
  report.measured = summarize()
  report.learners = learners.map(({ account, warmupCompleted, measuredCompleted, initialNoActive, finalNoActive, before, after }) =>
    ({ account, warmupCompleted, measuredCompleted, initialNoActive, finalNoActive, before, after }))
  report.finishedAt = new Date().toISOString()
  if (!report.failure && !Object.values(report.measured).every(category => category.passed)) {
    report.failure = 'MEASURED_ACCEPTANCE_FAILED'
  }
  if (!report.failure) report.status = 'PASS'
  if (output) {
    try {
      await output.writeFile(JSON.stringify(report, null, 2) + '\n')
      await output.sync()
    } catch {
      report.status = 'FAIL'
      report.failure = 'EVIDENCE_WRITE_FAILED'
    } finally {
      await output.close()
    }
  }
  console.log(JSON.stringify({ status: report.status, failure: report.failure, measured: report.measured }))
  process.exitCode = report.status === 'PASS' ? 0 : 1
}
