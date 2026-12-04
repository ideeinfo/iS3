const { expect } = require('../services/is3-web/node_modules/@playwright/test')
const { join } = require('node:path')

async function verifyDutyWorkflow(page, origin, projectId, setup, folder) {
  const duty = setup.workflows?.duty
  const fixtures = { duty: 'chen.duty', authorizer: 'wang.authorizer', worker: 'wu.worker', adapter: 'zheng.adapter' }
  const tid = id => page.getByTestId(id)
  async function signIn(role, path) {
    const response = await page.request.post(origin + '/poc/v1/auth/login', {
      headers: { Origin: origin }, data: { mode: 'password', username: fixtures[role] + '@is3.test',
        password: process.env.IS3_AUTH_SEED_PASSWORD, projectId, role },
    })
    expect(response.status()).toBe(200)
    expect(await response.json()).toMatchObject({projectId, role})
    await page.goto(origin + path)
    await expect(tid('user-menu')).toBeVisible()
  }
  async function action(control, suffix, expected) {
    const [response] = await Promise.all([
      page.waitForResponse(r => new URL(r.url()).pathname.endsWith(suffix) && r.request().method() === 'POST', {timeout:15000}),
      tid(control).click({timeout:15000}),
    ])
    const body = await response.json()
    expect(response.status(), suffix + ' ' + (body.code ?? '') + ' ' + (body.message ?? '')).toBe(expected)
    return body
  }
  async function readNotice() {
    await tid('p21-load').click()
    await expect(tid('p21-approval')).toHaveAttribute('data-state', /draft|approved/)
  }
  const capture = name => page.screenshot({path:join(folder, name + '.png'),animations:'disabled'})
  await signIn('duty','/duty/triage')
  if (!duty) {
    for (const [route, control] of [['triage','p19-inspect'],['plans','p20-search'],['issuance','p21-load']]) {
      await page.goto(origin + '/duty/' + route)
      await expect(page.locator('main .el-empty')).toBeVisible()
      await expect(tid(control)).toHaveCount(0)
    }
    return { configured: false }
  }
  const triage = duty.triage
  await tid('p19-inspect').click()
  const manifest = await (await page.request.get(origin + '/poc/v1/results/' + encodeURIComponent(triage.resultId) + '/manifest')).json()
  const values = []
  for (const frame of manifest.files) {
    const time = frame.simulationTime
    const label = new Intl.DateTimeFormat('en-GB',{timeZone:triage.timeZone,hour:'2-digit',minute:'2-digit'}).format(new Date(time))
    const query = new URLSearchParams({ simulationTime:time, objectId:triage.objectId, gridVersion:triage.gridVersion, ...triage.index })
    const result = await page.request.get(origin + '/poc/v1/results/' + encodeURIComponent(triage.resultId) + '/values?' + query)
    expect(result.status()).toBe(200)
    const sample = await result.json()
    expect(sample.sourceUnit).toBe(triage.unit)
    const row = tid('p19-frame-' + label.replace(':',''))
    await expect(row).toContainText(sample.sourceValue.toFixed(triage.section ? 3 : 2) + ' ' + triage.unit)
    if (triage.section) {
      const excess = Math.max(0,triage.section.groundM + sample.sourceValue - triage.section.sillM)
      await expect(row).toContainText(excess.toFixed(3) + ' m')
    } else {
      await expect(row).toContainText(sample.sourceValue > triage.threshold ? '超限' : '正常')
    }
    values.push({ time, value:sample.sourceValue, unit:sample.sourceUnit })
  }
  await capture('25-duty-triage')
  await page.goto(origin + '/duty/plans')
  const plans = await action('p20-search','/plans/search',200)
  const matched = duty.referencePlans.find(plan => plans.items.some(row => row.planId === plan.planId && row.version === plan.version))
  expect(matched).toBeTruthy()
  await expect(tid('p20-plan').first()).toContainText(matched.planId)
  if (duty.routes?.length) {
    const last = duty.routes.at(-1)
    await tid('p20-route-' + last.id).click()
    await expect(tid('p20-map')).toHaveAttribute('data-route',last.id)
  } else await expect(page.locator('[data-testid^="p20-route-"]')).toHaveCount(0)
  await tid('p20-opinion').fill('演练核验：按本工程源帧及适用条款复核。')
  await tid('p20-confirm-plan').click()
  const draft = await action('p20-create-draft','/publications',201)
  expect(draft.publicationId).toBe(duty.publication.publicationId)
  await capture('26-duty-draft')
  const noticePath = '/duty/issuance?publication=' + encodeURIComponent(draft.publicationId)
  await page.goto(origin + noticePath)
  await readNotice()
  await expect(tid('p21-approve')).toBeDisabled()
  await signIn('authorizer', noticePath); await readNotice()
  await action('p21-approve','/approve',200)
  await signIn('worker', noticePath); await readNotice()
  await action('p21-dispatch','/dispatch',200)
  await signIn('adapter', noticePath); await readNotice()
  await action('p21-delivered','/receipts',200)
  await action('p21-displayed','/receipts',200)
  await signIn('duty', noticePath); await readNotice()
  await expect(tid('p21-delivery')).toHaveAttribute('data-state','evidenced')
  await expect(page.locator('main')).toContainText(duty.displayed.evidenceRef.assetId)
  await capture('27-duty-receipt')
  return { configured:true, result:triage.resultId, values, plan:matched.planId, publication:draft.publicationId,
    target:duty.publication.target, evidence:duty.displayed.evidenceRef, delivery:'evidenced' }
}
module.exports = { verifyDutyWorkflow }
