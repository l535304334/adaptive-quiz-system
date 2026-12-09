import type { Chapter, QuestionType, createQuizApi } from './practice'

export type Difficulty = 'EASY' | 'MEDIUM' | 'HARD'
export type ReviewStatus = 'DRAFT' | 'APPROVED' | 'DISABLED'
export type Option = { key: string; text: string }

type QuestionWrite = {
  code: string
  chapterId: string
  type: QuestionType
  difficulty: Difficulty
  stem: string
  options: Option[]
  answerKeys: string[] | boolean
  explanation: string
  sourceRef: string
  reviewRef: string | null
  reviewStatus: ReviewStatus
}

export type AdminQuestion = QuestionWrite & {
  questionId: string
  revision: number
  createdAt: string
  updatedAt: string
}

type Page = { items: AdminQuestion[]; page: number; pageSize: number; total: number }
type RemovedFromPractice = { questionId: string; revision: number; status: 'DISABLED' }
export type Draft = Omit<QuestionWrite, 'answerKeys' | 'reviewRef'> & {
  selected: number[]
  reviewRef: string
}

const path = '/api/v1/admin/questions'
const stableId = /^[1-9][0-9]{0,18}$/
const optionKey = /^[A-Za-z0-9_-]+$/

function questionPath(id: string) {
  if (!stableId.test(id)) throw new Error('题目编号无效。')
  return path + '/' + id
}

export function createAdminQuestionsApi(api: ReturnType<typeof createQuizApi>, owner: string) {
  async function read<T>(url: string): Promise<T> {
    await api.confirmActor(owner)
    const value = await api.get<T>(url)
    await api.confirmActor(owner)
    return value
  }

  async function finish<T>(request: Promise<T>): Promise<T> {
    const value = await request
    await api.confirmActor(owner)
    return value
  }

  return {
    chapters: () => read<Chapter[]>('/api/v1/chapters'),
    list(page: number, chapter: string, status: ReviewStatus | '') {
      const query = new URLSearchParams({ page: String(page), pageSize: '10' })
      if (chapter) query.set('chapterId', chapter)
      if (status) query.set('status', status)
      return read<Page>(path + '?' + query)
    },
    detail: (id: string) => read<AdminQuestion>(questionPath(id)),
    create: (data: QuestionWrite) => finish(api.post<AdminQuestion>(path, JSON.stringify(data), undefined, owner)),
    update: (id: string, expectedRevision: number, data: QuestionWrite) => finish(
      api.put<AdminQuestion>(questionPath(id), JSON.stringify({ ...data, expectedRevision }), owner),
    ),
    disable: (id: string, expectedRevision: number) => finish(
      api.post<RemovedFromPractice>(questionPath(id) + '/disable', JSON.stringify({ expectedRevision }), undefined, owner),
    ),
  }
}

export function draftFrom(chapterId: string, question?: AdminQuestion): Draft {
  if (!question) {
    return {
      code: '', chapterId, type: 'SINGLE', difficulty: 'MEDIUM', stem: '',
      options: [{ key: 'A', text: '' }, { key: 'B', text: '' }],
      selected: [], explanation: '', sourceRef: '', reviewRef: '', reviewStatus: 'DRAFT',
    }
  }
  const {
    code, chapterId: storedChapter, type, difficulty, stem, options, answerKeys, explanation, sourceRef, reviewStatus,
  } = question
  const keys = typeof answerKeys === 'boolean' ? [String(answerKeys)] : answerKeys
  return {
    code, chapterId: storedChapter, type, difficulty, stem, options: options.map((option) => ({ ...option })),
    selected: keys.map((key) => options.findIndex((option) => option.key === key)),
    explanation, sourceRef, reviewRef: '', reviewStatus,
  }
}

export function questionPayload(draft: Draft): QuestionWrite {
  const { code, chapterId, type, difficulty, stem, options, selected, explanation, sourceRef, reviewStatus, reviewRef } = draft
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(code) || !stableId.test(chapterId) || !stem.trim()
      || !explanation.trim() || !sourceRef.trim()) {
    throw new Error('请检查题目编码、章节、题干、解析和来源。')
  }
  const keys = new Set(options.map((option) => option.key))
  if (options.length < 2 || keys.size !== options.length
      || options.some((option) => !optionKey.test(option.key) || !option.text.trim())) {
    throw new Error('选项编号要唯一，并填写每个选项的文字。')
  }
  const chosen = selected.map((index) => options[index]?.key)
  if (!chosen.length || type !== 'MULTIPLE' && chosen.length !== 1
      || new Set(chosen).size !== chosen.length || chosen.some((key) => key === undefined)) {
    throw new Error('请选择符合该题型的正确答案。')
  }
  if (type === 'TRUE_FALSE' && (keys.size !== 2 || !keys.has('true') || !keys.has('false'))) {
    throw new Error('判断题须有正确和错误两个选项。')
  }
  if (reviewStatus === 'APPROVED' && !reviewRef.trim()) {
    throw new Error('发布须填写新版本的审核编号。')
  }
  return {
    code, chapterId, type, difficulty, stem, options,
    answerKeys: type === 'TRUE_FALSE' ? chosen[0] === 'true' : chosen,
    explanation, sourceRef, reviewStatus, reviewRef: reviewStatus === 'APPROVED' ? reviewRef : null,
  }
}
