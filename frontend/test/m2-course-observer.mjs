import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { fileURLToPath } from 'node:url'

const exec = promisify(execFile)
const script = fileURLToPath(new URL('../../db/course_m2.py', import.meta.url))

async function command(args) {
  const cleanEnv = Object.fromEntries(Object.entries(process.env).filter(([name]) => !name.startsWith('M2_')))
  try {
    const result = await exec('python.exe', [script, ...args], { env: cleanEnv, windowsHide: true, timeout: 30_000 })
    return result.stdout
  } catch (error) {
    const detail = String(error.stderr ?? '').trim()
    throw new Error(detail.startsWith('M2 ') ? detail : 'M2 course observation could not be verified')
  }
}

export async function verifyCourse(path = process.env.M2_EVIDENCE_PREFLIGHT) {
  if (!path) throw new Error('M2 pinned preflight is required')
  await command(['check', path])
}

export async function observe({ learnerId, sessionId, itemId }) {
  return JSON.parse(await command(['observe', String(learnerId), String(sessionId), String(itemId)]))
}
