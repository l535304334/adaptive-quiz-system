import assert from 'node:assert/strict'
import test from 'node:test'
import { createPractice, createQuizApi, answerPayload } from '../src/api/practice.ts'

const actor = { userId: '7', accountCode: 'fixture_learner', role: 'LEARNER' }
const route = '/api/v1/practice/sessions'
const startedAt = '2026-11-29T04:00:00Z'
const question = { questionId: '501', revision: 1, type: 'SINGLE', stem: '请选择 A。',
  options: [{ key: 'A', text: '选项 A' }, { key: 'B', text: '选项 B' }],
  chapterCode: 'DS01', difficulty: 'MEDIUM' }
const item = { itemId: '100', sessionId: '10', sequenceNo: 1, status: 'ISSUED', issuedAt: startedAt, question }
const session = { sessionId: '10', mode: 'SMART', status: 'ACTIVE', version: 1,
  targetCount: 2, completedCount: 0, startedAt, endedAt: null, pendingItem: item, lastFeedback: null }
const feedback = { itemId: '100', attemptId: '90', selectedKeys: ['B'], isCorrect: false,
  correctKeys: ['A'], explanation: '选 A。', submittedAt: startedAt,
  progress: { sessionId: '10', status: 'ACTIVE', targetCount: 2, completedCount: 1 } }
const answered = { ...session, version: 2, completedCount: 1, pendingItem: null, lastFeedback: feedback }
const success = (data) => Response.json({ data, requestId: 'fixture-response' })
const failure = (status, code) => Response.json({ error: { code, message: '请求失败' }, requestId: 'fixture-error' }, { status })

function storage() {
  const entries = new Map()
  return {
    getItem: (key) => entries.get(key) ?? null,
    setItem: (key, value) => entries.set(key, value),
    removeItem: (key) => entries.delete(key),
  }
}

function fixture() {
  const writes = []
  let current = session
  let loseReply = false
  let waitBeforeReply
  const fetcher = async (path, options) => {
    if (path === '/api/v1/users/me') return success(actor)
    if (path === '/api/v1/auth/csrf') return success({ token: 'csrf-fixture', headerName: 'X-Test-Csrf', parameterName: '_csrf' })
    if (path === route + '/active' || path === route + '/10') return success(current)
    if (path === route + '/10/items/100/answers') {
      writes.push({ path, ...options })
      current = answered
      if (waitBeforeReply) await waitBeforeReply
      if (loseReply) throw new TypeError('Failed to fetch')
      return success(feedback)
    }
    throw new Error('Unexpected path ' + path)
  }
  return {
    api: createQuizApi(fetcher), writes,
    loseReply(value) { loseReply = value },
    waitFor(promise) { waitBeforeReply = promise },
  }
}

test('refresh restores the exact pending item without issuing a new question', async () => {
  const fake = fixture()
  const practice = createPractice(fake.api, storage())
  await practice.restore()
  assert.equal(practice.state.actor.accountCode, 'fixture_learner')
  assert.deepEqual(practice.state.session.pendingItem, item)
  assert.equal(fake.writes.length, 0)
})

test('a second submit while the first is in flight sends a single write', async () => {
  const fake = fixture()
  const practice = createPractice(fake.api, storage())
  await practice.restore()
  let release
  fake.waitFor(new Promise((resolve) => { release = resolve }))
  const first = practice.submit({ selectedKeys: ['B'] })
  const second = practice.submit({ selectedKeys: ['B'] })
  release()
  await Promise.all([first, second])
  assert.equal(fake.writes.length, 1)
  assert.equal(practice.state.session.completedCount, 1)
  assert.deepEqual(practice.state.session.lastFeedback, feedback)
})

test('losing a submit reply across reload keeps the original path, body and key', async () => {
  const fake = fixture()
  const saved = storage()
  const first = createPractice(fake.api, saved)
  await first.restore()
  fake.loseReply(true)
  await first.submit({ selectedKeys: ['B'] })
  assert.equal(first.state.hasPending, true)

  const reloaded = createPractice(fake.api, saved)
  await reloaded.restore()
  assert.equal(fake.writes.length, 1)
  assert.equal(reloaded.state.session.completedCount, 1)
  assert.equal(reloaded.state.hasPending, true)
  fake.loseReply(false)
  await reloaded.retry()
  assert.equal(fake.writes.length, 2)
  assert.equal(fake.writes[1].path, fake.writes[0].path)
  assert.equal(fake.writes[1].body, '{"selectedKeys":["B"]}')
  assert.equal(fake.writes[1].body, fake.writes[0].body)
  const firstHeaders = new Headers(fake.writes[0].headers)
  const retryHeaders = new Headers(fake.writes[1].headers)
  assert.match(firstHeaders.get('Idempotency-Key'), /^[A-Za-z0-9_-]{1,64}$/)
  assert.equal(retryHeaders.get('Idempotency-Key'), firstHeaders.get('Idempotency-Key'))
  assert.equal(retryHeaders.get('X-Test-Csrf'), 'csrf-fixture')
  assert.equal(reloaded.state.hasPending, false)
})

test('a different signed-in user cannot see or retry the prior user command', async () => {
  const fake = fixture()
  const saved = storage()
  const first = createPractice(fake.api, saved)
  await first.restore()
  fake.loseReply(true)
  await first.submit({ selectedKeys: ['B'] })

  const other = createPractice(createQuizApi(async (path) => {
    if (path === '/api/v1/users/me') return success({ ...actor, userId: '8', accountCode: 'other_fixture' })
    if (path === route + '/active') return success(null)
    throw new Error('Unexpected request for the prior user')
  }), saved)
  await other.restore()
  await other.retry()
  assert.equal(other.state.hasPending, false)
  assert.equal(other.state.session, null)
  assert.equal(other.state.problem, '')
})

test('an account switch between identity and session reads discards the session', async () => {
  let reads = 0
  const api = createQuizApi(async (path) => {
    if (path === '/api/v1/users/me') return success(++reads === 1 ? actor : { ...actor, userId: '8' })
    if (path === route + '/active') return success(session)
    throw new Error('Unexpected path ' + path)
  })
  const saved = storage()
  const practice = createPractice(api, saved)
  await practice.restore()
  assert.equal(practice.state.actor, null)
  assert.equal(practice.state.session, null)
  assert.match(practice.state.problem, /账号已在其他页面切换/)
  assert.equal(saved.getItem('quiz.practice.recovery.v1'), null)
})

test('a lost login reply still restores a session when the browser has its cookie', async () => {
  let signedIn = false
  const api = createQuizApi(async (path) => {
    if (path === '/api/v1/auth/csrf') return success({ token: 'csrf', headerName: 'X-Fixture' })
    if (path === '/api/v1/auth/login') {
      signedIn = true
      throw new TypeError('Failed to fetch')
    }
    if (path === '/api/v1/users/me') return signedIn ? success(actor) : failure(401, 'UNAUTHENTICATED')
    if (path === route + '/active') return success(null)
    throw new Error('Unexpected path ' + path)
  })
  const practice = createPractice(api, storage())
  await practice.authenticate('login', actor.accountCode, 'FixtureTestOnly12')
  assert.equal(practice.state.actor.userId, '7')
  assert.equal(practice.state.problem, '')
})

test('explicit login refreshes CSRF and register uses the anonymous token', async () => {
  let csrfReads = 0
  let signedIn = false
  const api = createQuizApi(async (path, options) => {
    if (path === '/api/v1/auth/csrf') return success({ token: String(++csrfReads), headerName: 'X-Fixture' })
    if (path === '/api/v1/auth/register') {
      assert.equal(new Headers(options.headers).get('X-Fixture'), '1')
      assert.deepEqual(JSON.parse(options.body), { accountCode: 'fixture_learner', password: 'FixtureTestOnly12' })
      return success(actor)
    }
    if (path === '/api/v1/auth/login') {
      assert.equal(new Headers(options.headers).get('X-Fixture'), '2')
      signedIn = true
      return success(actor)
    }
    if (path === route + '/active') return success(null)
    if (path === '/api/v1/users/me') return signedIn ? success(actor) : failure(401, 'UNAUTHENTICATED')
    throw new Error('Unexpected path ' + path)
  })
  const practice = createPractice(api, storage())
  await practice.restore()
  await practice.authenticate('register', actor.accountCode, 'FixtureTestOnly12')
  assert.equal(practice.state.actor, null)
  await practice.authenticate('login', actor.accountCode, 'FixtureTestOnly12')
  assert.equal(practice.state.actor.userId, '7')
  assert.equal(csrfReads, 3)
})

test('boolean false and exact multiple-choice keys use the appropriate DTO', () => {
  assert.deepEqual(answerPayload('TRUE_FALSE', ['false']), { answer: false })
  assert.deepEqual(answerPayload('MULTIPLE', ['A', 'C']), { selectedKeys: ['A', 'C'] })
  assert.equal(answerPayload('SINGLE', []), null)
  assert.equal(answerPayload('SINGLE', ['A', 'B']), null)
})

test('all three practice starts send the contractual scopes and reject invalid targets locally', async () => {
  const commands = []
  const api = createQuizApi(async (path, options) => {
    if (path === '/api/v1/users/me') return success(actor)
    if (path === '/api/v1/auth/csrf') return success({ token: 'csrf-fixture', headerName: 'X-Test-Csrf' })
    if (path === route + '/active' || path === route + '/10') return success(null)
    assert.equal(path, route)
    commands.push(JSON.parse(options.body))
    return success({ sessionId: '10' })
  })
  const practice = createPractice(api, storage())
  await practice.restore()
  await practice.start()
  await practice.start({ mode: 'SPECIAL', chapterCode: 'DS02', difficulty: 'HARD', targetCount: 12 })
  await practice.start({ mode: 'WRONG', targetCount: 1 })
  await practice.start({ mode: 'WRONG', targetCount: 121 })
  await practice.start({ mode: 'SPECIAL', chapterCode: '', difficulty: 'HARD', targetCount: 2 })
  assert.deepEqual(commands, [
    { mode: 'SMART', scope: {}, targetCount: 2 },
    { mode: 'SPECIAL', scope: { chapterCode: 'DS02', difficulty: 'HARD' }, targetCount: 12 },
    { mode: 'WRONG', scope: {}, targetCount: 1 },
  ])
})

test('lost skip reply retries the same empty command and end keeps a terminal view without answer feedback', async () => {
  const commands = []
  let current = session
  const api = createQuizApi(async (path, options) => {
    if (path === '/api/v1/users/me') return success(actor)
    if (path === '/api/v1/auth/csrf') return success({ token: 'csrf-fixture', headerName: 'X-Test-Csrf' })
    if (path === route + '/active') return success(current.status === 'ACTIVE' ? current : null)
    if (path === route + '/10') return success(current)
    commands.push({ path, body: options.body, key: new Headers(options.headers).get('Idempotency-Key') })
    if (path.endsWith('/skip')) {
      current = { ...session, pendingItem: null, version: 2 }
      if (commands.length === 1) throw new TypeError('Lost response')
      return success(current)
    }
    assert.equal(path, route + '/10/end')
    current = { ...current, status: 'FINISHED', version: 3, endedAt: startedAt }
    return success(current)
  })
  const saved = storage()
  const first = createPractice(api, saved)
  await first.restore()
  await first.skip()
  const reloaded = createPractice(api, saved)
  await reloaded.restore()
  await reloaded.retry()
  assert.deepEqual(commands[1], commands[0])
  assert.equal(commands[0].path, route + '/10/items/100/skip')
  assert.equal(commands[0].body, '{}')
  assert.equal(reloaded.state.session.completedCount, 0)
  await reloaded.end()
  assert.equal(reloaded.state.session.status, 'FINISHED')
  assert.equal(reloaded.state.session.pendingItem, null)
  assert.equal(reloaded.state.session.lastFeedback, null)
  assert.notEqual(commands[2].key, commands[0].key)
})
