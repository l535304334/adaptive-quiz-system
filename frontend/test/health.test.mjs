import assert from 'node:assert/strict'
import test from 'node:test'
import { fetchHealth } from '../src/api/health.ts'

test('requests the same-origin endpoint and accepts the public health contract', async (t) => {
  const fetch = t.mock.method(globalThis, 'fetch', async () => Response.json({
    data: { status: 'UP' },
    requestId: 'health-request',
  }))

  assert.deepEqual(await fetchHealth(), { status: 'UP' })
  assert.equal(fetch.mock.calls.length, 1)
  assert.equal(fetch.mock.calls[0].arguments[0], '/api/v1/health')
})

test('rejects an unsuccessful HTTP response', async (t) => {
  t.mock.method(globalThis, 'fetch', async () => new Response(null, { status: 503 }))
  await assert.rejects(fetchHealth(), /503/)
})

test('rejects a non-JSON response', async (t) => {
  t.mock.method(globalThis, 'fetch', async () => new Response('<html>'))
  await assert.rejects(fetchHealth(), SyntaxError)
})

test('rejects incomplete or malformed health data', async (t) => {
  for (const body of [null, { data: null }, { data: { status: 'UP' } }, {
    data: { status: 'DOWN' },
    requestId: 'health-request',
  }]) {
    const fetch = t.mock.method(globalThis, 'fetch', async () => Response.json(body))
    await assert.rejects(fetchHealth(), /Invalid health response/)
    fetch.mock.restore()
  }
})
