import { expect, test } from '@playwright/test'
import { asBrowser, setLocale, setTheme, switchBrowserRole } from './official-runtime'

test('North entrance joins the registry, real telemetry, simulation and two-frame publication', async ({ page, baseURL }, info) => {
  await asBrowser(page, baseURL!, { account: 'integrator', role: 'data', clock: null })
  const requests: string[] = []
  const errors: string[] = []
  page.on('request', request => requests.push(new URL(request.url()).pathname))
  page.on('pageerror', error => errors.push(error.message))

  await page.goto('/data/registry')
  await page.getByTestId('registry-open-import').click()
  await page.getByTestId('registry-load-sample').click()
  await page.getByTestId('registry-preview').click()
  await expect(page.getByTestId('registry-row-5')).toHaveAttribute('data-state', 'conflict')
  await expect(page.getByTestId('registry-row-6')).toHaveAttribute('data-state', 'missingParent')
  await page.getByTestId('registry-remove-conflicts').click()
  if (await page.getByTestId('registry-preview').isEnabled()) await page.getByTestId('registry-preview').click()
  await expect(page.getByTestId('registry-row-4')).toHaveAttribute('data-state', 'ready')
  await page.getByTestId('registry-approve-all').click()
  await expect(page.getByTestId('registry-approve-all').getByRole('checkbox')).toBeChecked()
  const commit = page.waitForResponse(res => /\/poc\/v1\/imports\/[^/]+\/commit$/.test(new URL(res.url()).pathname) && res.status() === 201)
  await page.getByTestId('registry-commit').click()
  await commit
  await page.getByRole('button', { name: '关闭导入窗口' }).click()
  await expect(page.getByTestId('registry-object-tree')).toContainText('ENT-01')
  await expect(page.getByTestId('registry-object-tree')).toContainText('PT-01')
  await expect(page.getByTestId('registry-catalog-table')).toContainText('PT-01')
  await page.getByTestId('registry-next').click()
  await expect(page).toHaveURL(/\/iot\/onboarding$/)

  await switchBrowserRole(page, 'iot')
  await page.getByTestId('p08-preview').click()
  await expect(page.getByTestId('p08-preview-value')).toContainText('0.120 m')
  await page.getByTestId('p08-activate').click()
  await expect(page.getByTestId('p08-run-samples')).toBeDisabled()
  await switchBrowserRole(page, 'adapter')
  await expect(page.getByTestId('p08-run-samples')).toBeEnabled()
  await page.getByTestId('p08-run-samples').click()
  const rows = page.getByTestId('p08-frame')
  await expect(rows.nth(5)).toHaveAttribute('data-outcome', 'stored')
  expect(await rows.evaluateAll(elements => elements.map(row => row.getAttribute('data-outcome'))))
    .toEqual(['stored', 'duplicate', 'conflict', 'late', 'missing', 'stored'])
  await expect(page.getByTestId('p08-value-5')).toHaveText('0.080 m')
  await page.getByTestId('p08-next').click()
  await expect(page).toHaveURL(/\/scenes\/studio$/)

  await switchBrowserRole(page, 'research')
  await page.getByTestId('p16-start').click()
  await expect(page.getByTestId('p16-compute-state')).toHaveText('计算已完成', { timeout: 20_000 })
  await page.getByTestId('p16-collect').click()
  await expect(page.getByTestId('p16-save')).toBeDisabled()
  await switchBrowserRole(page, 'data')
  await expect(page.getByTestId('p16-save')).toBeEnabled()
  await page.getByTestId('p16-save').click()
  const viewport = page.getByTestId('p16-viewport')
  const canvas = viewport.locator('canvas')
  await expect(canvas).toBeVisible({ timeout: 24_000 })
  await expect.poll(async () => {
    const [view, main] = await Promise.all([viewport.boundingBox(), page.getByRole('main').boundingBox()])
    return view && main?.width ? view.width / main.width : 0
  }).toBeGreaterThanOrEqual(0.85)
  await expect(page.getByTestId('p16-frame-0815')).toContainText('0.140 m')
  await expect(page.getByTestId('p16-frame-0815')).toContainText('3.340 m')
  await expect(page.getByTestId('p16-frame-0815')).toContainText('0.120 m')
  await expect(page.getByTestId('p16-publish')).toBeDisabled()
  await page.getByRole('button', { name: '08:30', exact: true }).click()
  await expect(page.getByTestId('p16-frame-0830')).toContainText('0.310 m')
  await expect(page.getByTestId('p16-frame-0830')).toContainText('3.510 m')
  await expect(page.getByTestId('p16-frame-0830')).toContainText('0.110 m')
  await page.getByTestId('p16-check-probes').click()
  const probes = page.locator('tr.p16-probe-value')
  await expect(probes).toHaveCount(6, { timeout: 30_000 })
  const expectedProbes = [
    ['284, 381', '42, 18', '0.310 m'],
    ['284, 380', '42, 17', '0.313 m'],
    ['284, 381', '42, 18', '0.310 m'],
    ['283, 381', '41, 18', '0.312 m'],
    ['1, 1', '—', 'NoData'],
    ['284, 1', '—', '0.000 m'],
  ]
  for (const [index, [full, tile, value]] of expectedProbes.entries()) {
    const cells = probes.nth(index).getByRole('cell')
    await expect(cells.nth(1)).toHaveText(full)
    await expect(cells.nth(2)).toHaveText(tile)
    await expect(cells.nth(3)).toContainText(value)
    await expect(cells.nth(4)).toHaveText('一致')
  }
  const mountedCanvas = await canvas.elementHandle()
  await setTheme(page, 'light')
  await setLocale(page, 'en-US')
  expect(await mountedCanvas?.evaluate(element => element.isConnected)).toBe(true)
  await expect(page.getByTestId('p16-frame-0830')).toContainText('Outside water level')
  await page.getByTestId('p16-verify').click()
  await expect(page.getByTestId('p16-publish')).toBeEnabled()
  await page.getByTestId('p16-publish').click()
  await expect(page.getByTestId('p16-publish-state')).toHaveText('Scene published')
  await page.screenshot({ path: info.outputPath('north-entrance.png') })
  expect(requests.filter(path => path.startsWith('/mock/') || path.startsWith('/internal/'))).toEqual([])
  expect(errors).toEqual([])
})
