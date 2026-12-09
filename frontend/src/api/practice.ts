import { reactive } from 'vue'

type Actor = { userId: string; accountCode: string; role: 'LEARNER' | 'ADMIN' }
export type QuestionType = 'SINGLE' | 'MULTIPLE' | 'TRUE_FALSE'
export type Difficulty = 'EASY' | 'MEDIUM' | 'HARD'
export type Chapter = { chapterId: string; code: string; name: string }
export type PracticeMode = 'SMART' | 'SPECIAL' | 'WRONG'
export type PracticeStart = { targetCount: number } & (
  { mode: 'SMART' | 'WRONG' } | { mode: 'SPECIAL'; chapterCode: string; difficulty: Difficulty }
)
type SessionStatus = 'ACTIVE' | 'COMPLETED' | 'FINISHED' | 'EXHAUSTED'
type Progress = { sessionId: string; status: SessionStatus; targetCount: number; completedCount: number }
export type Feedback = {
  itemId: string; attemptId: string; selectedKeys: string[]; isCorrect: boolean
  correctKeys: string[]; explanation: string; submittedAt: string; progress: Progress
}
export type Question = {
  questionId: string; revision: number; type: QuestionType; stem: string
  options: { key: string; text: string }[]; chapterCode: string
  difficulty: Difficulty
}
type Item = {
  itemId: string; sessionId: string; sequenceNo: number; status: 'ISSUED'; issuedAt: string
  question: Question
}
type Session = Progress & {
  mode: PracticeMode; version: number; startedAt: string; endedAt: string | null
  pendingItem: Item | null; lastFeedback: Feedback | null
}
type Answer = { selectedKeys: string[] } | { answer: boolean }
type Command = { path: string; body: string; key: string }
type Recovery = { owner: string; sessionId: string | null; command: Command | null }
type Storage = Pick<globalThis.Storage, 'getItem' | 'setItem' | 'removeItem'>
type Csrf = { token: string; headerName: string }

const sessions = '/api/v1/practice/sessions'
const identityPath = '/api/v1/users/me'
const recoveryKey = 'quiz.practice.recovery.v1'
const idPattern = /^[1-9]\d*$/
const commandPath = /^\/api\/v1\/practice\/sessions(?:\/[1-9]\d*\/(?:end|items(?:\/[1-9]\d*\/(?:answers|skip))?))?$/

export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly requestId: string

  constructor(status: number, code: string, requestId: string) {
    super(code)
    this.status = status
    this.code = code
    this.requestId = requestId
  }
}

export function createQuizApi(fetcher: typeof fetch = fetch) {
  async function request<T>(path: string, method: 'GET' | 'POST' | 'PUT', headers: Record<string, string>,
                            body?: string): Promise<T> {
    const response = await fetcher(path, {
      method,
      headers: { Accept: 'application/json', ...headers },
      body,
      credentials: 'same-origin',
      cache: 'no-store',
      signal: AbortSignal.timeout(body === undefined && !path.startsWith(sessions) ? 5000 : 25000),
    })
    const result = await response.json()
    if (!response.ok) {
      throw new ApiError(response.status, result?.error?.code ?? '', result?.requestId ?? '')
    }
    if (!result || typeof result.requestId !== 'string' || !Object.hasOwn(result, 'data')) {
      throw new Error('Invalid API response')
    }
    return result.data as T
  }

  const get = <T>(path: string) => request<T>(path, 'GET', {})
  const csrf = () => get<Csrf>('/api/v1/auth/csrf')

  async function confirmActor(owner: string) {
    if ((await get<Actor>(identityPath)).userId !== owner) throw new ApiError(401, 'IDENTITY_CHANGED', '')
  }

  async function mutate<T>(method: 'POST' | 'PUT', path: string, body: string, key?: string, owner?: string) {
    const { headerName, token } = await csrf()
    if (owner) await confirmActor(owner)
    const headers: Record<string, string> = { 'Content-Type': 'application/json', [headerName]: token }
    if (key) headers['Idempotency-Key'] = key
    return request<T>(path, method, headers, body)
  }

  const post = <T>(path: string, body: string, key?: string, owner?: string) => mutate<T>('POST', path, body, key, owner)
  const put = <T>(path: string, body: string, owner?: string) => mutate<T>('PUT', path, body, undefined, owner)
  return { get, post, put, csrf, confirmActor }
}

export function answerPayload(type: QuestionType, keys: string[]): Answer | null {
  if (type === 'TRUE_FALSE') {
    return keys.length === 1 && (keys[0] === 'true' || keys[0] === 'false')
      ? { answer: keys[0] === 'true' }
      : null
  }
  return keys.length && (type === 'MULTIPLE' || keys.length === 1) ? { selectedKeys: [...keys] } : null
}

function readRecovery(storage: Storage): Recovery | null {
  const raw = storage.getItem(recoveryKey)
  if (!raw) return null
  let saved: Recovery | null
  try {
    saved = JSON.parse(raw) as Recovery | null
  } catch {
    return null
  }
  if (!saved || typeof saved.owner !== 'string' || !idPattern.test(saved.owner)) return null
  if (saved.sessionId !== null && (typeof saved.sessionId !== 'string' || !idPattern.test(saved.sessionId))) return null
  const command = saved.command
  if (command !== null && (!command || !commandPath.test(command.path)
      || !/^[A-Za-z0-9_-]{1,64}$/.test(command.key) || typeof command.body !== 'string')) return null
  return saved
}

const messages: Record<string, string> = {
  ACCOUNT_EXISTS: '该账号已注册，请登录或使用其他账号。',
  INVALID_ACCOUNT: '请检查账号格式和密码长度。',
  INVALID_CREDENTIALS: '账号或密码有误。',
  UNAUTHENTICATED: '会话已失效，请重新登录。',
  IDENTITY_CHANGED: '账号已在其他页面切换，请重新确认身份。',
  CSRF_INVALID: '安全令牌已失效，请重试。',
  FORBIDDEN: '当前账号没有执行此操作的权限。',
  RESOURCE_NOT_FOUND: '找不到该练习会话，请重新读取进度。',
  ACTIVE_SESSION_EXISTS: '已有进行中的练习，正在显示该会话。',
  SESSION_TERMINAL: '此练习已经结束，请重新读取进度。',
  ITEM_NOT_ISSUED: '这道题已处理，请重新读取进度。',
  IDEMPOTENCY_CONFLICT: '请求与先前操作不一致，请重新读取进度。',
  INVALID_ANSWER: '请选择有效的答案后再提交。',
  INSUFFICIENT_CANDIDATES: '可用题目不足，请减少目标题数或调整练习范围。',
  INVALID_SCOPE: '请检查练习模式、章节和难度。',
  NUMERICAL_FAILURE: '出题暂时失败，请稍后重试。',
  CANDIDATE_CHANGED: '可用题目已变化，请重试。',
  COMMAND_RETRYABLE: '服务暂时繁忙，请重试。',
  COMMAND_OUTCOME_UNKNOWN: '操作结果暂未确认，请重试原操作。',
}

export function createPractice(api: ReturnType<typeof createQuizApi>, storage: Storage) {
  const state = reactive({
    actor: null as Actor | null,
    session: null as Session | null,
    busy: false,
    hasPending: false,
    problem: '',
    notice: '',
  })
  let recovery: Recovery | null = null

  function save(next: Recovery | null) {
    if (next) storage.setItem(recoveryKey, JSON.stringify(next))
    else storage.removeItem(recoveryKey)
    recovery = next
    state.hasPending = next?.command != null
  }

  async function exclusively(operation: () => Promise<void>) {
    if (state.busy) return
    state.busy = true
    state.problem = ''
    state.notice = ''
    try {
      await operation()
    } catch (error) {
      if (error instanceof ApiError) {
        if (error.status === 401 && error.code !== 'INVALID_CREDENTIALS') {
          state.actor = null
          state.session = null
          state.hasPending = false
          if (error.code === 'IDENTITY_CHANGED') save(null)
        }
        const reference = /^[a-z0-9-]{1,64}$/i.test(error.requestId) ? '（请求编号 ' + error.requestId + '）' : ''
        state.problem = (messages[error.code] ?? '操作失败，请重试。') + reference
      } else {
        state.problem = state.hasPending
          ? '暂时无法确认操作结果。请重试原操作。'
          : '暂时无法完成操作。请检查连接或浏览器存储权限后重试。'
      }
    } finally {
      state.busy = false
    }
  }

  async function readSession() {
    if (state.actor?.role !== 'LEARNER' || !recovery) return
    let current = await api.get<Session | null>(sessions + '/active')
    if (!current && recovery.sessionId) {
      try {
        current = await api.get<Session>(sessions + '/' + recovery.sessionId)
      } catch (error) {
        if (!(error instanceof ApiError) || error.status !== 404) throw error
      }
    }
    await api.confirmActor(recovery.owner)
    state.session = current
    save({ ...recovery, sessionId: current?.sessionId ?? null })
  }

  async function setActor(actor: Actor) {
    state.actor = actor
    state.session = null
    const saved = readRecovery(storage)
    save(actor.role === 'LEARNER'
      ? (saved?.owner === actor.userId ? saved : { owner: actor.userId, sessionId: null, command: null })
      : null)
    await readSession()
  }

  function restore() {
    return exclusively(async () => {
      let actor: Actor
      try {
        actor = await api.get<Actor>(identityPath)
      } catch (error) {
        if (!(error instanceof ApiError) || error.status !== 401) throw error
        state.actor = null
        state.session = null
        state.hasPending = false
        return
      }
      await setActor(actor)
    })
  }

  function authenticate(action: 'login' | 'register', accountCode: string, password: string) {
    return exclusively(async () => {
      let actor: Actor
      try {
        actor = await api.post<Actor>('/api/v1/auth/' + action, JSON.stringify({ accountCode, password }))
      } catch (error) {
        if (action !== 'login' || (error instanceof ApiError && error.status < 500 && error.status !== 403)) {
          throw error
        }
        try {
          actor = await api.get<Actor>(identityPath)
          if (actor.accountCode !== accountCode) throw new ApiError(401, 'IDENTITY_CHANGED', '')
        } catch (confirmationError) {
          if (confirmationError instanceof ApiError && confirmationError.code === 'IDENTITY_CHANGED') {
            throw confirmationError
          }
          throw error
        }
      }
      if (action === 'register') {
        state.notice = '注册成功，请登录。'
        return
      }
      await api.csrf()
      await setActor(actor)
    })
  }

  function logout() {
    return exclusively(async () => {
      if (!state.actor) return
      await api.post('/api/v1/auth/logout', '{}', undefined, state.actor.userId)
      state.actor = null
      state.session = null
      save(null)
    })
  }

  async function sendPending() {
    if (!recovery?.command) return
    const { command, owner } = recovery
    let result: { sessionId?: string }
    try {
      result = await api.post<typeof result>(command.path, command.body, command.key, owner)
    } catch (error) {
      if (error instanceof ApiError && error.status >= 400 && error.status < 500
          && error.status !== 401 && error.status !== 408 && error.status !== 429 && error.code !== 'CSRF_INVALID') {
        save({ ...recovery, command: null })
        if (error.status === 409 || error.status === 404) await readSession()
      }
      throw error
    }
    const sessionId = command.path === sessions ? result.sessionId : command.path.split('/')[5]
    if (!sessionId || !idPattern.test(sessionId)) throw new Error('Invalid session ID')
    save({ ...recovery, sessionId })
    await readSession()
    save({ ...recovery, command: null })
  }

  function execute(path: string, payload: object) {
    return exclusively(async () => {
      if (!recovery || recovery.command || state.actor?.role !== 'LEARNER') return
      save({ ...recovery, command: { path, body: JSON.stringify(payload), key: crypto.randomUUID() } })
      await sendPending()
    })
  }

  function start(input: PracticeStart = { mode: 'SMART', targetCount: 2 }) {
    const { mode, targetCount } = input
    if (state.session?.status === 'ACTIVE') return
    if (!Number.isInteger(targetCount) || targetCount < 1 || targetCount > 120) {
      state.problem = '目标题数须为 1 到 120 的整数。'
      return
    }
    if (mode === 'SPECIAL') {
      const { chapterCode, difficulty } = input
      if (!/^DS0[1-8]$/.test(chapterCode) || !['EASY', 'MEDIUM', 'HARD'].includes(difficulty)) {
        state.problem = messages.INVALID_SCOPE
        return
      }
      return execute(sessions, { mode, scope: { chapterCode, difficulty }, targetCount })
    }
    return execute(sessions, { mode, scope: {}, targetCount })
  }

  function issue() {
    const session = state.session
    if (session?.status !== 'ACTIVE' || session.pendingItem) return
    return execute(sessions + '/' + session.sessionId + '/items', {})
  }

  function submit(answer: Answer) {
    const item = state.session?.pendingItem
    if (!item) return
    return execute(sessions + '/' + item.sessionId + '/items/' + item.itemId + '/answers', answer)
  }

  function skip() {
    const item = state.session?.pendingItem
    if (!item) return
    return execute(sessions + '/' + item.sessionId + '/items/' + item.itemId + '/skip', {})
  }

  function end() {
    const session = state.session
    if (session?.status !== 'ACTIVE') return
    return execute(sessions + '/' + session.sessionId + '/end', {})
  }

  function retry() {
    return exclusively(async () => {
      if (!recovery?.command || state.actor?.role !== 'LEARNER') return
      await readSession()
      await sendPending()
    })
  }

  return { state, restore, authenticate, logout, start, issue, submit, skip, end, retry }
}
