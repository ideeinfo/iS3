import { createHash, randomUUID } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { zipSync, strToU8 } from 'fflate'
import { test, expect, type Page } from '@playwright/test'
import { accounts, asBrowser, requiredEnv, switchBrowserRole } from './official-runtime'

test.skip(process.env.IS3_DISPOSABLE_ACCEPTANCE !== '1', 'Uses a disposable seeded database')
const id = () => randomUUID().slice(0, 8)
const prefix = '/poc/v1/'
async function context(page: Page, projectId: string, role = 'project_admin') {
  expect((await page.request.post(prefix + 'auth/login', { data: {mode:'context', projectId, role} })).status()).toBe(200)
}
test('新工程显式基准、独立成员、撤销即时生效与审计', async ({ page, browser, baseURL }) => {
  const owner = await asBrowser(page, baseURL!)
  const other = await browser.newPage({ baseURL })
  try {
    await asBrowser(other, baseURL!, { role:'iot_engineer' })
    const projects = () => other.request.get(prefix + 'projects').then(r => r.json()).then(r => r.items.map((v:{projectId:string}) => v.projectId))
    const created = 'QA-M-' + id().toUpperCase()
    await page.goto('/projects/list')
    await page.getByTestId('p01-create-project').click()
    for (const [field,value] of Object.entries({id:created,name:'设施测量',case:'telemetry',lon:'7.1',lat:'46.2'})) await page.getByTestId('p01-new-'+field).fill(value)
    await page.getByTestId('p01-new-submit').click()
    await expect(page.getByText('请输入局部坐标系',{exact:true})).toBeVisible()
    await page.getByTestId('p01-new-crs').fill('LOCAL-SURVEY-A')
    await page.getByTestId('p01-new-datum').fill('DATUM-A')
    await page.getByTestId('p01-new-submit').click()
    await page.getByTestId('p01-switch-created').click()
    await expect(page.getByTestId('p01-current-project')).toContainText(created)
    expect(await projects()).not.toContain(created)
    const manager = await browser.newPage({baseURL})
    try {
      await asBrowser(manager, baseURL!, {role:'project_admin', username:'lin.data@is3.test'})
      const switched = await manager.request.post(prefix+'auth/login', {data:{mode:'context',projectId:created,role:'project_admin'}})
      expect(switched.status()).toBe(403)
    } finally { await manager.close() }
    const next = created + '-B'
    const body = {projectId:next,name:'B',nameEn:'B',caseId:'telemetry',originLon:7.2,originLat:46.3,localCrs:'LOCAL-SURVEY-B',verticalDatum:'DATUM-B'}
    expect((await page.request.post(prefix+'projects',{data:body})).status()).toBe(201)
    const state = (await (await page.request.get(prefix+'projects')).json()).items as {projectId:string;spatial:{localCrs:string;verticalDatum:string}}[]
    expect(state.find(p=>p.projectId===created)?.spatial).toMatchObject({localCrs:'LOCAL-SURVEY-A',verticalDatum:'DATUM-A'})
    expect(state.find(p=>p.projectId===next)?.spatial).toMatchObject({localCrs:'LOCAL-SURVEY-B',verticalDatum:'DATUM-B'})
    await page.getByTestId('p01-members').click()
    const panel=page.getByTestId('p01-members-panel')
    await expect(panel.getByText(owner.username,{exact:true})).toBeVisible()
    await panel.getByTestId('p01-member-account').fill(accounts.iot_engineer)
    await panel.getByRole('button',{name:'授予访问'}).click()
    await expect(panel.getByText(accounts.iot_engineer,{exact:true})).toBeVisible()
    expect(await projects()).toContain(created)
    expect(await projects()).not.toContain(next)
    await context(other, created, 'iot_engineer')
    expect((await other.request.get(prefix+'project-members')).status()).toBe(403)
    expect((await other.request.post(prefix+'project-members',{data:{username:owner.username}})).status()).toBe(403)
    expect((await other.request.delete(prefix+'project-members/'+owner.accountId)).status()).toBe(403)
    await panel.getByRole('row').filter({hasText:accounts.iot_engineer}).getByRole('button',{name:'撤销'}).click()
    await page.locator('.el-popconfirm__action .el-button--primary').click()
    await expect(panel.getByText(accounts.iot_engineer,{exact:true})).toHaveCount(0)
    expect((await other.request.get(prefix+'projects')).status()).toBe(401)
    const audit = await (await page.request.get(prefix+'project-members')).json()
    expect(audit.members.map((m:{accountId:string})=>m.accountId)).toEqual([owner.accountId])
    expect(audit.history.map((h:{action:string})=>h.action)).toEqual(['revokeProjectMember','grantProjectMember','grantProjectMember'])
  } finally { await other.close() }
})

function bundle(version: string, document: unknown) {
  const content = JSON.stringify(document)
  const record = {assetId:'PROJECT-SETUP',version,path:'setup.json',mediaType:'application/json',sha256:createHash('sha256').update(content).digest('hex')}
  return { name:version+'.zip', mimeType:'application/zip',buffer:Buffer.from(zipSync({'assets.json':strToU8(JSON.stringify({schemaVersion:1,assets:[record]})),'setup.json':strToU8(content)})) }
}
test('资料草稿跨刷新保留，发布按差异确认，0.004 阈值与实际分类一致',async({page,baseURL})=>{
  test.setTimeout(120000)
  await asBrowser(page,baseURL!)
  const head=async()=>(await (await page.request.get(prefix+'project-setup')).json())
  const initial=await head()
  const config=await (await page.request.get(prefix+'assets/PROJECT-SETUP/versions/'+initial.currentVersion+'/content')).json()
  const bad=structuredClone(config)
  delete bad.profile.surveyedFacility.anchor
  const candidate=structuredClone(config)
  candidate.profile.modelLayers[0].labelZh+=' QA'
  candidate.iot.points['PT-01'].raw=4
  candidate.iot.rules=[{operator:'>=',threshold:0.004,color:'#d93026',alarmLevel:'High'},{operator:'<',threshold:0.004,color:'#24854f',alarmLevel:'Normal'}]
  const version='qa.'+id()
  const tid=(s:string)=>page.getByTestId('p06-bundle-'+s)
  const stage=async(ver:string,doc:unknown)=>{
    await expect(tid('file')).toBeEnabled()
    await tid('file').setInputFiles(bundle(ver,doc))
    await expect(tid('list')).toContainText(ver)
    await tid('submit').click()
    await expect(tid('done')).toContainText('已暂存')
    await expect(tid('list').getByRole('row').filter({hasText:ver})).toContainText('已暂存')
    expect((await head()).generation).toBe(initial.generation)
    await expect(tid('publish')).toBeDisabled()
  }
  try {
    await page.goto('/data/explorer')
    await tid('open').click()
    await stage('bad.'+id(),bad)
    await tid('preview').click()
    await expect(tid('error')).toContainText('anchor')
    await expect(tid('publish')).toBeDisabled()
    await stage(version,candidate)
    await page.reload()
    await tid('open').click()
    await expect(tid('list')).toContainText(version)
    await expect(tid('done')).toContainText('已暂存')
    await tid('preview').click()
    for(const name of ['model/water-display','PT-01','iot/High'])await expect(tid('diff')).toContainText(name)
    expect((await head()).currentVersion).toBe(initial.currentVersion)
    await tid('publish').click()
    await expect(tid('done')).toContainText('配置已生效')
    await expect(tid('list').getByRole('row').filter({hasText:version})).toContainText('已生效')
    expect((await head()).currentVersion).toBe(version)
    await tid('panel').getByRole('button',{name:'关闭',exact:true}).click()
    await switchBrowserRole(page,'iot_engineer')
    await page.goto('/iot/twin-unify')
    await page.getByTestId('point-row-PT-01').click()
    await expect(page.locator('.binding-rules')).toContainText('0.004')
    for(const [raw,value,level] of [['3.9','0.0039','正常'],['4','0.004','高']]){
      const field=page.getByTestId('p09-raw').locator('input')
      await field.fill(raw);await field.press('Tab')
      await page.getByTestId('p09-preview').click()
      await expect(page.getByTestId('p09-value')).toContainText(value+' m')
      await expect(page.getByTestId('p09-sample-level')).toHaveText(level)
    }
  }finally{
    await context(page,initial.history[0]?.projectId ?? 'PRJ-SHATIN')
    const current=await head()
    if(current.currentVersion===version){
      const data={version:initial.currentVersion,expectedGeneration:current.generation}
      expect((await page.request.post(prefix+'project-setup/publications',{data})).status()).toBe(200)
      expect((await head()).currentVersion).toBe(initial.currentVersion)
    }
  }
})
test('实时窗口跨午夜读取新到样本并显示延迟，历史查询固定',async({page,baseURL})=>{
  const db=requiredEnv('IS3_DISPOSABLE_PG')
  expect(db).toMatch(/^is3-(?:first-batch|remaining)-[0-9a-f]+-db$/)
  await asBrowser(page,baseURL!,{role:'operator'})
  const times:string[][]=[]
  page.on('request',req=>{const url=new URL(req.url());if(url.pathname===prefix+'observations')times.push([url.searchParams.get('from')!,url.searchParams.get('to')!])})
  await page.clock.install({time:new Date('2031-06-01T15:59:50Z')})
  await page.goto('/iot/signal-lab')
  await page.getByTestId('p10-refresh').click()
  await expect.poll(()=>times.length).toBeGreaterThan(0)
  const historical=times[0]
  await Promise.all([
    page.waitForResponse(r=>new URL(r.url()).pathname === prefix+'observations' && r.url().includes('2031')),
    page.getByTestId('p10-time-mode').getByText('实时',{exact:true}).click()
  ])
  await expect(page.getByTestId('p10-freshness')).toContainText('暂无样本')
  const first=times.at(-1)!
  const inserted=execFileSync('docker',['--context','colima-is3-r3','exec','-i',db,'psql','-X','-v','ON_ERROR_STOP=1','-U','qa','-d','qa'],{input:`
    INSERT INTO observation (project_id,device_id,channel,sampled_at,seq,point_id,received_at,raw_hash,raw_json,raw_value,raw_unit,value_si,unit_si,quality,template_id,template_ver)
    SELECT project_id,'DEV-01','h','2031-06-01T16:00:00Z',98765,'PT-01','2031-06-01T16:00:02Z','batch-monitor-test','{}',4,'mm',0.004,'m','good',config_id,version
    FROM config_version WHERE project_id='PRJ-SHATIN' ORDER BY config_id,version LIMIT 1;
  `,encoding:'utf8'})
  expect(inserted).toContain('INSERT 0 1')
  await page.clock.fastForward(15000)
  await expect(page.getByTestId('p10-freshness')).toContainText('接收延迟 2 s')
  expect(Date.parse(times.at(-1)![0])).toBeGreaterThan(Date.parse(first[0]))
  expect(Date.parse(times.at(-1)![1])).toBeGreaterThan(Date.parse(first[1]))
  await page.getByTestId('p10-time-mode').getByText('历史',{exact:true}).click()
  await page.getByTestId('p10-refresh').click()
  await expect.poll(()=>times.at(-1)).toEqual(historical)
  const count=times.length
  await page.clock.fastForward(45000)
  expect(times.length).toBe(count)
})
