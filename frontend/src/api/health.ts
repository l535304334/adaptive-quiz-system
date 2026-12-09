export async function fetchHealth(): Promise<{ status: 'UP' }> {
  const response = await fetch('/api/v1/health', {
    headers: { Accept: 'application/json' },
    cache: 'no-store',
    signal: AbortSignal.timeout(5000),
  })
  if (!response.ok) {
    throw new Error(`Health request failed with HTTP ${response.status}`)
  }

  const body: unknown = await response.json()
  if (!isObject(body) || typeof body.requestId !== 'string' || !body.requestId.trim()
      || !isObject(body.data) || body.data.status !== 'UP') {
    throw new Error('Invalid health response')
  }

  return { status: 'UP' }
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}
