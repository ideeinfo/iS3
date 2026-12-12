import { createHash, randomUUID } from 'node:crypto'
import { expect, test, type APIResponse, type Browser, type Page } from '@playwright/test'
import { asBrowser, modelGlb, type Model } from './official-runtime'

const api = '/poc/v1'
const r4Api = process.env.IS3_R4_PUBLIC === '1' ? '/api/v1' : api
const enabled = process.env.IS3_R4_ACCEPTANCE === '1'
const command = () => ({ 'Idempotency-Key': randomUUID() })

async function checked<T>(response: APIResponse, expected: number): Promise<T> {
  if (response.status() !== expected) {
    const body = await response.json().catch(() => ({})) as { code?: string }
    throw new Error(new URL(response.url()).pathname + ' · 期望 ' + expected + '，收到 ' + response.status() + ' ' + (body.code ?? ''))
  }
  return response.json() as Promise<T>
}
async function select(page: Page, testId: string, label: string) {
  await page.getByTestId(testId).click({ timeout: 15_000 })
  await page.getByRole('option').filter({ hasText: label }).click({ timeout: 15_000 })
}
async function upload(page: Page, assetId: string, name: string, mediaType: string, bytes: Buffer) {
  return checked<Model<'CatalogAsset'>>(await page.request.put(api + '/assets/' + assetId + '/versions/1', {
    params: { scope: 'project', fileName: name, mediaType },
    headers: { 'Content-Type': 'application/octet-stream' }, data: bytes,
  }), 201)
}
async function withProject<T>(page: Page, browser: Browser, baseURL: string, execute: (scope: {
  tag: string; projectId: string; operator: Page; engineer: Page; pointId: string;
}) => Promise<T>) {
  const tag = randomUUID().slice(0, 8).toUpperCase()
  const projectId = 'PRJ-R4-' + tag
  const password = 'IS3r4!' + randomUUID()
  const pointId = 'PT-R4-' + tag
  const isolatedBrowser = { ignoreHTTPSErrors: process.env.IS3_E2E_LOCAL_TLS === '1' }
  const contexts = await Promise.all([browser.newContext(isolatedBrowser), browser.newContext(isolatedBrowser)])
  const [operator, engineer] = await Promise.all(contexts.map(context => context.newPage()))
  const users: string[] = []
  let created = false
  let failed = false
  await asBrowser(page, baseURL, { clock: null })
  try {
    await checked(await page.request.post(api + '/projects', { headers: command(), data: {
      projectId, name: 'R4 验收工程 ' + tag, nameEn: 'R4 Acceptance ' + tag, caseId: '工程算力与对话验收',
      originLon: 121.5015, originLat: 31.2856, localCrs: 'ENU', verticalDatum: 'WGS84', defaultView: {},
    } }), 201)
    created = true
    await checked(await page.request.post(api + '/auth/login', { data: { mode: 'context', projectId } }), 200)
    for (const [role, target] of [['operator', operator], ['iot_engineer', engineer]] as const) {
      const username = 'r4-' + role + '-' + tag.toLowerCase()
      const user = await checked<{ accountId: string }>(await page.request.post(api + '/admin/users', { data: {
        username, displayName: username, principalType: 'human', defaultRole: role, allowedRoles: [role, 'viewer'],
        initialPassword: password, projectIds: [projectId],
      } }), 201)
      users.push(user.accountId)
      await checked(await target.request.post(api + '/auth/login', { data: { mode: 'password', username, password, role, projectId } }), 200)
    }
    await checked(await page.request.post(api + '/objects', { headers: { 'X-Project-Id': projectId },
      data: { objectId: pointId, name: '验收测点 ' + tag, kind: 'point' } }), 201)
    return await execute({ tag, projectId, operator, engineer, pointId })
  } catch (error) {
    failed = true
    throw error
  } finally {
    try {
      for (const id of users) expect((await page.request.post(api + '/admin/users/' + id + '/status', {
        data: { status: 'disabled' }, timeout: 8_000,
      })).status()).toBe(204)
      if (created) expect((await page.request.post(api + '/projects/' + projectId + '/archive', { timeout: 8_000 })).status()).toBe(200)
    } catch (error) {
      if (!failed) throw error
      console.log('验收工程需要复核归档状态 ' + projectId)
    } finally {
      await Promise.all(contexts.map(context => context.close()))
    }
  }
}

test('R4 预测、淹没、结构剖面、算力与持久任务闭环', async ({ page, browser, baseURL }) => {
  test.skip(!enabled, '须指定专用的 R4 验收环境')
  test.setTimeout(140_000)
  await withProject(page, browser, baseURL!, async ({ operator, pointId, tag }) => {
    const forecast = Buffer.from('sampledAt,value\n2026-12-01T00:00:00Z,1\n2026-12-01T00:00:10Z,2\n2026-12-01T00:00:20Z,3\n2026-12-01T00:00:30Z,4\n')
    const dem = Buffer.from('ncols 3\nnrows 3\nxllcorner 0\nyllcorner 0\ncellsize 2\nNODATA_value -9999\n0 0 9\n0 1 9\n9 9 0\n')
    const section = Buffer.from('station,pointId,displacement,baseline\n0,A,1,0\n10,B,3,1\n20,C,4,1\n')
    const surface = Buffer.from('x,y,value\n0,0,1\n0,8,4\n8,0,5\n8,8,8\n')
    const invalid = Buffer.from('invalid,value\n1,2\n')
    for (const [id, name, type, source] of [
      ['QA-OBS', 'observations.csv', 'text/csv', forecast], ['QA-DEM', 'terrain.asc', 'text/plain', dem],
      ['QA-SECTION', 'section.csv', 'text/csv', section], ['QA-SURFACE', 'survey.csv', 'text/csv', surface],
      ['QA-INVALID', 'invalid.csv', 'text/csv', invalid],
    ] as const) {
      const file = await upload(page, id, name, type, source)
      expect(file.sha256).toBe(createHash('sha256').update(source).digest('hex'))
    }
    await page.goto('/tasks/algorithms')
    await expect(page.getByTestId('compute-catalog')).toContainText('时序异常与短期预测', { timeout: 30_000 })
    await expect(page.getByTestId('compute-catalog')).toContainText('DEM 淹没与填挖方', { timeout: 15_000 })
    await operator.goto('/tasks/runs')
    await select(operator, 'compute-operator', '时序异常与短期预测')
    await select(operator, 'compute-object', pointId)
    await select(operator, 'compute-input', 'observations.csv')
    const accepted = operator.waitForResponse(response => response.url().endsWith('/compute/tasks') && response.request().method() === 'POST')
    await operator.getByTestId('compute-submit').click()
    const submission = await accepted
    expect(submission.status()).toBe(202)
    const first = await submission.json() as Model<'ComputeTask'>

    async function settled(id: string, expected: 'succeeded' | 'failed') {
      let last: Model<'ComputeTask'> | undefined
      await expect.poll(async () => {
        last = await checked<Model<'ComputeTask'>>(await operator.request.get(r4Api + '/compute/tasks/' + id), 200)
        return last.status
      }, { timeout: 45_000 }).toBe(expected)
      return last!
    }
    async function submit(operatorId: string, assetId: string, parameters: Record<string, number | string> = {}) {
      const payload = { requestId: randomUUID(), objectId: pointId, operatorId, operatorVersion: '1',
        input: { assetId, version: '1' }, parameters }
      return checked<Model<'ComputeTask'>>(await operator.request.post(r4Api + '/compute/tasks', { data: payload }), 202)
    }
    async function result(id: string) {
      return checked<Record<string, unknown>>(await operator.request.get(r4Api + '/compute/tasks/' + id + '/result'), 200)
    }

    const output = await settled(first.taskId, 'succeeded')
    expect(output.inputSha256).toBe(createHash('sha256').update(forecast).digest('hex'))
    expect(await result(first.taskId)).toMatchObject({ kind: 'forecast', prediction: [{ value: 5 }, ...Array.from({ length: 11 }, (_, i) => ({ value: i + 6 }))] })
    expect(await checked(await operator.request.get(api + '/assets/' + output.result?.assetId + '/versions/1/content'), 200))
      .toMatchObject({ kind: 'forecast' })
    await operator.goto('/tasks/fem-compare?taskId=' + first.taskId)
    await expect(operator.getByRole('img', { name: '计算成果图' })).toBeVisible({ timeout: 30_000 })
    await expect(operator.getByTestId('compute-results')).toContainText(output.inputSha256)
    const multi = await Promise.all([
      submit('IS3-INUNDATION', 'QA-DEM', { waterLevel: 2, targetGrade: 1 }),
      submit('IS3-PROFILE', 'QA-SECTION'), submit('IS3-SURFACE', 'QA-SURFACE', { cells: 8 }),
    ])
    for (const row of multi) await settled(row.taskId, 'succeeded')
    expect(await result(multi[0].taskId)).toMatchObject({ kind: 'inundation', metrics: { areaM2: 16, volumeM3: 28, fillM3: 16, cutM3: 128 } })
    expect(await result(multi[1].taskId)).toMatchObject({ kind: 'profile', metrics: { points: 3, maxAbsoluteChange: 3 } })
    expect(await result(multi[2].taskId)).toMatchObject({ kind: 'surface', metrics: { cells: 64, sampleCount: 4, min: 1, max: 8 } })
    const invalidJob = await submit('IS3-FORECAST', 'QA-INVALID')
    expect((await settled(invalidJob.taskId, 'failed')).errorCode).toBe('WORKER_INPUT_REJECTED')
    await operator.goto('/tasks/edge-monitor')
    await expect(operator.getByTestId('compute-workers')).toContainText('健康')
    const metrics = await checked<Model<'ComputeQueueStatus'>>(await operator.request.get(r4Api + '/compute/workers'), 200)
    expect(metrics.worker.cpuCapacity).toBeGreaterThan(0)
    expect(metrics.worker.diskFreeBytes).toBeGreaterThan(0)
    const failedRow = operator.getByTestId('compute-workers').getByRole('row').filter({ hasText: '任务失败' })
    await failedRow.click()
    await operator.getByTestId('compute-workers').getByRole('button', { name: '重试', exact: true }).click()
    await expect.poll(async () => (await checked<{ outcome: string }[]>(await operator.request.get(
      r4Api + '/compute/tasks/' + invalidJob.taskId + '/attempts'), 200)).filter(row => row.outcome === 'failed').length,
    { timeout: 30_000 }).toBe(2)
    const drop = await checked<{ code: string }>(await page.request.delete(api + '/assets/QA-OBS/versions/1?dryRun=true'), 409)
    expect(drop.code).toBe('ASSET_IN_USE')

    const profile = process.env.IS3_R4_SOLVER_PROFILE
    if (profile) {
      const registered = await checked<Model<'ComputeOperator'>>(await page.request.post(r4Api + '/compute/operators', { data: {
        operatorId: 'QA-EXTERNAL', version: '1', title: '受控计算 ' + tag, titleEn: 'Controlled solver', profileId: profile,
        inputSchema: { type: 'object', properties: { unit: { type: 'string', enum: ['mm'] } }, required: ['unit'], additionalProperties: false },
      } }), 201)
      expect(registered.transport).toMatch(/http|docker/)
      const remote = await submit(registered.operatorId, 'QA-SECTION', { unit: 'mm' })
      await settled(remote.taskId, 'succeeded')
      expect(await result(remote.taskId)).toMatchObject({ kind: 'profile', metrics: { points: 3 } })
    }
  })
})

function pdf(text: string) {
  const stream = 'BT /F1 14 Tf 55 695 Td (' + text + ') Tj ET'
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
    '<< /Length '+ Buffer.byteLength(stream) + ' >>\nstream\n' + stream + '\nendstream',
  ]
  let body = '%PDF-1.4\n'
  const offsets: number[] = []
  for (const [index, item] of objects.entries()) {
    offsets.push(Buffer.byteLength(body))
    body += (index + 1) + ' 0 obj\n' + item + '\nendobj\n'
  }
  const xref = Buffer.byteLength(body)
  body += 'xref\n0 '+ (offsets.length + 1) + '\n0000000000 65535 f \n'
  for (const offset of offsets) body += String(offset).padStart(10,'0') + ' 00000 n \n'
  return Buffer.from(body + 'trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n' + xref + '\n%%EOF\n')
}

test('R4 Cloudflare 实机回答、预案及 PDF 引用、独立复核', async ({ page, browser, baseURL }) => {
  test.skip(!enabled || process.env.IS3_R4_LIVE_AI !== '1', '此闭环使用授权的 Cloudflare Workers AI 环境')
  test.setTimeout(275_000)
  await withProject(page, browser, baseURL!, async ({ operator, engineer, pointId, tag, projectId }) => {
    const measurement = { templateId: 'R4-M-' + tag, version: '1', field: 'depth_mm', sourceUnit: 'mm', targetUnit: 'm',
      factor: 0.001, offset: 0, timeField: 'sampledAt' }
    const dic = 'r4_depth_' + tag.toLowerCase()
    const productId = 'R4-SENSOR-' + tag
    const deviceId = 'R4-GAUGE-' + tag
    await checked(await page.request.post(api + '/dictionaries', { headers: command(), data: {
      dictCode: dic, label: '验收水位', version: '1', kind: 'timeseries',
      fields: [{ code: 'deviceCode', name: '设备', dataType: 'string', tag: 'ts_identity' },
        { code: 'sampledAt', name: '时间', dataType: 'timestamp', tag: 'ts_time' },
        { code: 'depth_mm', name: '深度', dataType: 'double', tag: 'ts_field', unit: 'mm' }],
    } }), 201)
    await checked(await engineer.request.post(api + '/iot/templates', { data: measurement }), 201)
    await checked(await engineer.request.post(api + '/iot/products', { headers: command(), data: {
      productId, version: '1', name: '验收水位仪', dictionaryCode: dic, topic: 'is3/acceptance/r4/' + tag,
      templateRef: { templateId: measurement.templateId, version: measurement.version },
    } }), 201)
    const sampledAt = new Date(Date.now() - 90_000).toISOString()
    const sampled = { deviceId, channel: 'h', seq: 1, sampledAt, payload: { depth_mm: 415 } }
    const prepared = await checked<{ previewId: string }>(await engineer.request.post(api + '/iot/previews', { data: {
      product: { productId, version: '1' }, bindings: [{ deviceId, channel: 'h', pointId }], messages: [sampled],
    } }), 200)
    await checked(await engineer.request.post(api + '/iot/bindings', { headers: command(), data: { previewId: prepared.previewId } }), 201)
    const row = Buffer.from('sampledAt,deviceId,channel,seq,payload\n' + sampledAt + ',' + deviceId + ',h,1,"{""depth_mm"":415}"\n')
    const preflight = await checked<{ bindingDigest: string }>(await engineer.request.post(api + '/monitoring/series/imports', {
      params: { pointId, dryRun: true }, headers: { 'Content-Type': 'application/octet-stream' }, data: row,
    }), 200)
    await checked(await engineer.request.post(api + '/monitoring/series/imports', {
      params: { pointId, dryRun: false, expectedBindingDigest: preflight.bindingDigest, expectedSha256: createHash('sha256').update(row).digest('hex') },
      headers: { 'Content-Type': 'application/octet-stream' }, data: row,
    }), 200)
    await checked(await operator.request.post(api + '/plans', { data: {
      planId: 'R4-EVACUATION', version: '1', hazard: '洪水', objectId: pointId, clause: '现场疏散第 7 条',
      condition: '汛期闸门测点发出警报', source: '闸门站应急疏散预案',
      bodyText: '收到闸门站警报后，人员沿防汛通道撤离，集合地点为北门铜柱集合区，值班员清点人数。',
      validFrom: new Date(Date.now() - 86_400_000).toISOString(), validUntil: new Date(Date.now() + 86_400_000).toISOString(),
    } }), 201)
    await upload(page, 'R4-PDF', 'evacuation-roster.pdf', 'application/pdf',
      pdf('Radio muster procedure: for a radio outage, check in at the Amber Gate 74 assembly checkpoint.'))
    await upload(page, 'R4-MODEL', 'acceptance-model.glb', 'model/gltf-binary', modelGlb())
    const scene = 'SC-R4-' + tag
    const model = { assetId: 'R4-MODEL', version: '1' }
    await checked(await page.request.post(api + '/scenes/' + scene + '/versions', { headers: command(), data: {
      sceneId: scene, version: '1', sceneMode: 'spatial-layers', model, gridVersion: '1', layers: ['site'],
      breaksM: [], colorRamp: ['#3690ff'], noData: -9999, rawUnit: 'm', timeField: 'simulationTime',
      objectId: pointId, view: { crs: 'EPSG:4326', eye: [121.50,31.28,500], target: [121.5015,31.2856,0], fovDeg: 45 },
      scopeObjectIds: [pointId], layerBindings: [], viewpoints: [], engineMode: 'builtin',
      spatialLayers: [{ layerId: 'site', kind: 'model', name: '验收模型', asset: model, visible: true, opacity: 1,
        anchor: { longitude: 121.5015, latitude: 31.2856, heightM: 0 } }],
    } }), 201)
    await checked(await page.request.post(api + '/scenes/' + scene + '/versions/1/publish', {
      headers: command(), data: { checkObjectId: pointId },
    }), 200)
    const models = await checked<Model<'AssistantModel'>[]>(await operator.request.get(r4Api + '/assistant/models'), 200)
    expect(models.find(item => item.provider === 'cloudflare_ai')).toMatchObject({ configured: true, enabled: true })
    await page.goto('/settings/ai-models')
    await page.getByTestId('p27-card-cloudflare_ai').getByTestId('p27-open-assistant').click()
    await expect(page).toHaveURL(/\/agent\/studio\?provider=cloudflare_ai$/, { timeout: 30_000 })
    await operator.goto('/agent/studio?provider=cloudflare_ai')
    await select(operator, 'assistant-object', pointId)
    const chat = operator.getByTestId('assistant-panel')
    await chat.getByTestId('assistant-index').click()
    await expect(chat.getByTestId('assistant-index-count')).toContainText('1', { timeout: 35_000 })
    await select(operator, 'assistant-source', 'evacuation-roster.pdf')
    await chat.getByTestId('assistant-index').click()
    await expect(chat.getByTestId('assistant-index-count')).toContainText('2', { timeout: 35_000 })

    async function ask(intent: string, question: string) {
      await select(operator, 'assistant-focus', intent)
      await chat.locator('textarea[data-testid="assistant-question"], [data-testid="assistant-question"] textarea').fill(question)
      await chat.getByTestId('assistant-send').click()
      await expect(chat.getByTestId('assistant-send')).toBeVisible({ timeout: 75_000 })
      const item = chat.getByTestId('assistant-conversation').locator('article').last()
      expect(await item.getByRole('alert').allTextContents()).toEqual([])
      return item
    }
    let item = await ask('测点数据', '请查询 ' + pointId + ' 的最新水位与单位。')
    await expect(item.getByTestId('assistant-answer')).toContainText('0.415')
    await item.getByTestId('assistant-citation').filter({ hasText: pointId }).click()
    await expect(chat.getByTestId('assistant-source-detail')).toContainText('0.415')
    item = await ask('知识检索', '闸门站汛期警报后，预案规定疏散到哪里集合？')
    await expect(item.getByTestId('assistant-answer')).toContainText('北门铜柱')
    await expect(item.getByTestId('assistant-citation').filter({ hasText: '闸门站应急疏散预案' })).toBeVisible()
    item = await ask('知识检索', 'When there is a radio outage, where does the muster procedure ask personnel to check in?')
    await expect(item.getByTestId('assistant-answer')).toContainText('Amber Gate 74')
    await item.getByTestId('assistant-citation').filter({ hasText: 'evacuation-roster.pdf' }).click()
    await expect(chat.getByTestId('assistant-source-detail')).toContainText('74')
    await expect(chat.getByTestId('assistant-source-detail')).toContainText(/第\s*1\s*页/)

    await ask('生成蓝图', '请用已发布场景 ' + scene + ' 为 ' + pointId + ' 起草洪水监测的场景蓝图，供人工审核。')
    const draft = chat.getByTestId('assistant-blueprint')
    await expect(draft).toBeVisible()
    expect(await checked<Model<'AssistantBlueprintEntry'>[]>(await operator.request.get(r4Api + '/assistant/blueprints'), 200)).toHaveLength(0)
    await draft.getByTestId('assistant-preview').click()
    await expect(draft.getByTestId('assistant-submit')).toBeEnabled()
    await draft.getByTestId('assistant-submit').click()
    await expect(draft).toContainText('待独立复核')
    const entries = await checked<Model<'AssistantBlueprintEntry'>[]>(await operator.request.get(r4Api + '/assistant/blueprints'), 200)
    expect(entries[0]?.draft.sceneDraft.model).toEqual(model)
    expect(entries[0]?.draft.sceneDraft.objectId).toBe(pointId)
    expect((await operator.request.post(r4Api + '/assistant/blueprints/' + entries[0].draft.blueprintId + '/approval',
      { data: { version: '1', resolvedConfirmations: [] }, headers: command() })).status()).toBe(403)
    await page.goto('/agent/studio')
    await page.getByTestId('assistant-queue-entry').first().click()
    await page.getByTestId('assistant-review').click()
    const review = page.getByTestId('assistant-blueprint')
    await expect(review.getByTestId('assistant-approve')).toBeVisible({ timeout: 30_000 })
    for (const checkbox of await review.locator('.assistant-checks .el-checkbox').all()) {
      await checkbox.click({ timeout: 8_000 })
      await expect(checkbox.getByRole('checkbox')).toBeChecked()
    }
    await expect(review.getByTestId('assistant-approve')).toBeEnabled()
    await review.getByTestId('assistant-approve').click()
    await expect(review).toContainText('已审批')
    await checked(await page.request.get(api + '/scenes/' + entries[0].draft.sceneDraft.sceneId + '/versions/1'), 200)
    expect((await checked<Model<'AuthSession'>>(await page.request.get(api + '/auth/me'), 200)).projectId).toBe(projectId)
  })
})
