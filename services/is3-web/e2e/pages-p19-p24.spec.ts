import { createHash, randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { expect, test, type Page } from '@playwright/test'
import { accepted, api, asBrowser, fixtureSession, fixtureSetup, isAccountRoute, openAvatar, projectIds, sampleRequest,
  setLocale, setupPath, switchBrowserProject, switchBrowserRole, type Model, type Role } from './official-runtime'

const publisher = process.env.IS3_TEST_PUBLICATION_ID ?? 'PUB-01'
const batch = 'SYNC-01'
const bridgeSha = '62cfb00d81de9752435e1a271180bb7236c172048c16fb025805b998b85ffccc'

async function useRole(page: Page, baseUrl: string, role: Role) {
  await asBrowser(page, baseUrl, { role })
  await page.reload()
}

function observe(page: Page) {
  const paths: string[] = []
  const failures: string[] = []
  page.on('request', request => paths.push(new URL(request.url()).pathname))
  page.on('pageerror', error => failures.push(error.message))
  return () => {
    expect(paths.filter(path => /^\/(?:poc\/v1\/)?(?:mock|internal)\/|^\/mcp(?:\/|$)|^\/(?:poc\/v1\/)?ops\/audit$/.test(path))).toEqual([])
    expect(failures).toEqual([])
  }
}

async function act(page: Page, control: string, method: string, path: string, status: number) {
  const response = page.waitForResponse(item => new URL(item.url()).pathname === path && item.request().method() === method)
  await page.getByTestId(control).click()
  const reply = await response
  expect(reply.status(), `${method} ${path}`).toBe(status)
  return reply
}

async function setClock(page: Page, time: string) {
  await page.getByTestId('p24-clock').fill(time)
  await page.getByTestId('p24-apply-clock').click()
  await expect(page.getByTestId('p24-applied-clock')).toHaveText(time)
}

async function installP22Contract(page: Page, site: 'fixed' | 'vehicle') {
  const fixture = (file: string) => readFileSync(new URL(`../../../samples/${file}`, import.meta.url))
  const file = { assetId: 'BRIDGE', version: '1', byteSize: 283, sha256: bridgeSha, mediaType: 'application/json' }
  const authority = fixture('files/bridge-values.json')
  expect(authority.byteLength).toBe(file.byteSize)
  expect(createHash('sha256').update(authority).digest('hex')).toBe(file.sha256)
  let permit = false
  let state: 'new' | 'waitingFiles' | 'accepted' = 'new'
  let declaration = ''
  const calls: string[] = []
  await page.route('**/{api,poc}/v1/**', async route => {
    const request = route.request()
    const url = new URL(request.url())
    if (isAccountRoute(url.pathname)) return route.fallback()
    const path = url.pathname.replace('/poc/v1', '')
    const action = `${request.method()} ${path}`
    calls.push(action)
    const reply = (status: number, json: object) => route.fulfill({ status, json })
    const batchState = (status: string) => ({ batchId: batch, state: status, verifiedFiles: status === 'waitingFiles' ? 0 : 1,
      missing: status === 'waitingFiles' ? [{ assetId: file.assetId, version: file.version }] : [] })
    if (site === 'fixed' && action === 'GET /assets/BRIDGE/versions/1/content') {
      return route.fulfill({status:200,body:authority,contentType:'application/json'})
    }
    if (site === 'vehicle' && action === 'GET /results/RES-B01/values') {
      const simulationTime = url.searchParams.get('simulationTime')
      const values = new Map(JSON.parse(authority.toString()).frames as [string, number][])
      expect(Object.fromEntries(url.searchParams)).toMatchObject({ objectId: 'SPAN-01', gridVersion: 'G-B1', node: '128' })
      expect(values.has(simulationTime!)).toBeTruthy()
      const value = values.get(simulationTime!)!
      return reply(200, { resultId: 'RES-B01', objectId: 'SPAN-01', simulationTime, gridVersion: 'G-B1',
        quantity: 'verticalDisplacement', sourceValue: value, displayValue: value * 1000, sourceUnit: 'm', displayUnit: 'mm',
        quality: 'valid', indexLabel: 'node=128' })
    }
    if (site === 'fixed') {
      if (action === 'POST /offline/packages') {
        expect(request.headers()['idempotency-key']).toBeTruthy()
        expect(request.postDataJSON()).toEqual(JSON.parse(fixture('requests/prepareOffline.json').toString()))
        permit = true
        const assets = JSON.parse(fixture('assets.json').toString()) as { assetId: string, version: string }[]
        return reply(201, { packageId: 'OFF-01', ...request.postDataJSON(),
          assets: assets.filter(item => ['DISPLAY', 'MESH-B', 'BRIDGE'].includes(item.assetId) && item.version === '1') })
      }
      if (action === 'POST /offline/imports') {
        expect(permit).toBeTruthy()
        expect(request.headers()['idempotency-key']).toBeTruthy()
        const body = request.postDataJSON()
        expect(body).toEqual(JSON.parse(fixture('requests/syncSelected.json').toString()))
        if (state === 'new') { declaration = JSON.stringify(body); state = 'waitingFiles' }
        expect(JSON.stringify(body)).toBe(declaration)
        return reply(202, batchState(state === 'accepted' ? 'alreadyReceived' : state))
      }
      if (action === `PUT /offline/imports/${batch}/files/BRIDGE/versions/1`) {
        expect(state).toBe('waitingFiles')
        expect(request.headers()['content-type']).toBe('application/octet-stream')
        const bytes = request.postDataBuffer()!
        if (!bytes.equals(authority)) return reply(422, { code: 'ASSET_INTEGRITY_MISMATCH', message: 'Checksum mismatch' })
        state = 'accepted'
        return reply(200, batchState(state))
      }
      if (action === `GET /offline/imports/${batch}` && state !== 'new') return reply(200, batchState(state))
    }
    return reply(404, { code: 'FIXTURE_UNEXPECTED', message: `Unexpected ${site} request: ${action}` })
  })
  return () => expect(calls).toEqual(site === 'vehicle'
    ? ['GET /results/RES-B01/values', 'GET /results/RES-B01/values']
    : ['POST /offline/packages', 'POST /offline/imports', `PUT /offline/imports/${batch}/files/BRIDGE/versions/1`,
      'GET /assets/BRIDGE/versions/1/content', `PUT /offline/imports/${batch}/files/BRIDGE/versions/1`, `GET /offline/imports/${batch}`, 'POST /offline/imports'])
}

test.describe.configure({ mode: 'serial' })

async function checkMapNavigation(page: Page) {
  const map = page.getByTestId('shatin-map')
  const box = (await map.boundingBox())!
  const limit = (await page.getByRole('main').boundingBox())!
  expect(box.height).toBeGreaterThan(limit.height * .74)
  expect(box.y + box.height).toBeLessThanOrEqual(limit.y + limit.height + 1)
  await page.getByRole('button', { name: '放大地图', exact: true }).click()
  await expect(map).toHaveAttribute('data-zoom', '1.25')
  await page.mouse.move(box.x + box.width * .5, box.y + box.height * .62)
  await page.mouse.down()
  await page.mouse.move(box.x + box.width * .56, box.y + box.height * .65, { steps: 6 })
  await page.mouse.up()
  await expect(map).not.toHaveAttribute('data-offset', '0,0')
  await page.getByRole('button', { name: '重置地图', exact: true }).click()
  await expect(map).toHaveAttribute('data-offset', '0,0')
  await expect(map).toHaveAttribute('data-zoom', '1')
}


test('P19 verifies both physical sections before starting a child run', async ({ page, baseURL }) => {
  await asBrowser(page, baseURL!, { role: 'operator' })
  const clean = observe(page)
  await page.goto('/duty/triage?runId=R-W01&eventId=E-W01')
  await checkMapNavigation(page)
  await expect(page.getByTestId('p19-secondary')).toBeDisabled()
  await page.getByTestId('p19-inspect').click()
  await expect(page.getByTestId('p19-frame-0815')).toContainText('0.140 m')
  await expect(page.getByTestId('p19-frame-0815')).toContainText('3.340 m')
  await expect(page.getByTestId('p19-frame-0815')).toContainText('未越槛')
  await expect(page.getByTestId('p19-frame-0830')).toContainText('0.310 m')
  await expect(page.getByTestId('p19-frame-0830')).toContainText('3.510 m')
  await expect(page.getByTestId('p19-frame-0830')).toContainText('0.110 m')
  const runId = `R-S-P19-${randomUUID().slice(0, 10)}`
  await page.getByTestId('p19-child-id').fill(runId)
  const child = await act(page, 'p19-secondary', 'POST', '/poc/v1/runs', 202)
  expect(child.request().postDataJSON()).toMatchObject({ runId, parentRunId: 'R-W01', relation: 'secondary',
    inputs: [{ assetId: 'BOUND', version: '1' }, { assetId: 'ROOM', version: '1' }] })
  await expect(page.getByTestId('p19-child-state')).toContainText(runId)
  const idem = child.request().headers()['idempotency-key']
  expect(idem).toBeTruthy()
  await page.getByTestId('p19-trace').click()
  const row = page.locator('tr').filter({ has: page.getByTestId('p24-trace-row'), hasText: runId }).first()
  await expect(row).toContainText(idem!)
  await expect(row.getByRole('cell').nth(3)).toHaveText('202')
  await expect(row.getByTestId('p24-utc')).toHaveText(new Date(child.headers().date).toISOString())
  clean()
})

test('P20 draws the selected route and drafts from real plan evidence', async ({ page, baseURL }) => {
  await asBrowser(page, baseURL!, { role: 'operator' })
  const clean = observe(page)
  await page.goto('/duty/plans')
  await checkMapNavigation(page)
  const canvas = page.getByTestId('p20-map').locator('canvas')
  const old = await canvas.evaluate(element => (element as HTMLCanvasElement).toDataURL())
  await page.getByTestId('p20-route-beta').click()
  await expect(page.getByTestId('p20-map')).toHaveAttribute('data-route', 'beta')
  await expect.poll(() => canvas.evaluate(element => (element as HTMLCanvasElement).toDataURL())).not.toBe(old)
  const matched = await act(page, 'p20-search', 'POST', '/poc/v1/plans/search', 200)
  expect(matched.request().postDataJSON()).toMatchObject({ resultId: 'RES-W01', objectId: 'ENT-01' })
  await expect(page.getByTestId('p20-plan')).toContainText('PLAN-TRAIN-01')
  await page.getByTestId('p20-draft-id').fill(publisher)
  await page.getByTestId('p20-route-alpha').click()
  const confirmation = page.getByTestId('p20-confirm-plan')
  const checkbox = confirmation.getByRole('checkbox')
  const submit = page.getByTestId('p20-create-draft')
  await expect(submit).toBeDisabled()
  await confirmation.click()
  await page.getByTestId('p20-opinion').fill('北入口越槛，需要值守人员现场核查。')
  await expect(checkbox).toBeChecked()
  await expect(submit).toBeEnabled()
  await page.getByTestId('p20-route-beta').click()
  await expect(page.getByTestId('p20-map')).toHaveAttribute('data-route', 'beta')
  await expect(checkbox).not.toBeChecked()
  await expect(submit).toBeDisabled()
  await confirmation.click()
  const draft = await act(page, 'p20-create-draft', 'POST', '/poc/v1/publications', 201)
  expect(draft.request().postDataJSON()).toMatchObject({ publicationId: publisher, target: 'SIM-DISPLAY-01', mode: 'sandbox' })
  expect(draft.request().postDataJSON().content).toContain('PLAN-TRAIN-01')
  expect(draft.request().postDataJSON().content).toContain('[route=beta]')
  const draftState = page.getByTestId('p20-draft-state')
  await expect(draftState).toHaveAttribute('data-state', 'draft')
  await page.getByTestId('p20-route-alpha').click()
  await expect(draftState).toHaveCount(0)
  await expect(submit).toBeDisabled()
  clean()
})

test('P21 enforces two actors, genuine proof, and revoked dispatch rejection', async ({ page, baseURL }, info) => {
  await asBrowser(page, baseURL!, { role: 'operator' })
  const clean = observe(page)
  const path = `/poc/v1/publications/${publisher}`
  await page.goto(`/duty/issuance?publication=${encodeURIComponent(publisher)}`)
  await act(page, 'p21-load', 'GET', path, 200)
  await expect(page.getByTestId('p21-approve')).toBeDisabled()
  const forbidden = await page.request.post(`${path}/approve`, { data: sampleRequest('approvePublication'),
    headers: { Origin: new URL(baseURL!).origin, 'Idempotency-Key': `role-negative-${randomUUID()}` } })
  expect(forbidden.status()).toBe(403)
  expect(await forbidden.json()).toMatchObject({ code: 'FORBIDDEN_SCOPE' })
  const drafter = await api(baseURL!, 'IS3_TEST_SELF_SIGNER_FILE')
  try {
    const selfApproval = await drafter.post(`${path}/approve`, { data: sampleRequest('approvePublication'),
      headers: { 'Idempotency-Key': `p21-self-${publisher}` } })
    expect(selfApproval.status()).toBe(403)
    expect(await selfApproval.json()).toMatchObject({ code: 'FORBIDDEN_SCOPE', message: expect.stringContaining('草拟人') })
  } finally { await drafter.dispose() }

  await useRole(page, baseURL!, 'authorizer')
  await act(page, 'p21-load', 'GET', path, 200)
  await act(page, 'p21-approve', 'POST', `${path}/approve`, 200)
  await expect(page.getByTestId('p21-approval')).toHaveAttribute('data-state', 'approved')
  const worker = await api(baseURL!, 'IS3_TEST_WORKER_FILE')
  const terminal = await api(baseURL!, 'IS3_TEST_ADAPTER_FILE')
  const dispatch = (clock?: string) => worker.post(`${path}/dispatch`, {
    data: sampleRequest('dispatchSimulated'),
    headers: { 'Idempotency-Key': randomUUID(), ...(clock ? { 'X-Demo-Clock': clock } : {}) },
  })
  try {
    expect((await dispatch()).status()).toBe(200)
    expect((await terminal.post(`${path}/receipts`, {
      data: sampleRequest('recordReceipt'), headers: { 'Idempotency-Key': randomUUID() },
    })).status()).toBe(200)
    await act(page, 'p21-load', 'GET', path, 200)
    await expect(page.getByTestId('p21-delivery')).toContainText('已送达，待核实')
    const proof = sampleRequest<Model<'Receipt'>>('receiptWithEvidence')
    const { evidenceRef, ...withoutProof } = proof
    expect((await terminal.post(`${path}/receipts`, {
      data: withoutProof, headers: { 'Idempotency-Key': randomUUID() },
    })).status()).toBe(422)
    expect(evidenceRef).toMatchObject({ assetId: 'PROOF', version: '1' })
    expect((await terminal.post(`${path}/receipts`, {
      data: proof, headers: { 'Idempotency-Key': randomUUID() },
    })).status()).toBe(publisher === 'PUB-01' ? 200 : 422)
    await act(page, 'p21-load', 'GET', path, 200)
    await expect(page.getByTestId('p21-delivery')).toHaveAttribute('data-state', publisher === 'PUB-01' ? 'evidenced' : 'awaitingEvidence')
  await page.getByTestId('p21-sim-clock').click()
  await setClock(page, '2026-11-16T09:01:00+08:00')
  await page.goBack()
  await act(page, 'p21-load', 'GET', path, 200)
  await expect(page.getByTestId('p21-approval')).toHaveAttribute('data-state', 'expired')
  const expired = await dispatch('2026-11-16T09:01:00+08:00')
  expect(expired.status()).toBe(422)
  expect(await expired.json()).toMatchObject({ code: 'EXPIRED' })
  await page.getByTestId('p21-sim-clock').click()
  await setClock(page, '2026-11-16T08:35:00+08:00')
  await page.goBack()
  await act(page, 'p21-load', 'GET', path, 200)
  await useRole(page, baseURL!, 'authorizer')
  await act(page, 'p21-load', 'GET', path, 200)
  await page.getByTestId('p21-reason').fill('停止本次模拟。')
  let revocations = 0
  page.on('request', request => {
    if (request.method() === 'POST' && new URL(request.url()).pathname === `${path}/revoke`) revocations++
  })
  const confirmation = page.getByRole('dialog')
  await page.getByTestId('p21-revoke').click()
  await expect(confirmation).toContainText(publisher)
  await expect(confirmation).toContainText('停止本次模拟。')
  await page.screenshot({ path: info.outputPath('撤回确认.png') })
  await confirmation.getByRole('button', { name: '取消', exact: true }).click()
  await expect(confirmation).toBeHidden()
  expect(revocations).toBe(0)
  await page.getByTestId('p21-revoke').click()
  await act(page, 'p21-revoke-confirm', 'POST', `${path}/revoke`, 200)
  expect(revocations).toBe(1)
  await expect(page.getByTestId('p21-approval')).toHaveAttribute('data-state', 'revoked')
  expect((await dispatch()).status()).toBe(409)
  await expect(page.getByTestId('p21-dispatch')).toHaveCount(0)
  } finally { await Promise.all([worker.dispose(), terminal.dispose()]) }
  clean()
})

test('P21 按指定版本读取历史正文和持久回执，并清除不可读版本的详情', async ({ page, baseURL }) => {
  const publicationId = `PUB-P21-${randomUUID().slice(0, 8)}`
  const path = `/poc/v1/publications/${publicationId}`
  const detailsPath = (version: string) => `${path}/versions/${version}/details`
  const content = { '1': '第一版：沿北侧高地通行。', '2': '第二版：等待现场复核通行条件。' }
  const delivered = { ...sampleRequest<Model<'Receipt'>>('recordReceipt'), receiptId: 'ACK-P21-V1' }
  const drafter = await api(baseURL!, 'IS3_TEST_DRAFTER_FILE')
  const authorizer = await api(baseURL!, 'IS3_TEST_APPROVER_FILE')
  const worker = await api(baseURL!, 'IS3_TEST_WORKER_FILE')
  const terminal = await api(baseURL!, 'IS3_TEST_ADAPTER_FILE')
  try {
    for (const version of ['1', '2'] as const) {
      const body = { ...sampleRequest<Model<'Publication'>>('draftPublication'), publicationId, version, content: content[version] }
      await accepted(await drafter.post('/poc/v1/publications', {
        data: body, headers: { 'Idempotency-Key': `${publicationId}-draft-${version}` },
      }), 201)
      await accepted(await authorizer.post(`${path}/approve`, {
        data: { version }, headers: { 'Idempotency-Key': `${publicationId}-approve-${version}` },
      }), 200)
      await accepted(await worker.post(`${path}/dispatch`, {
        data: { version }, headers: { 'Idempotency-Key': `${publicationId}-dispatch-${version}` },
      }), 200)
      if (version === '1') {
        await accepted(await terminal.post(`${path}/receipts`, {
          data: delivered, headers: { 'Idempotency-Key': `${publicationId}-delivered-${version}` },
        }), 200)
      }
    }
    const owner = await accepted<Model<'PublicationDetails'>>(await drafter.get(detailsPath('1')), 200)
    expect(owner.publication).toMatchObject({ version: '1', content: content['1'] })
  } finally { await Promise.all([drafter.dispose(), authorizer.dispose(), worker.dispose(), terminal.dispose()]) }

  const clean = observe(page)
  const reads: string[] = []
  page.on('request', request => {
    const url = new URL(request.url())
    if (request.method() === 'GET' && url.pathname.startsWith(path)) reads.push(url.pathname)
  })
  await asBrowser(page, baseURL!, { role: 'authorizer' })
  await page.goto(`/duty/issuance?publication=${publicationId}`)
  const versionInput = page.getByTestId('p21-version')
  const notice = page.getByTestId('p21-content')
  const receipt = (stage: string) => page.getByTestId(`p21-receipt-${stage}`)
  const version2 = page.waitForResponse(response => new URL(response.url()).pathname === detailsPath('2'))
  const summary = await act(page, 'p21-load', 'GET', path, 200)
  expect(await summary.json()).toEqual({ publicationId, version: '2', approval: 'approved', delivery: 'awaitingEvidence', mode: 'sandbox' })
  expect((await version2).status()).toBe(200)
  await expect(notice).toContainText(content['2'])
  await expect(receipt('accepted')).toHaveAttribute('data-recorded', 'true')
  await expect(receipt('delivered')).toHaveAttribute('data-recorded', 'false')
  await expect(receipt('displayed')).toHaveAttribute('data-recorded', 'false')

  await versionInput.fill('1')
  await expect(notice).toHaveCount(0)
  const history = await act(page, 'p21-load', 'GET', detailsPath('1'), 200)
  const detail = await history.json() as Model<'PublicationDetails'>
  expect(detail).toMatchObject({
    state: { publicationId, version: '1', approval: 'approved', delivery: 'awaitingEvidence' },
    publication: { version: '1', content: content['1'], target: 'SIM-DISPLAY-01' },
    draftBy: 'POC-DUTY', approvedBy: 'POC-AUTHORIZER',
  })
  expect(detail.approvedAt).toBeTruthy()
  expect(detail.receipts.map(item => item.stage)).toEqual(['accepted', 'delivered'])
  expect(detail.receipts[1].receiptId).toBe(delivered.receiptId)
  expect(Date.parse(detail.receipts[1].occurredAt)).toBe(Date.parse(delivered.occurredAt))
  await expect(notice).toContainText(content['1'])
  await expect(notice).not.toContainText(content['2'])
  await expect(page.getByTestId('p21-history')).toBeVisible()
  await expect(page.getByTestId('p21-approve')).toBeDisabled()
  await expect(receipt('delivered')).toHaveAttribute('data-recorded', 'true')
  await expect(receipt('delivered')).toContainText(delivered.receiptId)
  await expect(receipt('displayed')).toHaveAttribute('data-recorded', 'false')

  await page.reload()
  await versionInput.fill('1')
  await act(page, 'p21-load', 'GET', detailsPath('1'), 200)
  await expect(notice).toContainText(content['1'])
  await expect(receipt('delivered')).toHaveAttribute('data-recorded', 'true')
  const missingReads = reads.length
  await versionInput.fill('99')
  await act(page, 'p21-load', 'GET', detailsPath('99'), 404)
  await expect(page.getByTestId('p21-error')).toContainText('404')
  await expect(notice).toHaveCount(0)
  await expect(receipt('delivered')).toHaveCount(0)
  expect(reads.slice(missingReads)).not.toContain(path)

  await useRole(page, baseURL!, 'viewer')
  await act(page, 'p21-load', 'GET', path, 200)
  await expect(notice).toHaveCount(0)
  const viewerReads = reads.length
  await versionInput.fill('1')
  await act(page, 'p21-load', 'GET', detailsPath('1'), 403)
  await expect(page.getByTestId('p21-error')).toContainText('403')
  await expect(notice).toHaveCount(0)
  await expect(receipt('delivered')).toHaveCount(0)
  expect(reads.slice(viewerReads)).not.toContain(path)
  clean()
})

test('P22 queries an isolated vehicle and accepts only verified selected bytes', async ({ page, browser, baseURL }) => {
  const fixtureMode = process.env.IS3_TEST_P22_CONTRACT_FIXTURE === '1'
  test.info().annotations.push({ type: 'vehicle evidence', description: fixtureMode ? 'Stateful browser contract fixture' : 'Independent live stack' })
  if (fixtureMode) await fixtureSession(page, ['operator', 'viewer'], 'fixed', 'bridge')
  else await asBrowser(page, baseURL!, { role: 'operator', project: 'bridge' })
  const clean = observe(page)
  const verifyFixed = fixtureMode ? await installP22Contract(page, 'fixed') : undefined
  await page.goto('/sites/vehicle-sync')
  await act(page, 'p22-prepare', 'POST', '/poc/v1/offline/packages', 201)
  await expect(page.getByTestId('p22-package')).toContainText('OFF-01')

  const vehicleUrl = fixtureMode ? page.url() : process.env.IS3_TEST_VEHICLE_URL
  if (!vehicleUrl) throw new Error('Start the isolated vehicle stack and provide IS3_TEST_VEHICLE_URL')
  const vehicle = await browser.newPage()
  try {
    if (fixtureMode) await fixtureSession(vehicle, ['operator', 'viewer'], 'vehicle', 'bridge')
    else await asBrowser(vehicle, vehicleUrl, { role: 'operator', project: 'bridge' })
    const verifyVehicle = fixtureMode ? await installP22Contract(vehicle, 'vehicle') : undefined
    const cleanVehicle = observe(vehicle)
    await vehicle.goto(new URL('/sites/vehicle-sync', vehicleUrl).href)
    await expect(vehicle.getByTestId('site-status')).toContainText('车载端')
    await expect(vehicle.getByTestId('site-status')).toContainText('离线自治')
    await vehicle.getByTestId('p22-local-result').fill(fixtureMode ? 'RES-B01' : process.env.IS3_TEST_VEHICLE_RESULT ?? 'RES-B01')
    await vehicle.getByTestId('p22-vehicle-read').click()
    await expect(vehicle.getByTestId('p22-local-values')).toContainText('2.00 mm')
    await expect(vehicle.getByTestId('p22-local-values')).toContainText('3.20 mm')
    cleanVehicle()
    verifyVehicle?.()
  } finally { await vehicle.close() }

  await act(page, 'p22-declare', 'POST', '/poc/v1/offline/imports', 202)
  await expect(page.getByTestId('p22-batch')).toHaveAttribute('data-state', 'waitingFiles')
  await page.getByTestId('p22-file').setInputFiles({ name: 'changed.json', mimeType: 'application/json', buffer: Buffer.from('{}') })
  const put = `/poc/v1/offline/imports/${batch}/files/BRIDGE/versions/1`
  await act(page, 'p22-upload', 'PUT', put, 422)
  await expect(page.getByTestId('p22-batch')).toHaveAttribute('data-state', 'waitingFiles')
  await page.getByTestId('p22-use-sample').click()
  const uploaded = await act(page, 'p22-upload', 'PUT', put, 200)
  expect(uploaded.request().headers()['content-type']).toBe('application/octet-stream')
  await expect(page.getByTestId('p22-batch')).toHaveAttribute('data-state', 'accepted')
  await act(page, 'p22-status', 'GET', `/poc/v1/offline/imports/${batch}`, 200)
  await act(page, 'p22-declare', 'POST', '/poc/v1/offline/imports', 202)
  await expect(page.getByTestId('p22-batch')).toHaveAttribute('data-state', 'alreadyReceived')
  clean()
  verifyFixed?.()
})

test('P23 验证配置草案预览、禁止自审、缺失资产拦截及独立复核', async ({ page, browser, baseURL }) => {
  await asBrowser(page, baseURL!, { role: 'project_admin' })
  const clean = observe(page)
  await page.goto('/agent/studio')
  await expect(page.getByTestId('p23-blueprint')).toHaveCount(0)
  await page.getByTestId('p23-switch-view').click()
  await act(page, 'p23-manifest', 'GET', '/api/v1/mcp/manifest', 200)
  for (const party of ['ours', 'chengjian', 'tongyan']) {
    await expect(page.getByTestId('p23-servers').locator(`[data-party="${party}"]`).first()).toBeVisible()
  }
  const draftInput = page.getByTestId('p23-blueprint')
  const candidate = JSON.parse(await draftInput.inputValue())
  const suffix = randomUUID().slice(0, 8)
  candidate.blueprintId = 'BP-P23-' + suffix
  candidate.sceneDraft.sceneId += '-' + suffix
  candidate.modelJobs[0].jobId += '-' + suffix
  candidate.modelJobs[0].version = 'qa-' + suffix
  candidate.twinGroups[0].groupId += '-' + suffix
  candidate.twinGroups[0].modelVersion = candidate.modelJobs[0].version
  candidate.iotTasks[0].taskCode += '-' + suffix
  await draftInput.fill(JSON.stringify(candidate))
  const preview = await act(page, 'p23-preview', 'POST', '/api/v1/blueprints/dry-run', 200)
  const { blueprintId, version } = await preview.json()
  await expect(page.getByTestId('p23-preview-state')).toHaveAttribute('data-state', 'dryRunPassed')
  const graph = page.getByTestId('p23-dag')
  await expect(graph.locator('[data-branch]')).toHaveCount(3)
  await expect(graph.locator('[data-branch="data"]')).toContainText('mon_water_depth v1')
  await expect(graph.locator('[data-branch="model"]')).toContainText(candidate.modelJobs[0].jobId + ' · DISPLAY')
  await expect(graph.locator('[data-branch="iot"]')).toContainText(candidate.iotTasks[0].taskCode + ' → mon_water_depth')
  await expect(graph).toContainText(candidate.twinGroups[0].groupId)
  await expect(graph).toContainText(candidate.sceneDraft.sceneId + ' v' + candidate.sceneDraft.version)
  const checks = page.getByTestId('p23-confirm-item')
  await setLocale(page, 'en-US')
  await expect(page.getByTestId('p23-preview')).toHaveText('Preview changes')
  await expect(graph.getByText('Model conversion', { exact: true })).toBeVisible()
  await expect(page.getByText('Registry rows 4 and 5 duplicate PT-01. Confirm which assignment to keep.')).toBeVisible()
  await setLocale(page, 'zh-CN')
  for (const check of await checks.all()) await expect(check.locator('input')).toBeDisabled()
  await expect(page.getByTestId('p23-human-confirm').locator('input')).toBeDisabled()
  await expect(page.getByTestId('p23-commit')).toBeDisabled()
  await expect(page.getByTestId('p23-review-action')).toContainText('草拟人')
  const operation = `/api/v1/blueprints/${blueprintId}/commit`
  const original = preview.request().headers()
  const denied = await page.request.post(operation, {
    headers: { ...(original.authorization ? { authorization: original.authorization } : {}),
      'Idempotency-Key': 'review-' + crypto.randomUUID() },
    data: { version, resolvedConfirmations: (await preview.json()).pendingConfirmations },
  })
  expect(denied.status()).toBe(403)

  const blockedDraft = preview.request().postDataJSON()
  blockedDraft.blueprintId = blueprintId + '-MISSING'
  blockedDraft.modelJobs[0].sourceAsset.assetId = 'P23-UNKNOWN-MODEL'
  await page.getByTestId('p23-blueprint').fill(JSON.stringify(blockedDraft, null, 2))
  await expect(page.getByTestId('p23-stale')).toBeVisible()
  await expect(graph).toHaveCount(0)
  await expect(page.getByTestId('p23-commit')).toBeDisabled()
  const blocked = await act(page, 'p23-preview', 'POST', '/api/v1/blueprints/dry-run', 200)
  expect(await blocked.json()).toMatchObject({ state: 'blocked' })
  await expect(page.getByTestId('p23-preview-state')).toHaveAttribute('data-state', 'blocked')
  await expect(page.getByTestId('p23-blockers')).toContainText('资产版本尚未登记：P23-UNKNOWN-MODEL / 1')
  await expect(page.getByTestId('p23-commit')).toBeDisabled()
  await setLocale(page, 'en-US')
  await expect(page.getByTestId('p23-blockers')).toContainText('Unregistered asset version: P23-UNKNOWN-MODEL / 1')

  const reviewer = await browser.newPage()
  try {
    await asBrowser(reviewer, baseURL!, { role: 'iot_engineer' })
    await reviewer.goto(new URL('/agent/studio?view=advanced', baseURL).href)
    await expect(reviewer.getByTestId('user-menu')).toContainText('钱物联')
    await reviewer.getByTestId('p23-blueprint').fill(JSON.stringify(preview.request().postDataJSON(), null, 2))
    const existing = await act(reviewer, 'p23-preview', 'POST', '/api/v1/blueprints/dry-run', 200)
    expect(await existing.json()).toMatchObject({ blueprintId, version, state: 'dryRunPassed' })
    await expect(reviewer.getByTestId('p23-commit')).toBeDisabled()
    for (const check of await reviewer.getByTestId('p23-confirm-item').all()) {
      await check.click()
    }
    await reviewer.getByTestId('p23-human-confirm').click()
    await act(reviewer, 'p23-commit', 'POST', operation, 201)
    await expect(reviewer.getByTestId('p23-committed')).toHaveAttribute('data-state', 'committed')
  } finally { await reviewer.close() }
  clean()
})

test('P24 keeps the apparatus menu and actual response clock distinct from the exercise clock', async ({ page, baseURL }) => {
  const session = await asBrowser(page, baseURL!, { role: 'project_admin' })
  const clean = observe(page)
  await page.goto('/ops/audit-and-shells')
  const counts = { '2-1': 3, '2-2': 4, '2-4': 4, '2-5': 4, '2-6': 3 }
  for (const [id, count] of Object.entries(counts)) {
    await page.getByTestId(`p24-shell-${id}`).click()
    await expect(page).toHaveURL(new RegExp(`\\?apparatus=${id}$`))
    await expect(page.getByTestId('p24-active-shell')).toContainText(id)
    const links = page.getByTestId('p24-shell-nav').getByRole('link')
    await expect(links).toHaveCount(count)
    await expect(page.getByTestId('navigation-toggle')).toBeVisible()
    await expect(page.getByTestId('current-project')).toBeVisible()
    for (const link of await links.all()) await expect(link).toHaveAttribute('href', /^\//)
  }
  const roleOptions = page.getByTestId('authorized-role').getByRole('button')
  expect(await roleOptions.count()).toBeLessThanOrEqual(session.allowedRoles.length)
  await expect(page.getByTestId('workspace-role-viewer')).toBeVisible()
  await expect(page.getByTestId('workspace-role-authorizer')).toHaveCount(0)
  const simulated = '2026-11-16T09:01:00+08:00'
  await setClock(page, simulated)
  const observed = await act(page, 'p24-probe', 'GET', '/poc/v1/open/assets', 200)
  expect(new URL(observed.url()).search).toBe('')
  expect(observed.request().headers()['x-demo-clock']).toBe(simulated)
  const trace = page.getByTestId('p24-trace-row').first().locator('xpath=ancestor::tr')
  await expect(trace).toContainText('GET /poc/v1/open/assets')
  await expect(trace.getByTestId('p24-duration')).toHaveText(/^\d+ ms$/)
  await expect(trace.getByTestId('p24-request-clock')).toHaveText(simulated)
  await expect(trace.getByTestId('p24-utc')).toHaveText(new Date(observed.headers().date).toISOString())
  await expect(trace.getByTestId('p24-utc')).not.toHaveText(new Date(simulated).toISOString())
  clean()
})


test('P24 按真实 UTC 时间排序并可搜索整份当前会话记录', async ({ page, context }) => {
  await fixtureSession(context, ['project_admin'])
  const epoch = Date.parse('2026-11-25T12:00:00Z')
  await page.route('**/{api,poc}/v1/project-audit-events*', route => route.fulfill({
    json: { items: [], total: 0 },
    headers: { date: new Date(epoch + 20_000).toUTCString() },
  }))
  let requests = 0
  await page.route('**/{api,poc}/v1/open/assets', route => route.fulfill({
    json: [],
    headers: { date: new Date(epoch + requests++ * 1000).toUTCString() },
  }))
  await page.goto('/ops/audit-and-shells')
  for (let index = 0; index < 12; index++) await act(page, 'p24-probe', 'GET', '/poc/v1/open/assets', 200)
  const stamps = page.getByTestId('p24-utc')
  const next = page.getByTestId('p24-pagination').locator('.btn-next')
  await expect(stamps).toHaveCount(10)
  await expect(stamps.first()).toHaveText('2026-11-25T12:00:11.000Z')
  await page.getByRole('columnheader', { name: '真实 UTC 时间' }).click()
  await expect(stamps.first()).toHaveText('2026-11-25T12:00:00.000Z')
  await next.click()
  await expect(stamps).toHaveCount(3)
  await expect(stamps.first()).toHaveText('2026-11-25T12:00:10.000Z')
  await expect(stamps.last()).toHaveText('2026-11-25T12:00:20.000Z')
  await expect(page.getByRole('row').filter({ hasText: 'GET /poc/v1/project-audit-events' })).toContainText('200')
  const search = page.getByTestId('p24-trace-search')
  await search.fill('open/assets 12:00:03')
  await expect(stamps).toHaveCount(1)
  await expect(stamps.first()).toHaveText('2026-11-25T12:00:03.000Z')
  await search.fill('no-matching-request')
  await expect(page.getByText('没有匹配的请求。')).toBeVisible()
})

test('P24 probes the configured batch and explains missing setup and role restrictions', async ({ page, context }) => {
  const session = await fixtureSession(context, ['operator', 'project_admin', 'viewer'], 'fixed', 'bridge')
  const id = 'RIDGE-FIELD-17'
  const setup = fixtureSetup(projectIds.bridge)
  const offline = setup.workflows.offline
  await context.route(setupPath, route => route.fulfill({ json: session.projectId === projectIds.bridge
    ? { ...setup, workflows: { ...setup.workflows, offline: { ...offline, transfer: { ...offline.transfer, batchId: id } } } }
    : fixtureSetup(session.projectId) }))
  const probes: string[] = []
  await page.route('**/{api,poc}/v1/offline/imports/*', route => {
    probes.push(new URL(route.request().url()).pathname)
    return route.fulfill({ json: { batchId: id, state: 'accepted', verifiedFiles: 3, missing: [] } })
  })
  await page.goto('/ops/audit-and-shells')
  await expect(page.getByTestId('p24-probe-batch')).toContainText(id)
  await act(page, 'p24-probe', 'GET', '/poc/v1/offline/imports/' + id, 200)
  await expect(page.getByTestId('p24-result')).toContainText('3 项')
  await switchBrowserProject(page, 'energy')
  await expect(page.getByTestId('p24-probe-unavailable')).toHaveText('当前工程尚未配置离线批次。')
  await expect(page.getByTestId('p24-probe')).toBeDisabled()
  await expect(page.getByTestId('p24-result')).toHaveCount(0)
  await switchBrowserRole(page, 'project_admin')
  await page.getByTestId('p24-probe-type').click()
  await page.getByRole('option', { name: '离线批次' }).click()
  await expect(page.getByTestId('p24-probe-unavailable')).toContainText('需要现场运维岗位')
  await expect(page.getByTestId('p24-probe')).toBeDisabled()
  expect(probes).toEqual(['/poc/v1/offline/imports/' + id])
})
