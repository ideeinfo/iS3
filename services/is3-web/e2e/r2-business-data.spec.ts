import { randomUUID } from 'node:crypto'
import { expect, test, type Page } from '@playwright/test'
import { asBrowser } from './official-runtime'

function input(page: Page, testId: string) {
  return page.locator(`input[data-testid="${testId}"], [data-testid="${testId}"] input`)
}

test('R2 新工程从字典、对象扩展属性到业务记录与 CSV 回读', async ({ page, baseURL }) => {
  const tag = randomUUID().slice(0, 8).toUpperCase()
  const projectId = 'PRJ-R2-' + tag
  const objectId = 'LAB-' + tag
  const dictionary = 'CHECK-' + tag
  let created = false
  await asBrowser(page, baseURL!)
  try {
    await page.goto('/projects/list')
    await page.getByTestId('p01-create-project').click()
    await input(page, 'p01-new-id').fill(projectId)
    await input(page, 'p01-new-name').fill('R2 材料试验验收 ' + tag)
    await input(page, 'p01-new-case').fill('材料试验')
    await input(page, 'p01-new-lon').fill('121.5')
    await input(page, 'p01-new-lat').fill('31.2')
    await input(page, 'p01-new-crs').fill('ENU')
    await input(page, 'p01-new-datum').fill('WGS84')
    await page.getByTestId('p01-new-submit').click()
    await expect(page.getByTestId('p01-created-alert')).toBeVisible()
    created = true
    await page.getByTestId('p01-switch-created').click()
    await expect.poll(async () => {
      const response = await page.request.get('/poc/v1/auth/me')
      return (await response.json()).projectId
    }).toBe(projectId)

    await page.goto('/data/dictionaries')
    await page.getByTestId('p04-new').click()
    await input(page, 'p04-code').fill(dictionary)
    await input(page, 'p04-label').fill('沉降巡检')
    const code = page.getByRole('textbox', { name: '字段编码 1', exact: true })
    if (!(await code.count())) await page.getByTestId('p04-add-field').click()
    await code.fill('settlement_mm')
    await page.getByRole('textbox', { name: '字段名称 1', exact: true }).fill('沉降值')
    await page.getByRole('textbox', { name: '英文名称 1', exact: true }).fill('Settlement')
    await page.getByTestId('p04-type-0').click()
    await page.getByRole('option', { name: 'double', exact: true }).click()
    await page.getByTestId('p04-required-0').click()
    await page.getByRole('textbox', { name: '单位 1', exact: true }).fill('mm')
    await page.getByTestId('p04-publish').click()
    await expect(page.getByTestId('p04-state')).toBeVisible()

    await page.goto('/data/registry')
    await page.getByTestId('registry-open-create').click()
    await input(page, 'registry-direct-id').fill(objectId)
    await input(page, 'registry-direct-name').fill('试验设施')
    await page.getByTestId('registry-attribute-dictionary').click()
    await page.getByRole('option', { name: new RegExp(dictionary) }).click()
    await input(page, 'dictionary-value-settlement_mm').fill('1.8')
    await page.locator('button[form="registry-direct-form"]').click()
    await expect(page.getByText(objectId, { exact: true }).last()).toBeVisible()
    const registered = await page.request.get('/poc/v1/objects/' + objectId + '/attributes')
    expect(registered.status()).toBe(200)
    expect(await registered.json()).toEqual({ dictCode: dictionary, dictVersion: '1', values: { settlement_mm: 1.8 } })

    await page.goto('/data/explorer')
    await page.getByTestId('p06-business').click()
    await page.getByTestId('p06-business-create').click()
    await input(page, 'p06-business-dataset-id').fill('checks')
    await input(page, 'p06-business-dataset-label').fill('巡检业务表')
    await page.getByTestId('p06-business-dataset-dictionary').click()
    await page.getByRole('option', { name: new RegExp(dictionary) }).click()
    await page.getByTestId('p06-business-dataset-save').click()
    await page.getByTestId('p06-business-object').click()
    await page.getByRole('option', { name: new RegExp(objectId) }).click()
    await page.getByTestId('p06-business-new-row').click()
    await page.getByTestId('p06-business-save-row').click()
    await expect(page.getByRole('alert').filter({ hasText: '请填写必填字段' })).toBeVisible()
    await input(page, 'dictionary-value-settlement_mm').fill('2.35')
    await page.getByTestId('p06-business-save-row').click()
    const rows = page.getByTestId('p06-business-rows')
    await expect(rows).toContainText('2.35')
    await rows.getByRole('button', { name: '编辑', exact: true }).click()
    await input(page, 'dictionary-value-settlement_mm').fill('2.65')
    await page.getByTestId('p06-business-save-row').click()
    await expect(rows).toContainText('2.65')

    await page.getByTestId('p06-business-open-import').click()
    await page.getByTestId('p06-business-import-file').setInputFiles({
      name: 'survey.csv', mimeType: 'text/csv', buffer: Buffer.from('settlement_mm\r\n3.8\r\n'),
    })
    await page.getByTestId('p06-business-import-preview').click()
    await expect(page.getByRole('status').filter({ hasText: '通过校验 1' })).toBeVisible()
    await page.getByTestId('p06-business-import-confirm').click()
    await expect(rows).toContainText('3.8')
    const [download] = await Promise.all([page.waitForEvent('download'), page.getByTestId('p06-business-export').click()])
    const stream = await download.createReadStream()
    const chunks = []
    for await (const chunk of stream) chunks.push(Buffer.from(chunk))
    expect(Buffer.concat(chunks).toString('utf8')).toContain('settlement_mm')
    expect(Buffer.concat(chunks).toString('utf8')).toContain('2.65')
  } finally {
    if (created) expect((await page.request.post('/poc/v1/projects/' + projectId + '/archive', { timeout: 7_000 })).status()).toBe(200)
  }
})
