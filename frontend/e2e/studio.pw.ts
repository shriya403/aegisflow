import { expect, test, type Page } from '@playwright/test'
import { capture, enterDemo, waitForSuccess } from './evidence'

async function connect(page: Page, from: string, to: string) {
  const source = page.locator(`.react-flow__node[data-id="${from}"] .react-flow__handle.source`)
  const target = page.locator(`.react-flow__node[data-id="${to}"] .react-flow__handle.target`)
  await source.scrollIntoViewIfNeeded()
  const start = await source.boundingBox(), end = await target.boundingBox()
  if (!start || !end) throw new Error(`Missing canvas handles on ${from} or ${to}`)
  await page.mouse.move(start.x + start.width / 2, start.y + start.height / 2)
  await page.mouse.down()
  try {
    await page.mouse.move(end.x + end.width / 2, end.y + end.height / 2, { steps: 18 })
  } finally {
    await page.mouse.up()
  }
}

test('create, validate, save, reload and execute an edited DAG', async ({ page }) => {
  await enterDemo(page)
  await page.goto('/#/studio')
  await expect(page.getByText('Version 1 loaded')).toBeVisible()
  await page.getByLabel('Choose workflow').selectOption({ label: 'Data engineering ETL' })
  await expect(page.getByLabel('Workflow name')).toHaveValue('Data engineering ETL')
  await expect(page.locator('.react-flow__node')).toHaveCount(6)
  await capture(page, '03_workflow_studio.png')

  const badGraph = {
    name: 'Invalid cyclic import', nodes: [{ id: 'a', type: 'START' }, { id: 'b', type: 'END' }],
    edges: [{ from: 'a', to: 'b' }, { from: 'b', to: 'a' }],
  }
  await page.locator('input[type=file]').setInputFiles({
    name: 'invalid.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(badGraph)),
  })
  await expect(page.getByRole('alert')).toContainText(/cycle/i)
  await expect(page.getByLabel('Workflow name')).toHaveValue('Data engineering ETL')

  await page.getByRole('button', { name: 'New', exact: true }).click()
  await page.getByLabel('Workflow name').fill('Browser acceptance pipeline')
  await page.getByRole('button', { name: 'End', exact: true }).click()
  await expect(page.locator('.react-flow__node')).toHaveCount(2)
  await page.getByRole('button', { name: 'Undo', exact: true }).click()
  await expect(page.locator('.react-flow__node')).toHaveCount(1)
  await page.getByRole('button', { name: 'Redo', exact: true }).click()
  await expect(page.locator('.react-flow__node')).toHaveCount(2)
  await page.getByRole('button', { name: 'Auto-layout', exact: true }).click()
  await connect(page, 'start', 'end_1')
  await expect(page.locator('.react-flow__edge')).toHaveCount(1)
  await connect(page, 'end_1', 'start')
  await expect(page.getByRole('alert')).toContainText(/cycle/i)
  await expect(page.locator('.react-flow__edge')).toHaveCount(1)
  await page.getByRole('button', { name: 'Validate', exact: true }).click()
  await expect(page.getByText('Valid DAG · 2 parallel layers')).toBeVisible()
  await page.getByRole('button', { name: 'Save version', exact: true }).click()
  await expect(page.getByText('Saved version 1')).toBeVisible()

  await page.reload()
  await expect(page.getByText('Version 1 loaded')).toBeVisible()
  const chooser = page.getByRole('combobox', { name: 'Choose workflow' })
  await chooser.selectOption({ label: 'Browser acceptance pipeline' })
  await expect(page.getByLabel('Workflow name')).toHaveValue('Browser acceptance pipeline')
  await expect(page.locator('.react-flow__edge')).toHaveCount(1)
  await page.getByRole('button', { name: 'Save & execute', exact: true }).click()
  await expect(page).toHaveURL(/#\/executions\/[0-9a-f-]{36}$/)
  const runId = page.url().split('/').pop()!
  const run = await waitForSuccess(page, runId)
  expect(run.tasks.map(task => task.node_id).sort()).toEqual(['end_1', 'start'])
  expect(run.events.filter(event => event.kind === 'SUCCEEDED' && event.node_id !== null)
    .map(event => event.node_id)).toEqual(['start', 'end_1'])
})
