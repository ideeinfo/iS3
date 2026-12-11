import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import { accounts, accepted, asBrowser, requiredEnv, type Model } from './official-runtime'

test('P07, P25 and P08 configure a new device before sampling its registered channels', async ({ page, baseURL }) => {
  test.skip(process.env.IS3_E2E_IOT_WRITE !== '1', 'Run only against an isolated database')
  page.setDefaultTimeout(8000)
  const origin = new URL(baseURL!).origin
  const projectId = 'QA-IOT-' + randomUUID().slice(0, 8).toUpperCase()
  const deviceId = 'METER-01'
  await asBrowser(page, origin, { role: 'project_admin' })
  const post = (path: string, data: unknown) => page.request.post(origin + '/poc/v1' + path, {
    data, headers: { 'Idempotency-Key': randomUUID() },
  })
  const login = async (role: 'project_admin' | 'iot_engineer') => accepted<Model<'AuthSession'>>(
    await page.request.post(origin + '/poc/v1/auth/login', { data: {
      mode: 'password', username: accounts[role], password: requiredEnv('IS3_AUTH_SEED_PASSWORD'), projectId, role,
    } }), 200)
  await accepted(await post('/projects', {
    projectId, name: projectId, nameEn: projectId, caseId: 'iot-acceptance',
    originLon: 8.1, originLat: 45.2, localCrs: 'ENU', verticalDatum: 'local',
  }), 201)
  await login('project_admin')
  await accepted(await post('/project-members', { username: accounts.iot_engineer }), 200)
  const objects = await accepted<{ kind: string; objectId: string }[]>(await page.request.get(origin + '/poc/v1/objects'), 200)
  expect(objects).toEqual([expect.objectContaining({ kind: 'area' })])
  const registry = await accepted<{ previewId: string }>(await post('/imports/preview', {
    rows: [{ rowNo: 2, objectId: 'FAC-001', name: 'Meter station', kind: 'facility', parentId: objects[0].objectId },
      { rowNo: 3, objectId: 'PT-01', name: 'Test point', kind: 'point', parentId: 'FAC-001' }],
  }), 200)
  await accepted(await post('/imports/' + registry.previewId + '/commit', { approvedRows: [2, 3] }), 201)
  await accepted(await post('/dictionaries', {
    dictCode: 'qa_depth', version: '1', kind: 'timeseries', label: 'Depth',
    fields: [{ code: 'deviceId', name: 'Device', dataType: 'string', tag: 'ts_identity' },
      { code: 'sampledAt', name: 'Time', dataType: 'timestamp', tag: 'ts_time' },
      { code: 'depth', name: 'Depth', dataType: 'double', tag: 'ts_field', unit: 'm' }],
  }), 201)
  const engineer = await login('iot_engineer')
  expect(engineer.iotDirectoryAvailable).toBe(true)
  if (process.env.IS3_E2E_IOT_PUBLIC === '1') expect(engineer.telemetryReplayAvailable).toBe(false)
  await accepted(await post('/iot/templates', { templateId: 'METRES', version: '1', field: 'depth_mm',
    sourceUnit: 'mm', targetUnit: 'm', factor: 0.001, offset: 0, timeField: 'sampledAt' }), 201)
  await accepted(await post('/iot/products', { productId: 'MQTT-METER', version: '1', name: 'MQTT meter',
    dictionaryCode: 'qa_depth', topic: 'qa/meter', templateRef: { templateId: 'METRES', version: '1' } }), 201)
  const input = (testId: string) => `input[data-testid="${testId}"], [data-testid="${testId}"] input`
  const fill = (testId: string, value: string) => page.locator(input(testId)).fill(value)
  const choose = async (testId: string, label: string | RegExp, root = page.getByRole('dialog')) => {
    await root.getByTestId(testId).click()
    const select = root.locator('[role="combobox"][aria-expanded="true"]:visible')
    await expect(select).toHaveCount(1)
    const listId = await select.getAttribute('aria-controls')
    await page.locator(`[id="${listId}"]`).getByRole('option', { name: label }).click()
  }

  await page.goto('/iot/products')
  await expect(page.getByRole('menuitem', { name: '设备与通道' })).toBeVisible()
  await expect(page.getByRole('button', { name: '产品版本', exact: true })).toHaveCount(0)
  await expect(page.getByRole('button', { name: /MQTT-METER/ })).toHaveCount(1)
  await expect(page.getByTestId('p07-version-history')).toContainText('v1 · 网关接入')
  await expect(page.getByRole('button', { name: '新建物联产品', exact: true })).toBeDisabled()
  await page.getByRole('button', { name: '查看网关监听' }).click()
  await expect(page.getByTestId('p07-product')).toContainText('MQTT-METER')
  await page.getByRole('button', { name: '物联产品', exact: true }).click()
  await page.getByRole('button', { name: '前往测量项' }).click()
  await page.getByRole('button', { name: '新建测量项', exact: true }).click()
  await fill('p07-definition-id', 'DEPTH')
  await fill('p07-definition-version', '1')
  await fill('p07-definition-name', 'Depth')
  await choose('p07-measure-dictionary', /qa_depth/)
  await choose('p07-measure-field', 'depth · m')
  await choose('p07-measure-template', /METRES/)
  await page.getByTestId('p07-save-definition').click()
  await expect(page.getByRole('dialog')).toBeHidden()

  await page.getByRole('button', { name: '物联产品', exact: true }).click()
  const gatewayProduct = page.getByRole('button', { name: /MQTT-METER/ })
  await gatewayProduct.click()
  await page.getByRole('button', { name: '新建版本', exact: true }).click()
  await expect(page.locator(input('p07-definition-id'))).toHaveValue('MQTT-METER')
  await expect(page.locator(input('p07-standard-code'))).toHaveValue('')
  await fill('p07-definition-version', '2')
  await fill('p07-standard-code', 'depth')
  await choose('p07-standard-measurement', /DEPTH/)
  await page.getByTestId('p07-save-definition').click()
  await expect(page.getByRole('dialog')).toBeHidden()
  await expect(gatewayProduct).toContainText('2 个版本')
  const versionPicker = page.getByTestId('p07-version-history')
  await versionPicker.click()
  await page.getByRole('option', { name: 'v1 · 网关接入' }).click()
  await expect(page.getByRole('button', { name: '查看网关监听' })).toBeVisible()
  await expect(page.getByRole('link', { name: '按此版本登记设备' })).toHaveCount(0)

  await page.getByRole('button', { name: '新建物联产品', exact: true }).click()
  await fill('p07-definition-id', 'DUAL')
  await expect(page.locator(input('p07-definition-version'))).toHaveValue('1')
  await fill('p07-definition-name', 'Dual-input meter')
  await page.getByTestId('p07-add-standard').click()
  for (const [index, code] of ['depth_a', 'depth_b'].entries()) {
    const row = page.getByTestId('p07-standard-' + index)
    await row.locator(input('p07-standard-code')).fill(code)
    await choose('p07-standard-measurement', /DEPTH/, row)
  }
  await page.getByRole('button', { name: '发布首版', exact: true }).click()
  await expect(page.getByRole('dialog')).toBeHidden()
  await expect(page.getByTestId('p07-version-history')).toContainText('v1 · 标准通道')

  await page.getByRole('button', { name: '新建版本', exact: true }).click()
  await expect(page.locator(input('p07-definition-id'))).toHaveValue('DUAL')
  await expect(page.locator(input('p07-definition-id'))).not.toBeEditable()
  const secondSlot = page.getByTestId('p07-standard-1')
  await expect(secondSlot.locator(input('p07-standard-code'))).toHaveValue('depth_b')
  await fill('p07-definition-version', '2')
  await secondSlot.locator(input('p07-standard-code')).fill('depth_c')
  await page.getByTestId('p07-save-definition').click()
  await expect(page.getByRole('dialog')).toBeHidden()
  const productEntry = page.getByRole('button', { name: /DUAL/ })
  await expect(productEntry).toHaveCount(1)
  await expect(productEntry).toContainText('2 个版本')
  await expect(versionPicker).toContainText('v2 · 标准通道')
  await versionPicker.click()
  await page.getByRole('option', { name: 'v1 · 标准通道' }).click()
  await expect(page.getByTestId('p07-standard-channels')).toContainText('depth_b')
  await versionPicker.click()
  await page.getByRole('option', { name: 'v2 · 标准通道' }).click()
  await expect(page.getByTestId('p07-standard-channels')).toContainText('depth_c')
  await page.getByRole('link', { name: '按此版本登记设备' }).click()
  await expect(page).toHaveURL(/version=2/)

  await fill('p25-device-id', deviceId)
  const slotPreview = page.getByTestId('p25-slot-preview')
  await expect(slotPreview).toContainText('depth_a、depth_c')
  await page.getByTestId('p25-save').click()
  await expect(page.getByTestId('p25-channel-depth_a')).toBeVisible()
  await expect(page.getByTestId('p25-channel-depth_c')).toBeVisible()
  await expect(page.getByTestId('p25-binding')).toBeDisabled()
  await page.getByTestId('p25-wire').click()
  await fill('p25-wire-id', 'h1')
  await fill('p25-reason', 'QA wiring reference')
  await page.getByTestId('p25-save').click()
  await page.getByTestId('p25-binding').click()
  await page.getByTestId('point-row-PT-01').click()
  await page.getByTestId('p25-save').click()
  await expect(page.getByTestId('p25-trial')).toBeVisible()
  let releaseRead!: () => void
  const pendingRead = new Promise<void>(resolve => { releaseRead = resolve })
  await page.route('**/{api,poc}/v1/iot/device-channels', async route => {
    await pendingRead
    await route.continue()
  }, { times: 1 })
  await page.getByTestId('p25-trial').click()

  const frame = { deviceId, channel: 'h1', seq: 1, sampledAt: new Date().toISOString(), payload: { depth_mm: 120 } }
  try {
    await page.getByTestId('p08-registered-file').setInputFiles({ name: 'field.ndjson', mimeType: 'application/x-ndjson',
      buffer: Buffer.from([frame, { ...frame, channel: 'unknown' }].map(value => JSON.stringify(value)).join('\n')) })
    await expect(page.getByTestId('p08-trial-all')).toBeDisabled()
  } finally {
    releaseRead()
  }
  await page.getByTestId('p08-trial-all').click()
  const results = page.getByTestId('p08-trial-result')
  await expect(results).toHaveCount(2)
  await expect(results.first()).toContainText('0.12 m')
  await expect(results.last()).toContainText('未匹配')
  const activation = page.waitForResponse(response => response.url().endsWith('/activate') && response.request().method() === 'POST')
  await page.getByTestId('p08-enable-registered').click()
  await page.locator('.el-message-box').getByRole('button', { name: /确认|确定|OK/ }).click()
  expect((await activation).status()).toBe(200)
  await expect(results.first()).toContainText('已启用')
  if (process.env.IS3_E2E_IOT_PUBLIC === '1') {
    await expect(page.getByTestId('p08-replay-registered')).toHaveCount(0)
  }

  const list = await accepted<Model<'IotDeviceChannel'>[]>(await page.request.get(origin + '/poc/v1/iot/device-channels'), 200)
  expect(list).toEqual(expect.arrayContaining([
    expect.objectContaining({ standardCode: 'depth_a', currentPointId: 'PT-01', state: 'enabled' }),
    expect.objectContaining({ standardCode: 'depth_c', state: 'unbound' }),
  ]))
})
