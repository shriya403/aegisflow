import { expect, test } from '@playwright/test'
import { enterDemo, launchTemplate, waitForSuccess } from './evidence'

test('a browser session receives durable worker events in order', async ({ page }) => {
  await enterDemo(page)
  // Subscribe before submission to exercise browser streaming and cookie authentication.
  const session = await page.evaluateHandle(() => {
    const stream = new EventSource('/api/v1/events/stream')
    const events: { id: number, run: string, node: string | null, kind: string }[] = []
    stream.addEventListener('execution', (event: MessageEvent<string>) => {
      const message: { run_id: string, node_id: string | null, kind: string } = JSON.parse(event.data)
      events.push({ id: Number(event.lastEventId), run: message.run_id, node: message.node_id, kind: message.kind })
    })
    return { stream, events }
  })
  try {
    const id = await launchTemplate(page, 'Data engineering ETL')
    const persisted = await waitForSuccess(page, id)
    await expect.poll(() => session.evaluate((s, id) =>
      s.events.some(event => event.run === id && event.node === null && event.kind === 'SUCCEEDED'), id),
    ).toBe(true)
    const delivered = await session.evaluate((s, id) => s.events.filter(event => event.run === id), id)
    const sequence = delivered.map(event => event.id)
    expect(sequence).toEqual([...new Set(sequence)].sort((a, b) => a - b))
    expect(delivered[0].kind).toBe('QUEUED')
    expect(persisted.events.map(event => event.kind)).toEqual(delivered.map(event => event.kind))
  } finally {
    await session.evaluate(s => s.stream.close())
    await session.dispose()
  }
})

test('mission control reconnects after its event stream closes', async ({ page }) => {
  const feed = '**/api/v1/events/stream'
  let interrupted = 0
  // A valid SSE response followed by EOF reproduces an interrupted connection.
  await page.route(feed, async route => {
    interrupted++
    await route.fulfill({ contentType: 'text/event-stream', body: 'retry: 1000\n\n' })
  })
  await enterDemo(page)
  await expect.poll(() => interrupted).toBeGreaterThan(0)
  await expect(page.getByText('Connecting', { exact: true })).toBeVisible()
  await page.unroute(feed)
  await expect(page.getByText('Live', { exact: true })).toBeVisible()
  const id = await launchTemplate(page, 'Order fulfillment')
  await expect(page.getByRole('link', { name: 'Inspect run' })).toHaveAttribute('href', `#/executions/${id}`)
})
