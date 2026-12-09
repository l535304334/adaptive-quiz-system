import assert from 'node:assert/strict'

const practice = '/api/v1/practice/sessions'

function button(page, name) {
  return page.getByRole('button', { name, exact: true })
}

async function captureResponse(page, method, path, action) {
  const response = page.waitForResponse(reply => reply.request().method() === method
    && (typeof path === 'string' ? new URL(reply.url()).pathname === path : path.test(new URL(reply.url()).pathname)))
  const [reply] = await Promise.all([response, action()])
  assert(reply.ok(), 'Unexpected status during the browser journey: ' + reply.status())
  return (await reply.json()).data
}

async function reloadReadOnly(page, visible) {
  let writes = 0
  const track = request => {
    if (request.method() !== 'GET' && new URL(request.url()).pathname.startsWith(practice)) writes += 1
  }
  page.on('request', track)
  try {
    const recovered = await captureResponse(page, 'GET', practice + '/active', () => page.reload())
    await visible.waitFor()
    assert.equal(writes, 0, 'Refresh sent a practice write')
    return recovered
  } finally {
    page.off('request', track)
  }
}

export async function runCorrectionJourney(page, { chapterCode, difficulty, wrongOption, correctOption, chapterName }) {
  const mode = page.getByLabel('练习模式')
  const count = page.getByLabel('目标题数')
  const progress = page.getByRole('progressbar', { name: '已完成题数' })
  const submit = button(page, '提交答案')
  const incorrect = page.getByRole('heading', { name: '回答错误', exact: true })
  const correct = page.getByRole('heading', { name: '回答正确', exact: true })

  async function issue(name) {
    const result = await captureResponse(page, 'POST', /^\/api\/v1\/practice\/sessions\/\d+\/items$/,
      () => button(page, name).click())
    assert.equal(result.kind, 'ITEM')
    assert.deepEqual(Object.keys(result.item).sort(), ['issuedAt', 'itemId', 'question', 'sequenceNo', 'sessionId', 'status'])
    assert.deepEqual(Object.keys(result.item.question).sort(),
      ['chapterCode', 'difficulty', 'options', 'questionId', 'revision', 'stem', 'type'])
    for (const option of result.item.question.options) {
      assert.deepEqual(Object.keys(option).sort(), ['key', 'text'])
    }
    await page.locator('legend').waitFor()
    return result.item
  }

  async function answer(item, optionName, isCorrect) {
    const option = page.getByRole('radio', { name: optionName })
    await option.focus()
    await page.keyboard.press('Space')
    assert.equal(await option.isChecked(), true)
    await page.keyboard.press('Tab')
    assert(await submit.evaluate(node => node === document.activeElement))
    const path = practice + '/' + item.sessionId + '/items/' + item.itemId + '/answers'
    const result = await captureResponse(page, 'POST', path, () => page.keyboard.press('Enter'))
    assert.equal(result.itemId, item.itemId)
    assert.equal(result.isCorrect, isCorrect)
    await (isCorrect ? correct : incorrect).waitFor()
    assert.equal(await page.evaluate(() => document.activeElement?.id), 'practice-heading')
  }

  async function sessionCommand(name, path) {
    const result = await captureResponse(page, 'POST', path, () => button(page, name).click())
    assert.equal(result.pendingItem, null)
    assert.equal(result.lastFeedback, null)
    assert.equal(result.completedCount, 1)
  }

  await mode.selectOption('SPECIAL')
  await page.getByLabel('章节').selectOption(chapterCode)
  await page.getByLabel('难度').selectOption(difficulty)
  await count.fill('2')
  await button(page, '开始练习').click()
  const missed = await issue('获取第一题')
  assert.equal(missed.question.chapterCode, chapterCode)
  assert.equal(missed.question.difficulty, difficulty)
  assert.equal(await page.getByText('正确答案', { exact: false }).count(), 0)
  await answer(missed, wrongOption, false)
  assert.equal(await progress.getAttribute('value'), '1')
  const special = await reloadReadOnly(page, incorrect)
  assert.equal(special.mode, 'SPECIAL')
  assert.equal(special.completedCount, 1)
  assert.equal(special.lastFeedback.itemId, missed.itemId)

  const skipped = await issue('下一题')
  assert.notEqual(skipped.question.questionId, missed.question.questionId)
  assert.equal(skipped.question.chapterCode, chapterCode)
  assert.equal(skipped.question.difficulty, difficulty)
  assert.equal(await page.getByText('正确答案', { exact: false }).count(), 0)
  await sessionCommand('跳过本题', practice + '/' + skipped.sessionId + '/items/' + skipped.itemId + '/skip')
  await button(page, '下一题').waitFor()
  await incorrect.waitFor()
  assert.equal(await page.getByText('正确答案', { exact: false }).count(), 1)
  assert.equal(await progress.getAttribute('value'), '1')
  await sessionCommand('提前结束', practice + '/' + skipped.sessionId + '/end')
  await page.getByText('本次练习已结束。', { exact: true }).waitFor()

  await button(page, '学习记录').click()
  await button(page, '错题本').click()
  const missedRow = page.getByRole('listitem').filter({ hasText: missed.question.stem })
  await missedRow.getByText('回答错误，查看反馈', { exact: true }).waitFor()
  assert.equal(await missedRow.locator('p.muted').innerText(), chapterCode + ' · 修订 ' + missed.question.revision)

  await button(page, '练习').click()
  await mode.selectOption('WRONG')
  await count.fill('1')
  await button(page, '开始练习').click()
  const correction = await issue('获取第一题')
  assert.equal(correction.question.questionId, missed.question.questionId)
  assert.equal(correction.question.revision, missed.question.revision)
  assert.notEqual(correction.itemId, missed.itemId)
  const wrong = await reloadReadOnly(page, page.getByText('第 1 题 · ' + missed.question.stem, { exact: true }))
  assert.equal(wrong.mode, 'WRONG')
  assert.deepEqual(wrong.pendingItem, correction)
  assert.equal(await page.getByText('正确答案', { exact: false }).count(), 0)
  await answer(correction, correctOption, true)
  await page.getByText('本次练习完成。', { exact: true }).waitFor()
  assert.equal(await progress.getAttribute('value'), '1')

  await button(page, '学习记录').click()
  const skippedRow = page.getByRole('listitem').filter({ hasText: skipped.question.stem })
  await skippedRow.getByText('已跳过', { exact: false }).waitFor()
  assert.equal(await skippedRow.getByText('查看反馈', { exact: false }).count(), 0)
  await page.getByText('回答错误，查看反馈', { exact: true }).waitFor()
  await page.getByText('回答正确，查看反馈', { exact: true }).waitFor()
  await button(page, '错题本').click()
  await page.getByText('当前没有活跃错题。', { exact: true }).waitFor()
  await button(page, '章节统计').click()
  const stats = page.getByRole('row').filter({ has: page.getByRole('rowheader', { name: chapterName, exact: true }) })
  await stats.waitFor()
  assert.deepEqual(await stats.getByRole('cell').allTextContents(), ['2', '1', '50%', '3', '1'])
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
}
