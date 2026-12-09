// Real Edge (desktop + 375px mobile) G5 end-to-end acceptance against real 120-question quiz_course_formal.
import assert from 'node:assert/strict'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { isAbsolute, join } from 'node:path'
import { pathToFileURL } from 'node:url'

const [origin, playwrightPath, edgePath, releaseJsonPath, outDir, receiptPath] = process.argv.slice(2)
assert([origin, playwrightPath, edgePath, releaseJsonPath, outDir, receiptPath].every(Boolean), 'Missing arguments')
assert([playwrightPath, edgePath, releaseJsonPath, outDir, receiptPath].every(isAbsolute), 'Use absolute paths')

const learnerCode = process.env.G5_LEARNER_CODE
const learnerPassword = process.env.G5_LEARNER_PASSWORD
const adminCode = process.env.G5_ADMIN_CODE
const adminPassword = process.env.G5_ADMIN_PASSWORD
assert(learnerCode && learnerPassword && adminCode && adminPassword, 'Missing G5 credentials in env')

const releaseData = JSON.parse(await readFile(releaseJsonPath, 'utf8'))
const byStem = new Map(releaseData.questions.map(q => [q.stem, q]))
assert.equal(byStem.size, 120, 'Expected 120 formal questions')

const { chromium } = await import(pathToFileURL(playwrightPath).href)
await mkdir(outDir, { recursive: true })

const practicePath = '/api/v1/practice/sessions'
const screenshots = []
const verifiedSteps = []

function button(page, name) {
  return page.getByRole('button', { name, exact: true })
}

async function capture(page, name) {
  const filename = name + '.png'
  await page.screenshot({ path: join(outDir, filename), fullPage: true, animations: 'disabled' })
  screenshots.push(filename)
}

async function captureResponse(page, method, pathPattern, action) {
  const wait = page.waitForResponse(reply => reply.request().method() === method
    && (typeof pathPattern === 'string'
      ? new URL(reply.url()).pathname === pathPattern
      : pathPattern.test(new URL(reply.url()).pathname)))
  const [reply] = await Promise.all([wait, action()])
  assert(reply.ok(), `Unexpected HTTP ${reply.status()} for ${method} ${reply.url()}`)
  return (await reply.json()).data
}

async function reloadReadOnly(page, visibleLocator) {
  let writes = 0
  const onReq = req => {
    if (req.method() !== 'GET' && new URL(req.url()).pathname.startsWith(practicePath)) writes += 1
  }
  page.on('request', onReq)
  try {
    const active = await captureResponse(page, 'GET', practicePath + '/active', () => page.reload({ waitUntil: 'domcontentloaded' }))
    await visibleLocator.waitFor()
    assert.equal(writes, 0, 'Reload triggered a practice write')
    return active
  } finally {
    page.off('request', onReq)
  }
}

function assertPublicItem(item) {
  assert.deepEqual(Object.keys(item).sort(), ['issuedAt', 'itemId', 'question', 'sequenceNo', 'sessionId', 'status'])
  assert.deepEqual(Object.keys(item.question).sort(),
    ['chapterCode', 'difficulty', 'options', 'questionId', 'revision', 'stem', 'type'])
  for (const opt of item.question.options) assert.deepEqual(Object.keys(opt).sort(), ['key', 'text'])
}

async function chooseAndSubmit(page, item, wantCorrect, useKeyboardForSingle = false) {
  const meta = byStem.get(item.question.stem)
  assert(meta, 'Unknown formal question stem: ' + item.question.stem)
  assert.equal(await page.getByText('正确答案', { exact: false }).count(), 0, 'Pre-submit answer leaked in UI')

  const submitBtn = button(page, '提交答案')
  const submitPath = `${practicePath}/${item.sessionId}/items/${item.itemId}/answers`

  if (meta.type === 'SINGLE') {
    const correctKey = meta.answer[0]
    const targetKey = wantCorrect ? correctKey : meta.options.find(o => o.key !== correctKey).key
    const input = page.locator('label.option').filter({
      has: page.locator('span.option-key', { hasText: new RegExp(`^${targetKey}$`) }),
    }).locator('input[type="radio"]')
    if (useKeyboardForSingle) {
      await page.getByText('正在恢复登录状态…').waitFor({ state: 'detached' })
      await page.getByText('正在处理…').waitFor({ state: 'detached' })
      await input.waitFor({ state: 'visible' })
      const handle = await input.elementHandle()
      await page.waitForFunction(el => !el.disabled && !el.closest('fieldset')?.disabled, handle)
      await input.focus()
      await page.waitForFunction(el => document.activeElement === el, handle)
      await page.keyboard.press('Space')
      assert.equal(await input.isChecked(), true, `Keyboard Space did not check option ${targetKey}`)
      // Tab until submit button is focused (max 8 tabs across remaining options)
      let focusedSubmit = false
      for (let t = 0; t < 8; t++) {
        await page.keyboard.press('Tab')
        if (await submitBtn.evaluate(n => n === document.activeElement)) { focusedSubmit = true; break }
      }
      assert(focusedSubmit, 'Keyboard Tab did not reach submit button')
      const res = await captureResponse(page, 'POST', submitPath, () => page.keyboard.press('Enter'))
      assert.equal(res.isCorrect, wantCorrect, `Unexpected grading isCorrect=${res.isCorrect} expected=${wantCorrect} for ${meta.code}`)
      return res
    }
    await input.check()
    const res = await captureResponse(page, 'POST', submitPath, () => submitBtn.click())
    assert.equal(res.isCorrect, wantCorrect, `Unexpected click grading isCorrect=${res.isCorrect} expected=${wantCorrect} for ${meta.code}`)
    return res
  }

  if (meta.type === 'MULTIPLE') {
    const targetKeys = wantCorrect ? meta.answer : [meta.options.find(o => !meta.answer.includes(o.key))?.key ?? meta.options[0].key]
    for (const k of targetKeys) {
      const box = page.locator('label.option').filter({
        has: page.locator('span.option-key', { hasText: new RegExp(`^${k}$`) }),
      }).locator('input[type="checkbox"]')
      await box.check()
    }
    const res = await captureResponse(page, 'POST', submitPath, () => submitBtn.click())
    assert.equal(res.isCorrect, wantCorrect)
    return res
  }

  // TRUE_FALSE
  const expectedBool = meta.answer === true
  const targetBool = wantCorrect ? expectedBool : !expectedBool
  const labelText = targetBool ? '正确' : '错误'
  const radio = page.locator('label.option').filter({ hasText: labelText }).locator('input[type="radio"]')
  await radio.check()
  const res = await captureResponse(page, 'POST', submitPath, () => submitBtn.click())
  assert.equal(res.isCorrect, wantCorrect)
  return res
}

const browser = await chromium.launch({ executablePath: edgePath, headless: true, args: ['--no-proxy-server'] })
const report = {
  status: 'FAIL',
  scope: 'REAL_EDGE_FORMAL_120_END_TO_END',
  origin,
  browserVersion: browser.version(),
  screenshots,
  verifiedSteps,
}

try {
  // === Learner context (starts at 375x800 mobile) ===
  const learnerCtx = await browser.newContext({ viewport: { width: 375, height: 800 }, serviceWorkers: 'block' })
  await learnerCtx.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  const page = await learnerCtx.newPage()
  page.setDefaultTimeout(15_000)

  assert((await page.goto(origin, { waitUntil: 'domcontentloaded' }))?.ok())
  await page.getByRole('heading', { name: '登录', exact: true }).waitFor()

  // Register new isolated formal learner via real UI
  await button(page, '注册新账号').click()
  await page.getByRole('heading', { name: '注册学习者账号', exact: true }).waitFor()
  await page.getByLabel('账号', { exact: true }).fill(learnerCode)
  await page.getByLabel('密码', { exact: true }).fill(learnerPassword)
  await captureResponse(page, 'POST', '/api/v1/auth/register', () => button(page, '注册').click())
  await page.getByRole('heading', { name: '登录', exact: true }).waitFor()
  await capture(page, '01-formal-registered-signin')

  // Explicit login
  await page.getByLabel('账号', { exact: true }).fill(learnerCode)
  await page.getByLabel('密码', { exact: true }).fill(learnerPassword)
  await captureResponse(page, 'POST', '/api/v1/auth/login', () => button(page, '登录').click())
  await button(page, '退出').waitFor()
  verifiedSteps.push('ui-register-and-explicit-login')

  // Check empty history state on 375px
  await button(page, '学习记录').click()
  await page.getByText('当前没有历史记录。', { exact: true }).waitFor()
  await button(page, '练习').click()

  // Mobile 375px SPECIAL (DS02 EASY) -> wrong via keyboard -> reload -> 2nd item SKIP -> END
  await page.getByLabel('练习模式').selectOption('SPECIAL')
  await page.getByLabel('章节').selectOption('DS02')
  await page.getByLabel('难度').selectOption('EASY')
  await page.getByLabel('目标题数').fill('2')
  await captureResponse(page, 'POST', practicePath, () => button(page, '开始练习').click())

  const m1Data = await captureResponse(page, 'POST', /^\/api\/v1\/practice\/sessions\/\d+\/items$/, () => button(page, '获取第一题').click())
  assert.equal(m1Data.kind, 'ITEM')
  assertPublicItem(m1Data.item)
  assert.equal(m1Data.item.question.chapterCode, 'DS02')
  assert.equal(m1Data.item.question.difficulty, 'EASY')
  await page.locator('legend').waitFor()

  await chooseAndSubmit(page, m1Data.item, false, true)
  const incorrectHeading = page.getByRole('heading', { name: '回答错误', exact: true })
  await incorrectHeading.waitFor()
  assert.equal(await page.evaluate(() => document.activeElement?.id), 'practice-heading', 'Focus did not move to practice-heading')
  assert.equal(await page.getByRole('progressbar', { name: '已完成题数' }).getAttribute('value'), '1')
  verifiedSteps.push('mobile-375px-special-keyboard-wrong-and-focus')

  const specialReloaded = await reloadReadOnly(page, incorrectHeading)
  assert.equal(specialReloaded.mode, 'SPECIAL')
  assert.equal(specialReloaded.completedCount, 1)
  assert.equal(specialReloaded.lastFeedback.itemId, m1Data.item.itemId)

  const m2Data = await captureResponse(page, 'POST', /^\/api\/v1\/practice\/sessions\/\d+\/items$/, () => button(page, '下一题').click())
  assert.notEqual(m2Data.item.question.questionId, m1Data.item.question.questionId)
  assertPublicItem(m2Data.item)
  await page.locator('legend').waitFor()
  assert.equal(await page.getByText('正确答案', { exact: false }).count(), 0)

  const afterSkip = await captureResponse(page, 'POST', `${practicePath}/${m2Data.item.sessionId}/items/${m2Data.item.itemId}/skip`, () => button(page, '跳过本题').click())
  assert.equal(afterSkip.pendingItem, null)
  assert.equal(afterSkip.completedCount, 1)

  const afterEnd = await captureResponse(page, 'POST', `${practicePath}/${m2Data.item.sessionId}/end`, () => button(page, '提前结束').click())
  assert.equal(afterEnd.status, 'FINISHED')
  await page.getByText('本次练习已结束。', { exact: true }).waitFor()
  verifiedSteps.push('mobile-375px-skip-and-end')

  // Check mistakes list shows exact formal question
  await button(page, '学习记录').click()
  await button(page, '错题本').click()
  const missedRow = page.getByRole('listitem').filter({ hasText: m1Data.item.question.stem })
  await missedRow.getByText('回答错误，查看反馈', { exact: true }).waitFor()

  // Switch to WRONG mode -> issue exact missed formal question -> read-only reload -> correct via keyboard
  await button(page, '练习').click()
  await page.getByLabel('练习模式').selectOption('WRONG')
  await page.getByLabel('目标题数').fill('1')
  await captureResponse(page, 'POST', practicePath, () => button(page, '开始练习').click())

  const w1Data = await captureResponse(page, 'POST', /^\/api\/v1\/practice\/sessions\/\d+\/items$/, () => button(page, '获取第一题').click())
  assert.equal(w1Data.item.question.questionId, m1Data.item.question.questionId)
  assert.equal(w1Data.item.question.revision, m1Data.item.question.revision)
  assertPublicItem(w1Data.item)
  await page.locator('legend').waitFor()
  await page.getByText('正在处理…').waitFor({ state: 'detached' })

  const wrongReloaded = await reloadReadOnly(page, page.getByText('第 1 题 · ' + m1Data.item.question.stem, { exact: true }))
  assert.equal(wrongReloaded.mode, 'WRONG')
  assert.deepEqual(wrongReloaded.pendingItem, w1Data.item)

  await chooseAndSubmit(page, w1Data.item, true, true)
  await page.getByRole('heading', { name: '回答正确', exact: true }).waitFor()
  await page.getByText('本次练习完成。', { exact: true }).waitFor()
  await capture(page, '02-formal-mobile-wrong-corrected')
  verifiedSteps.push('mobile-375px-wrong-reload-and-keyboard-correction')

  // Verify history, empty mistakes, and DS02 chapter stats (2/1/50%/3/1) + no horizontal overflow
  await button(page, '学习记录').click()
  const skippedRow = page.getByRole('listitem').filter({ hasText: m2Data.item.question.stem })
  await skippedRow.getByText('已跳过', { exact: false }).waitFor()
  assert.equal(await skippedRow.getByText('查看反馈', { exact: false }).count(), 0)
  await button(page, '错题本').click()
  await page.getByText('当前没有活跃错题。', { exact: true }).waitFor()
  await button(page, '章节统计').click()
  const ds02Row = page.getByRole('row').filter({ has: page.getByRole('rowheader', { name: '线性表', exact: true }) })
  await ds02Row.waitFor()
  assert.deepEqual(await ds02Row.getByRole('cell').allTextContents(), ['2', '1', '50%', '3', '1'])
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), '375px horizontal overflow detected')
  await capture(page, '03-formal-mobile-375px-stats')
  verifiedSteps.push('mobile-375px-history-mistakes-stats-no-overflow')

  // === Desktop 1180x820 SMART 2-question real LinUCB journey ===
  await page.setViewportSize({ width: 1180, height: 820 })
  await button(page, '练习').click()
  await page.getByLabel('练习模式').selectOption('SMART')
  await page.getByLabel('目标题数').fill('2')
  await captureResponse(page, 'POST', practicePath, () => button(page, '开始两题练习').click())

  const s1Data = await captureResponse(page, 'POST', /^\/api\/v1\/practice\/sessions\/\d+\/items$/, () => button(page, '获取第一题').click())
  assertPublicItem(s1Data.item)
  await page.locator('legend').waitFor()
  await page.getByText('正在处理…').waitFor({ state: 'detached' })
  const s1Prompt = await page.locator('legend').textContent()
  const s1Reload = await reloadReadOnly(page, page.locator('legend'))
  assert.deepEqual(s1Reload.pendingItem, s1Data.item)
  assert.equal(await page.locator('legend').textContent(), s1Prompt)
  assert.equal(await page.getByText('正确答案', { exact: false }).count(), 0)
  await capture(page, '04-formal-desktop-smart-pending-refresh')

  await chooseAndSubmit(page, s1Data.item, true, false)
  await page.getByRole('heading', { name: '回答正确', exact: true }).waitFor()
  await capture(page, '05-formal-desktop-smart-feedback')

  const s2Data = await captureResponse(page, 'POST', /^\/api\/v1\/practice\/sessions\/\d+\/items$/, () => button(page, '下一题').click())
  assert.notEqual(s2Data.item.question.questionId, s1Data.item.question.questionId)
  assertPublicItem(s2Data.item)
  await page.locator('legend').waitFor()
  await page.getByText('正在处理…').waitFor({ state: 'detached' })
  await chooseAndSubmit(page, s2Data.item, true, false)
  await page.getByText('本次练习完成。', { exact: true }).waitFor()
  await capture(page, '06-formal-desktop-smart-completed')

  await button(page, '学习记录').click()
  await button(page, '章节统计').click()
  await page.getByRole('table').waitFor()
  await capture(page, '07-formal-desktop-chapter-stats')
  verifiedSteps.push('desktop-1180px-smart-2q-refresh-grading-stats')

  await learnerCtx.close()

  // === Admin read-only verification on real 120-question formal bank ===
  const adminCtx = await browser.newContext({ viewport: { width: 1180, height: 820 }, serviceWorkers: 'block' })
  await adminCtx.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  const adminPage = await adminCtx.newPage()
  adminPage.setDefaultTimeout(15_000)
  assert((await adminPage.goto(origin, { waitUntil: 'domcontentloaded' }))?.ok())
  await adminPage.getByLabel('账号', { exact: true }).fill(adminCode)
  await adminPage.getByLabel('密码', { exact: true }).fill(adminPassword)
  await captureResponse(adminPage, 'POST', '/api/v1/auth/login', () => button(adminPage, '登录').click())
  await adminPage.getByRole('button', { name: /^查看题目 FORMAL_DS/ }).first().waitFor()
  await adminPage.getByRole('button', { name: /^查看题目 FORMAL_DS/ }).first().click()
  await adminPage.getByText('解析', { exact: false }).first().waitFor()
  await capture(adminPage, '08-formal-desktop-admin-120-bank')
  verifiedSteps.push('desktop-1180px-admin-readonly-120-bank')
  await adminCtx.close()

  report.status = 'PASS'
  console.log(JSON.stringify({ status: 'PASS', screenshots: screenshots.length, steps: verifiedSteps.length }))
} catch (err) {
  report.failure = String(err?.stack || err?.message || err)
  console.error(report.failure)
  process.exitCode = 1
} finally {
  await browser.close()
  await writeFile(receiptPath, JSON.stringify(report, null, 2) + '\n', 'utf8')
}
