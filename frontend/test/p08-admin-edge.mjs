import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

const [playwright, edge, dist] = process.argv.slice(2)
if (!playwright || !edge || !dist) throw new Error('Usage: node test/p08-admin-edge.mjs <Playwright Core index.mjs> <Edge exe> <Vue build directory>')
const { chromium } = await import(pathToFileURL(resolve(playwright)).href)
const origin = 'http://127.0.0.1:5180'
const adminPath = '/api/v1/admin/questions'
const actor = { userId: '42', accountCode: 'admin_fixture', role: 'ADMIN' }
const chapter = { chapterId: '7', code: 'DS01', name: '绪论与复杂度' }
const initial = {
  questionId: '9', code: 'Q_01', chapterId: '7', type: 'SINGLE', difficulty: 'MEDIUM',
  stem: '样题初版', options: [{ key: 'A', text: '零' }, { key: 'B', text: '一' }], answerKeys: ['A'],
  explanation: '管理页专用解析', sourceRef: 'project-original:Q_01', reviewRef: null, reviewStatus: 'DRAFT',
  revision: 1, createdAt: '2026-11-29T00:00:00Z', updatedAt: '2026-11-29T00:00:00Z',
}
const questions = new Map([['9', initial]])
const writes = []
let owner = actor.userId
let switchOnDetail = false
let conflictPending = true
let filtered = false
let paginate = false
const browser = await chromium.launch({ executablePath: edge, headless: true, args: ['--no-proxy-server'] })
try {
  const context = await browser.newContext({ viewport: { width: 360, height: 780 } })
  await context.route('**/*', async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.origin !== origin) return route.abort()
    const path = url.pathname
    if (path === '/' || /^\/assets\/[A-Za-z0-9_.-]+\.(?:js|css)$/.test(path)) {
      const name = path === '/' ? 'index.html' : path.slice(1)
      const contentType = path === '/' ? 'text/html; charset=utf-8' : path.endsWith('.js') ? 'text/javascript' : 'text/css'
      return route.fulfill({ status: 200, contentType, body: await readFile(resolve(dist, name)) })
    }

    const json = (data, status = 200) => route.fulfill({ status, json: { data, requestId: 'fixture-request' } })
    const failure = (status, code) => route.fulfill({ status, json: { error: { code }, requestId: 'fixture-request' } })
    if (path === '/api/v1/users/me') return json({ ...actor, userId: owner })
    if (path === '/api/v1/auth/csrf') return json({ token: 'fixture-csrf', headerName: 'X-CSRF-TOKEN' })
    if (path === '/api/v1/chapters') return json([chapter])
    if (path === adminPath && request.method() === 'GET') {
      const queryChapter = url.searchParams.get('chapterId')
      const status = url.searchParams.get('status')
      filtered ||= queryChapter === chapter.chapterId && status === 'DRAFT'
      const items = Array.from(questions.values()).filter((question) =>
        (!queryChapter || question.chapterId === queryChapter) && (!status || question.reviewStatus === status),
      )
      const page = Number(url.searchParams.get('page') ?? 1)
      const pageSize = paginate ? 1 : 10
      return json({ items: items.sort((a, b) => Number(a.questionId) - Number(b.questionId))
        .slice((page - 1) * pageSize, page * pageSize), page, pageSize, total: items.length })
    }
    if (path === adminPath + '/9' && request.method() === 'GET') {
      if (switchOnDetail) owner = '17'
      return json(questions.get('9'))
    }
    if (request.method() !== 'GET' && path.startsWith(adminPath)) {
      assert.equal(request.headers()['x-csrf-token'], 'fixture-csrf')
      const body = request.postDataJSON()
      writes.push({ method: request.method(), path, body })
      if (path === adminPath && request.method() === 'POST') {
        assert.equal(body.answerKeys, false)
        questions.set('10', { ...body, questionId: '10', revision: 1 })
        return json(questions.get('10'), 201)
      }
      if (path === adminPath + '/9' && request.method() === 'PUT') {
        if (conflictPending) {
          conflictPending = false
          questions.set('9', { ...questions.get('9'), revision: 2 })
          return failure(409, 'REVISION_CONFLICT')
        }
        assert.equal(body.expectedRevision, 2)
        const { expectedRevision, ...data } = body
        questions.set('9', { ...questions.get('9'), ...data, revision: expectedRevision + 1 })
        return json(questions.get('9'))
      }
      if (path === adminPath + '/9/disable' && request.method() === 'POST') {
        assert.deepEqual(body, { expectedRevision: 3 })
        questions.set('9', { ...questions.get('9'), revision: 4, reviewStatus: 'DISABLED' })
        return json({ questionId: '9', revision: 4, status: 'DISABLED' })
      }
    }
    return failure(404, 'RESOURCE_NOT_FOUND')
  })
  const page = await context.newPage()
  page.setDefaultTimeout(8_000)
  const jsErrors = []
  page.on('pageerror', (error) => jsErrors.push(error.message))
  await page.goto(origin)
  const first = page.getByRole('button', { name: '查看题目 Q_01' })
  await first.waitFor()
  assert.equal(await page.getByText('管理页专用解析', { exact: true }).count(), 0)
  await page.getByRole('combobox', { name: /^章节/ }).selectOption('7')
  await page.getByRole('combobox', { name: /^状态/ }).selectOption('DRAFT')
  await page.getByRole('button', { name: '筛选', exact: true }).click()
  await first.click()
  await page.getByText('管理页专用解析', { exact: true }).waitFor()
  assert.equal(filtered, true)

  await page.getByRole('button', { name: '编辑题目' }).click()
  await page.getByLabel('题干', { exact: true }).fill('并发中的草稿')
  await page.getByRole('button', { name: '保存题目' }).click()
  await page.getByText(/题目版本已变更/).waitFor()
  assert.equal(await page.getByRole('button', { name: '保存题目' }).isDisabled(), true)
  assert.equal(writes.length, 1)
  assert.equal(writes[0].body.expectedRevision, 1)

  await page.getByRole('button', { name: '重新读取最新版本' }).click()
  await page.getByRole('button', { name: '编辑题目' }).click()
  await page.getByLabel('题干', { exact: true }).fill('样题修订版')
  await page.getByRole('button', { name: '保存题目' }).click()
  await page.getByText('已保存版本 3。').waitFor()
  paginate = true
  questions.set('8', { ...initial, questionId: '8', code: 'Q_FIRST' })
  const remaining = page.getByRole('button', { name: '查看题目 Q_FIRST' })
  await page.getByRole('button', { name: '筛选', exact: true }).click()
  await remaining.waitFor()
  await page.getByRole('button', { name: '下一页', exact: true }).click()
  await first.click()
  await page.getByRole('button', { name: '停用题目' }).click()
  await page.getByRole('button', { name: '确认停用' }).click()
  await page.getByText('题目已停用。').waitFor()
  await remaining.waitFor()
  assert.equal(await first.count(), 0)
  paginate = false

  await page.getByRole('button', { name: '新建题目' }).click()
  await page.getByLabel('题目编码').fill('Q-test')
  await page.getByRole('combobox', { name: /^题型/ }).selectOption('TRUE_FALSE')
  await page.getByLabel('题干', { exact: true }).fill('零是一个正整数。')
  await page.getByRole('radio', { name: '选项 2 是正确答案' }).check()
  await page.getByLabel('解析', { exact: true }).fill('零小于任意正整数。')
  await page.getByLabel('来源引用').fill('project-original:Q-test')
  await page.getByRole('button', { name: '保存题目' }).click()
  await page.getByText('已保存版本 1。').waitFor()
  assert.equal(questions.get('10').code, 'Q-test')
  assert.equal(writes.length, 4)
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)

  await page.getByRole('combobox', { name: /^状态/ }).selectOption('')
  await page.getByRole('button', { name: '筛选', exact: true }).click()
  switchOnDetail = true
  await first.click()
  await page.getByText(/账号已切换/).waitFor()
  assert.equal(await page.getByText('管理页专用解析', { exact: true }).count(), 0)
  assert.deepEqual(jsErrors, [])
  console.log('P08 admin Edge offline PASS: filters, version 409, reload, update, disable, last-page recovery, create, account switch, mobile')
} finally {
  await browser.close()
}
