import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { fileURLToPath } from 'node:url'

const execute = promisify(execFile)
const observer = fileURLToPath(new URL('../../db/course_m1.py', import.meta.url))

async function courseCommand(args) {
  try {
    const { stdout } = await execute('python.exe', [observer, ...args], {
      windowsHide: true,
      timeout: 30_000,
      maxBuffer: 16_384,
    })
    return stdout
  } catch (error) {
    const safe = String(error.stderr ?? '').trim()
    throw new Error(safe.startsWith('Course ') ? safe : 'Course read-only observation failed')
  }
}

export async function verifyCourse(preflightPath) {
  await courseCommand(['check-preflight', preflightPath])
}

export async function observe({ learnerId, sessionId, itemId }) {
  return JSON.parse(await courseCommand(['observe', learnerId, sessionId, itemId]))
}
