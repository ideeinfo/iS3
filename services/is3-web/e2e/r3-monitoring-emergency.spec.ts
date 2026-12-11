import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { expect, request, test, type APIResponse, type Page } from '@playwright/test'
import { asBrowser } from './official-runtime'

const projectId = process.env.IS3_R3_ACCEPTANCE_PROJECT
const ingestionOrigin = process.env.IS3_R3_INGEST_ORIGIN
const placementFixture = process.env.IS3_R3_PLACEMENT_FIXTURE
const prefix = '/poc/v1'
function field(page: Page, id: string) {
  return page.locator(`[data-testid="${id}"] :is(input, textarea), :is(input, textarea)[data-testid="${id}"]`)
}
function command() { return { 'Idempotency-Key': randomUUID() } }
function localDate(time: number) {
  return new Date(time - new Date(time).getTimezoneOffset() * 60_000).toISOString().slice(0,16)
}
async function checked<T>(response: APIResponse, status: number): Promise<T> {
  if (response.status() !== status) {
    const code = (await response.json().catch(() => ({})) as { code?: string }).code
    throw new Error(`${new URL(response.url()).pathname} · 期望 ${status}，收到 ${response.status()} ${code ?? ''}`)
  }
  return status === 204 ? undefined as T : await response.json() as T
}

test('R3 时序补录、实时告警、空间标绘与双岗正式投递', async ({ page, browser, baseURL }) => {
  test.skip(!projectId || !ingestionOrigin || !placementFixture, '此闭环需要独立验收工程、内网物联入口、测点位置和接收服务')
  if (!projectId || !ingestionOrigin || !placementFixture) return
  if (!/^PRJ-R3-(LOCAL|PUBLIC)-[A-F0-9]{8}$/.test(projectId)) throw new Error('R3 测试工程编号格式无效')
  test.setTimeout(200_000)
  await asBrowser(page, baseURL!, { clock: null })
  const suffix = randomUUID().slice(0,8).toUpperCase()
  const pointId = 'PT-R3-' + suffix
  const deviceId = 'DEV-R3-' + suffix
  const unit = 'm'
  const productId = 'R3-METER-' + suffix
  const templateId = 'R3-MM-' + suffix
  const dictCode = 'r3_depth_' + suffix.toLowerCase()
  const password = 'R3!' + randomUUID()
  const accounts: string[] = []
  let tokenId: string | undefined
  let projectCreated = false
  const contexts = await Promise.all([browser.newContext(), browser.newContext(), browser.newContext()])
  const [engineer, operator, authorizer] = await Promise.all(contexts.map(context => context.newPage()))
  try {
    const create = await page.request.post(prefix + '/projects', { headers: command(), data: {
      projectId, name: 'R3 验收水位工程', nameEn: 'R3 Monitoring Acceptance', caseId: '河道监测验收', originLon: 121.5015,
      originLat: 31.2856, localCrs: 'ENU', verticalDatum: 'WGS84', defaultView: {},
    } })
    if (create.status() === 409) {
      await checked(await page.request.post(prefix + '/projects/' + projectId + '/restore'),200)
    } else await checked(create,201)
    projectCreated = true
    await checked(await page.request.post(prefix + '/auth/login', { data: { mode: 'context', projectId } }),200)

    async function provision(role: 'iot_engineer' | 'operator' | 'authorizer' | 'adapter', target?: Page) {
      const username = 'r3-' + role + '-' + suffix.toLowerCase()
      const user = await checked<{accountId:string}>(await page.request.post(prefix + '/admin/users', { data: {
        username, displayName: username, principalType: target ? 'human' : 'service', defaultRole: role,
        allowedRoles: target ? [role,'viewer'] : [role], initialPassword: target ? password : undefined, projectIds: [projectId],
      } }),201)
      accounts.push(user.accountId)
      if (target) await checked(await target.request.post(prefix + '/auth/login', {
        data: { mode:'password', username, password, role, projectId },
      }),200)
      return user.accountId
    }
    await provision('iot_engineer',engineer)
    await provision('operator',operator)
    await provision('authorizer',authorizer)
    const deviceService = await provision('adapter')
    const access = await checked<{ tokenId: string; plainToken: string }>(await page.request.post(prefix + '/admin/service-tokens', {
      data: { name: 'R3 验收采集服务', accountId: deviceService, roleName:'iot_ingest_bot', projectScope:[projectId], expiresInDays:1 },
    }),201)
    tokenId = access.tokenId

    await checked(await page.request.post(prefix + '/objects', { headers: { 'X-Project-Id': projectId },
      data: { objectId: pointId, name: '验收水位测点 ' + suffix, kind: 'point' },
    }),201)
    const placement = execFileSync(placementFixture,[projectId,pointId],{ encoding:'utf8',timeout:15_000 })
    expect(placement).toContain(pointId)
    await checked(await page.request.post(prefix + '/dictionaries', { headers: command(), data: {
      dictCode, version:'1', kind:'timeseries', label:'验收水位',
      fields:[{code:'deviceCode',name:'设备',dataType:'string',tag:'ts_identity'},
        {code:'sampledAt',name:'时间',dataType:'timestamp',tag:'ts_time'},
        {code:'depth_mm',name:'深度',dataType:'double',tag:'ts_field',unit:'mm'}],
    } }),201)
    await checked(await engineer.request.post(prefix + '/iot/templates', { data: {
      templateId,version:'1',field:'depth_mm',sourceUnit:'mm',targetUnit:unit,factor:.001,offset:0,timeField:'sampledAt',
    } }),201)
    await checked(await engineer.request.post(prefix + '/iot/products', { headers: command(), data: {
      productId,version:'1',name:'验收水位仪',dictionaryCode:dictCode,topic:'is3/acceptance/r3/' + suffix,
      templateRef:{templateId,version:'1'},
    } }),201)

    const sampled = (seq: number, value: number, time: number) => ({
      deviceId,channel:'h',seq,sampledAt:new Date(time).toISOString(),payload:{depth_mm:value},
    })
    const historyAt = Date.now()-180_000
    const preview = await checked<{ previewId:string }>(await engineer.request.post(prefix + '/iot/previews', { data: {
      product:{productId,version:'1'},bindings:[{deviceId,channel:'h',pointId}],messages:[sampled(1,120,historyAt)],
    } }),200)
    await checked(await engineer.request.post(prefix + '/iot/bindings', { headers: command(), data: { previewId:preview.previewId } }),201)

    await engineer.goto('/iot/signal-lab')
    await engineer.getByText('告警规则',{exact:true}).first().click()
    await engineer.getByTestId('r3-add-rule').click()
    await field(engineer,'r3-rule-name').fill('水位超限 ' + suffix)
    await engineer.getByTestId('r3-rule-point').click()
    await engineer.getByRole('option').filter({ hasText: pointId }).click()
    await field(engineer,'r3-rule-limit').fill('0.50')
    await field(engineer,'r3-rule-unit').fill(unit)
    await engineer.getByTestId('r3-rule-save').click()
    await expect(engineer.getByText('规则已保存。',{exact:true})).toBeVisible({timeout:15_000})

    await engineer.getByText('时序数据',{exact:true}).first().click()
    const upload = Buffer.from(`sampledAt,deviceId,channel,seq,payload\n${new Date(historyAt).toISOString()},${deviceId},h,1,"{""depth_mm"":120}"\n`)
    await engineer.locator('.series-import input[type=file]').setInputFiles({name:'water-history.csv',mimeType:'text/csv',buffer:upload})
    await engineer.getByTestId('r3-history-preview').click()
    await expect(engineer.getByTestId('r3-history-result')).toContainText('有效 1')
    await engineer.getByTestId('r3-history-commit').click()
    await expect(engineer.getByTestId('r3-series-status')).toContainText('已补录 1')
    await engineer.getByTestId('r3-series-resolution').click()
    await engineer.getByRole('option',{name:'原始观测'}).click()
    await field(engineer,'r3-series-from').fill(localDate(Date.now()-480_000))
    await field(engineer,'r3-series-to').fill(localDate(Date.now()+120_000))
    await engineer.getByTestId('r3-series-query').click()
    await expect(engineer.getByTestId('r3-series-table')).toContainText('0.12')
    await engineer.getByRole('button',{name:'标记毛刺'}).click()
    await field(engineer,'r3-correction-reason').fill('手工比对')
    await engineer.getByTestId('r3-correction-save').click()
    await expect(engineer.getByTestId('r3-series-table')).toContainText('已剔除毛刺')
    for (const format of ['csv','xlsx']) {
      const download = engineer.waitForEvent('download')
      await engineer.getByTestId('r3-export-' + format).click()
      expect((await download).suggestedFilename()).toBe('observations.' + format)
    }

    await operator.goto('/scenes/cockpit')
    const bell = operator.getByTestId('monitoring-bell')
    await expect(bell).toHaveAttribute('data-connected','true',{timeout:25_000})
    const viewport = operator.getByTestId('spatial-layer-viewport')
    await expect(viewport).toHaveAttribute('data-state','ready',{timeout:35_000})
    const gateway = await request.newContext({ baseURL: ingestionOrigin, extraHTTPHeaders: {
      Authorization: 'Bearer ' + access.plainToken, 'X-Project-Id': projectId,
    } })
    try {
      const start = Date.now()
      await checked(await gateway.post(prefix + '/observations', { data:sampled(2,820,Date.now()) }),200)
      await expect(operator.getByTestId('p17-live-alerts')).toContainText(pointId,{timeout:3000})
      await expect(viewport).toHaveAttribute('data-alert-markers',pointId,{timeout:3000})
      const elapsed=Date.now()-start
      console.log('从采集请求至驾驶舱测点高亮 ' + elapsed + ' 毫秒')
      expect(elapsed).toBeLessThan(3000)
    } finally { await gateway.dispose() }

    await bell.click()
    await operator.getByTestId('monitoring-alert-' + pointId).getByRole('button',{ name:'转研判事件' }).click()
    await expect(operator).toHaveURL(/\/duty\/triage\?/)
    const eventId = new URL(operator.url()).searchParams.get('eventId')
    expect(eventId).toBeTruthy()
    await operator.locator(`[data-event="${eventId}"]`).getByTestId('r3-open-plot').click()
    await expect(operator.getByTestId('spatial-layer-viewport')).toHaveAttribute('data-state','ready',{timeout:35_000})
    const canvas = operator.getByTestId('spatial-layer-viewport').locator('canvas').first()
    const bounds = await canvas.boundingBox()
    expect(bounds).toBeTruthy()
    for (const [kind, clicks] of [
      ['risk',[[.42,.41],[.54,.44],[.44,.56]]], ['route',[[.47,.5],[.56,.55]]],
    ] as const) {
      await operator.getByTestId('r3-plot-' + kind).click()
      for (const [x,y] of clicks) await canvas.click({ position: { x:bounds!.width*x,y:bounds!.height*y } })
      await expect(operator.getByTestId('r3-plot-vertices')).toContainText(String(clicks.length))
      await operator.getByTestId('r3-plot-save').click()
      await expect(operator.getByTestId('r3-emergency-status')).toContainText('标绘已保存')
    }
    const shapes = await checked<unknown[]>(await operator.request.get(prefix + '/emergency/events/' + eventId + '/plots'),200)
    expect(shapes).toHaveLength(2)
    await operator.getByTestId('r3-open-issuance').click()
    await expect(operator.getByTestId('r3-save-draft')).toBeEnabled()
    await operator.getByTestId('r3-save-draft').click()
    await expect(operator.getByTestId('r3-approval-state')).toHaveAttribute('data-state','draft')
    const pub = await checked<{ publicationId: string; version: string }[]>(await operator.request.get(
      prefix + '/emergency/events/' + eventId + '/publications'),200)
    const publicationId = pub[0]!.publicationId
    const version = pub[0]!.version
    const early = await operator.request.post(prefix + '/emergency/publications/' + publicationId + '/versions/' + version + '/dispatch')
    expect(early.status()).toBe(409)
    await authorizer.goto(operator.url())
    await authorizer.getByTestId('r3-approve').click()
    await expect(authorizer.getByTestId('r3-approval-state')).toHaveAttribute('data-state','approved')
    await operator.reload()
    await operator.getByTestId('r3-dispatch').click()
    await expect(operator.getByTestId('r3-delivery')).toHaveAttribute('data-state','accepted',{timeout:30_000})
    await operator.getByTestId('r3-confirm-open').click()
    await field(operator,'r3-confirm-reference').fill('回执验收-' + suffix)
    await operator.getByTestId('r3-confirm-save').click()
    await expect(operator.getByTestId('r3-delivery')).toHaveAttribute('data-state','confirmed')
    await operator.getByTestId('r3-sandbox').click()
    await expect(operator.getByTestId('r3-emergency')).toHaveAttribute('data-mode','sandbox')
    await expect(operator.getByText(publicationId,{exact:false})).toHaveCount(0)
  } finally {
    await Promise.all(contexts.map(context => context.close()))
    if (tokenId) await checked(await page.request.post(prefix + '/admin/service-tokens/' + tokenId + '/revoke'),204)
    for (const id of accounts) await checked(await page.request.post(prefix + '/admin/users/' + id + '/status', { data:{status:'disabled'} }),204)
    if (projectCreated) await checked(await page.request.post(prefix + '/projects/' + projectId + '/archive'),200)
  }
})
