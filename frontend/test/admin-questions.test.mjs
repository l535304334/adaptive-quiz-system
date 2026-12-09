import test from 'node:test'
import assert from 'node:assert/strict'
import { createAdminQuestionsApi, draftFrom, questionPayload } from '../src/api/admin-questions.ts'

test('lists by chapter and review status, with authenticated owner checks around data reads', async () => {
  const calls = []
  const api = createAdminQuestionsApi({
    confirmActor: async (owner) => { calls.push(['owner', owner]) },
    get: async (path) => { calls.push(['get', path]); return { items: [], page: 2, pageSize: 10, total: 16 } },
  }, '42')
  assert.deepEqual(await api.list(2, '7', 'APPROVED'), { items: [], page: 2, pageSize: 10, total: 16 })
  assert.deepEqual(calls, [
    ['owner', '42'], ['get', '/api/v1/admin/questions?page=2&pageSize=10&chapterId=7&status=APPROVED'], ['owner', '42'],
  ])
})

test('drops private data when the account switches during an in-flight read', async () => {
  let owner = '42'
  const api = createAdminQuestionsApi({
    confirmActor: async (expected) => { if (expected !== owner) throw new Error('identity changed') },
    get: async () => { owner = '17'; return { explanation: 'fixture private answer' } },
  }, '42')
  await assert.rejects(api.detail('9'), /identity changed/)
})

test('sends distinct create, versioned update and versioned disable requests', async () => {
  const calls = []
  const api = createAdminQuestionsApi({
    confirmActor: async () => {},
    post: async (...args) => { calls.push(['post', ...args]); return null },
    put: async (...args) => { calls.push(['put', ...args]); return null },
  }, '42')
  const draft = draftFrom('2')
  draft.code = 'Q_01'
  draft.stem = '以何者作为开始索引？'
  draft.options = [{ key: 'A', text: '零' }, { key: 'B', text: '一' }]
  draft.selected = [0]
  draft.explanation = '题设规定零起始下标。'
  draft.sourceRef = 'project-original:Q_01'
  const data = questionPayload(draft)
  await api.create(data)
  await api.update('9', 8, data)
  await api.disable('9', 8)
  assert.deepEqual(calls, [
    ['post', '/api/v1/admin/questions', JSON.stringify(data), undefined, '42'],
    ['put', '/api/v1/admin/questions/9', JSON.stringify({ ...data, expectedRevision: 8 }), '42'],
    ['post', '/api/v1/admin/questions/9/disable', '{"expectedRevision":8}', undefined, '42'],
  ])
})

test('preserves boolean false, selection order and approved revision reference semantics', () => {
  const record = {
    questionId: '9', code: 'Q_01', chapterId: '2', type: 'TRUE_FALSE', difficulty: 'MEDIUM',
    stem: '采用一基下标。', options: [{ key: 'true', text: '正确' }, { key: 'false', text: '错误' }],
    answerKeys: false, explanation: '采用零基下标。', sourceRef: 'project-original:Q_01',
    reviewRef: 'previous-revision', reviewStatus: 'APPROVED', revision: 8,
  }
  const draft = draftFrom('2', record)
  assert.deepEqual(draft.selected, [1])
  assert.throws(() => questionPayload(draft), /新版本的审核编号/)
  draft.reviewRef = 'exact-next-review'
  assert.deepEqual(questionPayload(draft), {
    code: record.code, chapterId: record.chapterId, type: record.type, difficulty: record.difficulty,
    stem: record.stem, options: record.options, answerKeys: false, explanation: record.explanation,
    sourceRef: record.sourceRef, reviewRef: 'exact-next-review', reviewStatus: 'APPROVED',
  })
  draft.type = 'MULTIPLE'
  draft.options = [{ key: 'A', text: '甲' }, { key: 'B', text: '乙' }]
  draft.selected = [1, 0]
  draft.reviewStatus = 'DRAFT'
  const updated = questionPayload(draft)
  assert.deepEqual(updated.answerKeys, ['B', 'A'])
  assert.equal(updated.reviewRef, null)
  draft.options[1].key = 'A'
  assert.throws(() => questionPayload(draft), /选项编号/)
})
