import assert from 'node:assert/strict'
import { mkdir, writeFile } from 'node:fs/promises'
import { join, isAbsolute } from 'node:path'
import { pathToFileURL } from 'node:url'
import { runCorrectionJourney } from './g5-correction-journey.mjs'

const [observer, playwright, edge, out, scenario] = process.argv.slice(2)
assert(process.argv.length <= 7 && [undefined, 'g5-mobile-correction'].includes(scenario), 'Unknown browser scenario')
assert([observer, playwright, edge, out].every(path => path && isAbsolute(path)), 'Use absolute M2 screenshot inputs')
const { verifyCourse } = await import(pathToFileURL(observer).href)
assert(await verifyCourse() !== false, 'Course preflight rejected the target')
const { chromium } = await import(pathToFileURL(playwright).href)
const interactiveRole = process.env.M2_INTERACTIVE_ROLE
assert([undefined, 'learner', 'admin'].includes(interactiveRole) && !(interactiveRole && scenario))
if (!interactiveRole) await mkdir(out)
const origin = 'http://127.0.0.1:18082'
const browser = await chromium.launch({ executablePath: edge, headless: !interactiveRole, args: ['--no-proxy-server'] })
const generated = []

async function capture(page, name) {
  await page.screenshot({ path: join(out, name + '.png'), fullPage: true, animations: 'disabled' })
  generated.push(name + '.png')
}

async function client(viewport) {
  const context = await browser.newContext({ viewport, serviceWorkers: 'block' })
  await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  const page = await context.newPage()
  page.setDefaultTimeout(12000)
  assert((await page.goto(origin, { waitUntil: 'domcontentloaded' }))?.ok())
  await page.getByRole('heading', { name: '登录', exact: true }).waitFor()
  return page
}

async function signIn(page, account, password) {
  await page.getByLabel('账号', { exact: true }).fill(account)
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.getByRole('button', { name: '退出', exact: true }).waitFor()
}

async function recordJourney() {
  const learner = await client({ width: 1180, height: 820 })
  await capture(learner, '01-sign-in')
  await signIn(learner, 'm2_learner_01', process.env.M2_LEARNER_01_PASSWORD)
  await learner.getByLabel('练习模式').waitFor()
  if (scenario === 'g5-mobile-correction') {
    await learner.setViewportSize({ width: 375, height: 800 })
    await learner.getByRole('button', { name: '学习记录', exact: true }).click()
    await learner.getByText('当前没有历史记录。', { exact: true }).waitFor()
    await learner.getByRole('button', { name: '练习', exact: true }).click()
    await runCorrectionJourney(learner, { chapterCode: 'DS02', chapterName: '线性表', difficulty: 'HARD',
      wrongOption: /合成选项 A/, correctOption: /合成选项 B/ })
    await capture(learner, 'g5-mobile-corrected-stats')
    await learner.getByRole('button', { name: '练习', exact: true }).click()
    await learner.setViewportSize({ width: 1180, height: 820 })
    await learner.getByLabel('练习模式').selectOption('SMART')
    await learner.getByLabel('目标题数').fill('2')
  }
  await capture(learner, '02-practice-modes')
  await learner.getByRole('button', { name: '开始两题练习' }).click()
  const issueResponse = learner.waitForResponse(response => response.request().method() === 'POST'
    && /^\/api\/v1\/practice\/sessions\/\d+\/items$/.test(new URL(response.url()).pathname))
  await learner.getByRole('button', { name: '获取第一题' }).click()
  const issued = (await (await issueResponse).json()).data.item
  assert(issued.itemId && issued.question.questionId)
  const prompt = learner.locator('legend')
  await prompt.waitFor()
  const promptText = await prompt.textContent()
  const resumedResponse = learner.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/practice/sessions/active')
  await learner.reload({ waitUntil: 'domcontentloaded' })
  const resumed = (await (await resumedResponse).json()).data.pendingItem
  assert.deepEqual(resumed, issued)
  await prompt.waitFor()
  assert.equal(await prompt.textContent(), promptText)
  assert.equal(await learner.getByText('正确答案', { exact: false }).count(), 0)
  await capture(learner, '03-pending-after-refresh')
  await learner.getByRole('radio', { name: /合成选项 B/ }).check()
  await learner.getByRole('button', { name: '提交答案' }).click()
  await learner.getByRole('heading', { name: '回答正确', exact: true }).waitFor()
  await capture(learner, '04-answer-feedback')
  await learner.getByRole('button', { name: '提前结束' }).click()
  await learner.getByText('本次练习已结束。', { exact: true }).waitFor()
  await learner.getByRole('button', { name: '学习记录', exact: true }).click()
  await learner.getByRole('button', { name: '章节统计', exact: true }).click()
  await learner.getByRole('table').waitFor()
  await capture(learner, '05-chapter-stats')
  await learner.setViewportSize({ width: 375, height: 800 })
  assert(await learner.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
  await capture(learner, '06-chapter-stats-mobile')

  const admin = await client({ width: 1180, height: 820 })
  await signIn(admin, 'm2_course_admin', process.env.M2_ADMIN_PASSWORD)
  await admin.getByRole('button', { name: /^查看题目 M2_FIX_/ }).first().waitFor()
  await capture(admin, '07-question-management')
  await writeFile(join(out, 'screenshots.json'), JSON.stringify({ status: 'PASS', instance: 'course-m2',
    source: origin, interaction: scenario === 'g5-mobile-correction'
      ? 'Authorized course browser run covering SPECIAL, WRONG and SMART, with 375px correction and exact refresh'
      : 'One authorized synthetic SMART session, exact pending item across reload, grading and end',
    files: generated }, null, 2) + '\n', { flag: 'wx' })
  console.log('M2 live browser PASS, exact resume and grading, ' + generated.length + ' screenshots')
}

try {
  if (interactiveRole) {
    const page = await client({ width: 1180, height: 820 })
    if (interactiveRole === 'admin') await signIn(page, 'm2_course_admin', process.env.M2_ADMIN_PASSWORD)
    else await signIn(page, 'm2_learner_01', process.env.M2_LEARNER_01_PASSWORD)
    console.log('M2 signed-in demo is ready. Close Edge to finish.')
    await page.waitForEvent('close', { timeout: 0 })
  } else {
    await recordJourney()
  }
} finally {
  await browser.close()
}
