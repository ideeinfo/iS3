import { readFileSync, writeFileSync } from 'node:fs'
import { expect, test } from '@playwright/test'
import { accepted, asBrowser, sampleRequest, setLocale, setTheme, switchBrowserRole, type Model } from './official-runtime'

test('North entrance joins the registry, real telemetry, simulation and two-frame publication', async ({ page, baseURL }, info) => {
  test.setTimeout(300_000)
  await asBrowser(page, baseURL!, { account: 'integrator', role: 'data', clock: null })
  const requests: string[] = []
  const errors: string[] = []
  page.on('request', request => requests.push(new URL(request.url()).pathname))
  page.on('pageerror', error => errors.push(error.stack ?? error.message))

  await page.goto('/data/registry')
  await page.getByTestId('registry-open-import').click()
  await page.getByTestId('registry-load-sample').click()
  await page.getByTestId('registry-preview').click()
  await expect(page.getByTestId('registry-row-5')).toHaveAttribute('data-state', 'conflict')
  await expect(page.getByTestId('registry-row-6')).toHaveAttribute('data-state', 'missingParent')
  await page.getByTestId('registry-remove-conflicts').click()
  const point = { id: 'PT-STEP12-CREATE', name: '回归核对测点', parent: 'AREA-01' }
  await page.getByTestId('registry-add').click()
  await page.getByTestId('registry-row-id').fill(point.id)
  await page.getByTestId('registry-row-name').fill(point.name)
  await page.getByTestId('registry-row-parent').click()
  await page.getByRole('option', { name: new RegExp(point.parent) }).click()
  await page.getByTestId('registry-row-kind').click()
  await page.getByRole('option', { name: '测点', exact: true }).click()
  await page.getByTestId('registry-row-save').click()

  await page.getByTestId('registry-preview').click()
  await expect(page.getByTestId('registry-row-4')).toHaveAttribute('data-state', 'unchanged')
  const addedRow = page.getByRole('row').filter({ has: page.getByRole('cell', { name: point.id, exact: true }) })
  await expect(addedRow.locator('[data-state]')).toHaveAttribute('data-state', 'ready')
  await page.getByTestId('registry-approve-all').click()
  await expect(page.getByTestId('registry-approve-all').getByRole('checkbox')).toBeChecked()
  const commit = page.waitForResponse(res => /\/poc\/v1\/imports\/[^/]+\/commit$/.test(new URL(res.url()).pathname) && res.status() === 201)
  await page.getByTestId('registry-commit').click()
  await commit
  await page.getByRole('button', { name: '关闭导入窗口' }).click()
  await page.getByTestId('registry-open-import').click()
  await page.getByTestId('registry-file').setInputFiles({ name: 'repeat-point.csv', mimeType: 'text/csv', buffer: Buffer.from(
    `设备或对象编号,上级编号,对象类别,名称\n${point.id},${point.parent},point,${point.name}\n`, 'utf8',
  ) })
  await page.getByTestId('registry-preview').click()
  await expect(page.getByTestId('registry-row-2')).toHaveAttribute('data-state', 'unchanged')
  await page.getByRole('button', { name: '关闭导入窗口' }).click()
  await expect(page.getByTestId('registry-object-tree')).toContainText('ENT-01')
  await expect(page.getByTestId('registry-object-tree')).toContainText('PT-01')
  await expect(page.getByTestId('registry-catalog-table')).toContainText('PT-01')
  await page.getByTestId('registry-next').click()
  await expect(page).toHaveURL(/\/iot\/onboarding$/)

  await switchBrowserRole(page, 'iot')
  await page.getByTestId('p08-preview').click()
  await expect(page.getByTestId('p08-preview-value')).toContainText('0.120 m')
  const [activation] = await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === '/poc/v1/iot/bindings'
      && response.request().method() === 'POST'),
    page.getByTestId('p08-activate').click(),
  ])
  expect(await accepted<{ count: number }>(activation, 201)).toMatchObject({ count: 2 })
  await expect(page.getByText('模板已启用', { exact: true })).toBeVisible({ timeout: 25_000 })
  await expect(page.getByTestId('p08-run-samples')).toBeDisabled()
  await switchBrowserRole(page, 'adapter')
  await expect(page.getByTestId('p08-run-samples')).toBeEnabled({ timeout: 25_000 })
  await page.getByTestId('p08-run-samples').click()
  const rows = page.getByTestId('p08-frame')
  await expect(rows.nth(5)).toHaveAttribute('data-outcome', 'stored', { timeout: 30_000 })
  expect(await rows.evaluateAll(elements => elements.map(row => row.getAttribute('data-outcome'))))
    .toEqual(['stored', 'duplicate', 'conflict', 'late', 'missing', 'stored'])
  await expect(page.getByTestId('p08-value-5')).toHaveText('0.080 m')
  await page.getByTestId('p08-next').click()
  await expect(page).toHaveURL(/\/scenes\/studio$/)

  await switchBrowserRole(page, 'research')
  await page.getByTestId('p16-start').click()
  await expect(page.getByTestId('p16-compute-state')).toHaveText('计算已完成', { timeout: 20_000 })
  const [collection] = await Promise.all([
    page.waitForResponse(response => /\/runs\/[^/]+\/collect$/.test(new URL(response.url()).pathname) && response.request().method() === 'POST'),
    page.getByTestId('p16-collect').click(),
  ])
  const collected = await accepted<Model<'RunState'>>(collection, 200)
  expect(collected.ingest).toBe('ready')
  const save = page.getByTestId('p16-save')
  await expect(save).toBeDisabled()
  await switchBrowserRole(page, 'data')
  const scene = sampleRequest<Model<'Scene'>>('saveScene')
  const versions = await accepted<{ sceneId: string; version: string }[]>(await page.request.get('/poc/v1/scenes', {
    params: { sceneId: scene.sceneId },
  }), 200)
  if (versions.some(version => version.sceneId === scene.sceneId && version.version === scene.version)) {
    // 已登记的草稿随页面重载读取已接收的成果。
    await expect(save).toBeDisabled()
  } else {
    await expect(save).toBeEnabled({ timeout: 45_000 })
    await save.click()
  }
  await expect(page.getByTestId('p16-verify')).toBeEnabled({ timeout: 60_000 })
  const viewport = page.getByTestId('p16-viewport')
  const canvas = viewport.locator('canvas')
  await expect(canvas).toBeVisible({ timeout: 24_000 })
  await expect.poll(() => viewport.evaluate(element => {
    const mainWidth = element.closest('main')?.getBoundingClientRect().width ?? 0
    return mainWidth ? element.getBoundingClientRect().width / mainWidth : 0
  }), { timeout: 25_000 }).toBeGreaterThanOrEqual(0.85)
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
  const [displayCheck] = await Promise.all([
    page.waitForResponse(response => /\/runs\/[^/]+\/display-checks$/.test(new URL(response.url()).pathname)
      && response.request().method() === 'POST', { timeout: 45_000 }),
    page.getByTestId('p16-verify').click(),
  ])
  expect(await accepted<Model<'DisplayCheckResult'>>(displayCheck, 200)).toMatchObject({
    outcome: 'verified', runState: { display: 'ready' },
  })
  await expect(page.getByTestId('p16-publish')).toBeEnabled()
  await page.getByTestId('p16-publish').click()
  await expect(page.getByTestId('p16-publish-state')).toHaveText('Scene published')
  const input = sampleRequest<Model<'RunRequest'>>('createRun')
  const declared = JSON.parse(readFileSync(new URL('../../../samples/example-manifest.json', import.meta.url), 'utf8')) as Model<'Manifest'>
  const run = await accepted<Model<'RunState'>>(await page.request.get(`/poc/v1/runs/${input.runId}`), 200)
  expect(run).toMatchObject({ compute: 'succeeded', ingest: 'ready', display: 'ready', resultIds: [declared.resultId] })
  const published = await accepted<Model<'Manifest'>>(await page.request.get(`/poc/v1/results/${declared.resultId}/manifest`), 200)
  const frames = (manifest: Model<'Manifest'>) => manifest.files.map(({ simulationTime, file }) => [
    Date.parse(simulationTime), file.assetId, file.version, file.sha256,
  ])
  expect(frames(published)).toEqual(frames(declared))
  writeFileSync(info.outputPath('r-w01-verified.json'), JSON.stringify({
    runId: run.runId, resultId: published.resultId, files: frames(published),
  }, null, 2))
  await page.screenshot({ path: info.outputPath('north-entrance.png') })
  expect(requests.filter(path => path.startsWith('/mock/') || path.startsWith('/internal/'))).toEqual([])
  expect(errors).toEqual([])
})
