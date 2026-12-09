const count = value => Number.isSafeInteger(value) && value >= 0
const number = Number.isFinite
const chapter = value => typeof value === 'string' && /^DS0[1-8]$/.test(value)
const questionCode = value => typeof value === 'string' && /^M2_FIX_DS0[1-8]_(EASY|MEDIUM|HARD)_0[1-5]$/.test(value)
const timestamp = value => typeof value === 'string'
  && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value)
const identifier = value => typeof value === 'string' && /^[1-9][0-9]{0,18}$/.test(value)

function fields(row, rules) {
  return Object.fromEntries(Object.entries(rules).map(([name, valid]) => {
    const value = row[name]
    if (!valid(value)) throw new Error('unexpected course observation field: ' + name)
    return [name, value]
  }))
}

function numericVector(values) {
  if (!Array.isArray(values) || values.length !== 7 || !values.every(number)) {
    throw new Error('unexpected course model vector')
  }
  return values
}

function numericMatrix(values) {
  if (!Array.isArray(values) || values.length !== 7) throw new Error('unexpected course model matrix')
  return values.map(numericVector)
}

// Preserve the numeric rows needed for replay without exporting arbitrary observer fields.
export function modelObservation(snapshot) {
  const item = snapshot.item
  const context = item.context
  const chapters = Array.from({ length: 8 }, (_, i) => 'DS0' + (i + 1))
  return {
    ...fields(snapshot, { attempts: count, items: count, submitCommands: count, completedCount: count,
      sessionVersion: count, sessionStatus: value => value === 'ACTIVE' || value === 'COMPLETED' }),
    item: {
      ...fields(item, { questionCode, chapterCode: chapter, chosenChapter: chapter, policyVersion: value => value === 'linucb-v1',
        issuedModelVersion: count, questionRevision: count, status: value => ['ISSUED', 'ANSWERED', 'SKIPPED'].includes(value) }),
      context: {
        ...fields(context, { schemaVersion: value => value === 1, featureVersion: value => value === 'context-v1',
          asOf: timestamp, qBefore: number }),
        x: numericVector(context.x),
      },
    },
    attempt: snapshot.attempt === null ? null : fields(snapshot.attempt, { attemptId: identifier,
      isCorrect: value => typeof value === 'boolean', reward: number, modelVersionBefore: count, modelVersionAfter: count }),
    models: Object.fromEntries(chapters.map(code => {
      const model = snapshot.models[code]
      return [code, model === null ? null
        : { ...fields(model, { version: count, effectiveUpdates: count }), a: numericMatrix(model.a), b: numericVector(model.b) }]
    })),
  }
}

