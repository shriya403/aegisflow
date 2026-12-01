import { mkdir } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { type Page, expect } from '@playwright/test'

const screenshotDir = new URL('../../docs/screenshots/', import.meta.url)

/** Refresh the checked-in visual record only when explicitly requested. */
export async function capture(page: Page, fileName: string) {
  if (process.env.AEGIS_SCREENSHOTS !== '1') return
  await mkdir(screenshotDir, { recursive: true })
  await page.evaluate(async () => {
    await document.fonts.ready
    window.scrollTo({ top: 0, behavior: 'instant' })
    document.querySelector('main')?.scrollTo({ top: 0, behavior: 'instant' })
  })
  await page.screenshot({
    path: fileURLToPath(new URL(fileName, screenshotDir)),
    animations: 'disabled',
    fullPage: false,
  })
}

export async function expectNoPageOverflow(page: Page) {
  await expect.poll(() => page.evaluate(() =>
    document.documentElement.scrollWidth - document.documentElement.clientWidth,
  ), { message: 'The layout should fit the viewport without horizontal page scrolling.' })
    .toBeLessThanOrEqual(1)
}

export async function enterDemo(page: Page) {
  await page.goto('/')
  const session = page.waitForResponse(response =>
    response.url().endsWith('/api/v1/auth/demo') && response.request().method() === 'POST',
  )
  await page.getByRole('button', { name: /try demo workspace/i }).click()
  expect((await session).ok(), 'The control plane should issue a real demo session.').toBe(true)
  await expect(page).toHaveURL(/#\/overview$/)
}

export async function readRun(page: Page, id: string): Promise<Run> {
  const response = await page.request.get(`/api/v1/executions/${id}`)
  expect(response.ok()).toBe(true)
  return response.json()
}

export type Run = {
  id: string
  status: string
  tasks: { node_id: string, status: string, attempt: number, worker_id: string | null }[]
  events: { kind: string, node_id: string | null }[]
}

/** Seed overview and investigation screens through the application's normal launch API. */
export async function launchTemplate(page: Page, name: string): Promise<string> {
  const response = await page.request.get('/api/v1/workflows')
  expect(response.ok()).toBe(true)
  const templates: { id: string, name: string }[] = await response.json()
  const template = templates.find(item => item.name === name)
  if (!template) throw new Error(`Demo workspace is missing the ${name} workflow`)
  const launched = await page.request.post(`/api/v1/workflows/${template.id}/run`, { data: {} })
  expect(launched.ok(), 'Template launch should create a durable execution.').toBe(true)
  const run: { id: string } = await launched.json()
  return run.id
}

export async function waitForSuccess(page: Page, id: string) {
  await expect.poll(async () => (await readRun(page, id)).status, {
    message: 'An independent worker should finish the execution.',
    timeout: 60_000, intervals: [300, 700, 1_500],
  }).toBe('SUCCEEDED')
  const run = await readRun(page, id)
  expect(run.tasks.some(task => task.attempt > 0 && task.worker_id !== null)).toBe(true)
  return run
}
