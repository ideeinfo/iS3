import { expect, test } from '@playwright/test'
import { fixtureSession, fixtureSetup, setupPath } from './official-runtime'

test('配置文件须显式填写业务标签与设施锚点，修正后才可预检', async ({ page }) => {
  await fixtureSession(page, ['project_admin'], 'fixed', 'water')
  await page.route('**/poc/v1/open/assets', route => route.fulfill({ json: [] }))
  await page.route('**/poc/v1/project-setup/preview', route => route.fulfill({ json: { valid: true, issues: [], capabilities: ['scene'] } }))
  await page.goto('/projects/list')
  const editor = page.getByTestId('p01-setup')
  await editor.getByRole('button', { name: '查看配置' }).click()
  await page.getByTestId('setup-version').fill('candidate')
  const upload = (doc: unknown) => editor.locator('input[type=file]').setInputFiles({
    name: 'setup.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(doc)),
  })
  const valid = fixtureSetup('PRJ-SHATIN')
  for (const schemaVersion of [1, 2]) {
    const flat = { ...valid, schemaVersion, profile: { ...valid.profile, surveyedFacility: {
      ...valid.profile.surveyedFacility, anchor: undefined, longitude: 7, latitude: 46, heightHKPD: 310,
    } } }
    await upload(flat)
    await expect(editor.getByRole('alert')).toContainText('profile.surveyedFacility.anchor')
    await expect(page.getByTestId('setup-preview')).toBeDisabled()
  }
  await upload({ ...valid, profile: { ...valid.profile, caseId: '　' } })
  await expect(editor.getByRole('alert')).toContainText('profile.caseId')
  await upload(valid)
  await page.getByTestId('setup-preview').click()
  await expect(page.getByTestId('setup-publish')).toBeEnabled()
  await upload({ ...valid, profile: { ...valid.profile, surveyedFacility: null } })
  await expect(editor.getByRole('alert')).toContainText('profile.surveyedFacility.anchor')
  await expect(page.getByTestId('setup-publish')).toBeDisabled()
})

test('原始桥梁工程按文件内容加载，缺失和损坏配置不会回落到示范算例', async ({ page }) => {
  await fixtureSession(page, ['project_admin'], 'fixed', 'bridge')
  const setup = fixtureSetup('PRJ-BRIDGE')
  const replacement = {
    ...setup.runs[0],
    body: { ...setup.runs[0].body, runId: 'CONFIG-FILE-ONLY' },
  }
  let response: 'ok' | 'missing' | 'invalid' = 'ok'
  await page.route(setupPath, route => {
    if (response === 'missing') return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } })
    return route.fulfill({ json: response === 'ok' ? { ...setup, runs: [replacement] } : { schemaVersion: 5 } })
  })
  await page.route('**/poc/v1/runs{,?*}', route => route.fulfill({ json: { items: [], nextCursor: null } }))
  await page.goto('/tasks/runs')
  await expect(page.getByTestId('runs-tree')).toContainText('CONFIG-FILE-ONLY')
  await expect(page.getByTestId('runs-tree')).not.toContainText('R-B01')
  for (const failure of ['missing', 'invalid'] as const) {
    response = failure
    await page.reload()
    await expect(page.getByTestId('runs-empty')).toBeVisible()
    await expect(page.getByTestId('runs-tree')).toHaveCount(0)
  }
})
