import assert from 'node:assert/strict'
import { test } from 'node:test'
import { modelObservation } from './m2-model-observation.mjs'

test('model observation keeps replay fields and excludes request, answer and actor data', () => {
  const x = [1, .5, .5, .5, 0, .5, .5]
  const a = Array.from({ length: 7 }, (_, row) => Array.from({ length: 7 }, (_, col) => Number(row === col)))
  a[0][0] = 2
  const b = Array(7).fill(0)
  const model = { version: 1, effectiveUpdates: 1, a, b, rawRow: 'unobserved' }
  const data = {
    attempts: 1, items: 1, submitCommands: 1, completedCount: 1, sessionVersion: 2, sessionStatus: 'COMPLETED',
    item: { questionCode: 'M2_FIX_DS01_MEDIUM_01', chapterCode: 'DS01', chosenChapter: 'DS01', policyVersion: 'linucb-v1', issuedModelVersion: 0,
      status: 'ANSWERED', questionRevision: 1, answerKey: 'private',
      context: { schemaVersion: 1, featureVersion: 'context-v1', asOf: '2026-11-30T00:00:00Z', qBefore: .5, x,
        actorEmail: 'private' } },
    attempt: { attemptId: '12', isCorrect: false, reward: 0, modelVersionBefore: 0, modelVersionAfter: 1,
      selectedKeys: ['private'] },
    models: Object.fromEntries(Array.from({ length: 8 }, (_, idx) => ['DS0' + (idx + 1), idx === 0 ? model : null])),
    password: 'private', idempotencyKey: 'private',
  }
  data.models.DS09 = { secret: 'private' }
  const result = modelObservation(data)
  assert.deepEqual(Object.keys(result.models), ['DS01', 'DS02', 'DS03', 'DS04', 'DS05', 'DS06', 'DS07', 'DS08'])
  assert.deepEqual(result.models.DS01, { version: 1, effectiveUpdates: 1, a, b })
  assert.deepEqual(result.item.context.x, x)
  assert.deepEqual(result.attempt, { attemptId: '12', isCorrect: false, reward: 0,
    modelVersionBefore: 0, modelVersionAfter: 1 })
  assert.equal(result.models.DS02, null)
  assert.equal(modelObservation({ ...data, attempt: null }).attempt, null)
  assert.doesNotMatch(JSON.stringify(result), /private|unobserved/)
  for (const [group, field] of [[data, 'sessionVersion'], [data.item, 'policyVersion'], [data.attempt, 'reward']]) {
    const previous = group[field]
    group[field] = 'private'
    assert.throws(() => modelObservation(data), /unexpected course observation field/)
    group[field] = previous
  }
  b[0] = { credential: 'private' }
  assert.throws(() => modelObservation(data), /course model vector/)
})

