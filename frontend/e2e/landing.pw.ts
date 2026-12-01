import { test, expect } from '@playwright/test'
import { capture, expectNoPageOverflow } from './evidence'

const dimensions = [
  { name: 'desktop', width: 1920, height: 1080 },
  { name: 'laptop', width: 1440, height: 900 },
  { name: 'tablet', width: 820, height: 1180 },
  { name: 'mobile', width: 390, height: 844 },
]

for (const { name, width, height } of dimensions) {
  test(`welcome page fits the ${name} viewport`, async ({ page }) => {
    await page.setViewportSize({ width, height })
    const exceptions: Error[] = []
    page.on('pageerror', error => exceptions.push(error))
    await page.goto('/')
    await expect(page.getByRole('heading', { level: 1 })).toContainText(/orchestrate\s*complexity/i)
    await expect(page.getByRole('button', { name: /try demo workspace/i })).toBeVisible()
    await expectNoPageOverflow(page)
    if (name === 'laptop') await capture(page, '01_landing_page.png')
    if (name === 'mobile') await capture(page, '11_mobile_welcome.png')
    expect(exceptions).toEqual([])
  })
}

test('architecture preview can be operated from the keyboard', async ({ page }) => {
  await page.goto('/')
  const architecture = page.getByRole('link', { name: 'Architecture', exact: true })
  await architecture.focus()
  await page.keyboard.press('Enter')
  const scheduler = page.getByRole('button', { name: 'Scheduler', exact: true })
  await scheduler.focus()
  await page.keyboard.press('Space')
  await expect(page.getByRole('heading', { name: 'Five policies. One workload.' })).toBeVisible()
  await page.keyboard.press('Tab')
  const workers = page.getByRole('button', { name: 'Worker fleet' })
  await expect(workers).toBeFocused()
  await page.keyboard.press('Enter')
  await expect(page.getByRole('heading', { name: 'Independent workers, fenced leases.' })).toBeVisible()
})

test('a failed demo entry can be retried from the welcome page', async ({ page }) => {
  await page.goto('/')
  const endpoint = '**/api/v1/auth/demo'
  await page.route(endpoint, route => route.fulfill({
    status: 503, contentType: 'application/json', body: JSON.stringify({ error: 'Service temporarily unavailable' }),
  }), { times: 1 })
  const launch = page.getByRole('button', { name: /try demo workspace/i })
  await launch.click()
  await expect(page.getByRole('alert')).toContainText('Service temporarily unavailable')
  await launch.click()
  await expect(page).toHaveURL(/#\/overview/)
})
