import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import { asBrowser } from './official-runtime'

test.skip(process.env.IS3_DISPOSABLE_ACCEPTANCE !== '1', 'Requires an isolated seeded project')
const api = '/poc/v1/'
test('两个浏览器编辑同一绑定，冲突后重新读取；另一会话按工程查询历史', async ({ page, browser, baseURL }) => {
  const second = await browser.newPage({baseURL})
  const audit = await browser.newPage({baseURL})
  try {
    await asBrowser(page,baseURL!,{role:'iot_engineer',project:'bridge'})
    await asBrowser(second,baseURL!,{role:'project_admin',project:'bridge'})
    for (const editor of [page,second]) {
      await editor.goto('/iot/twin-unify')
      await editor.getByTestId('point-row-C01').click()
      await expect(editor.getByTestId('p09-geometry')).toHaveAttribute('data-state','ready')
      await expect(editor.getByTestId('p09-submit')).toBeEnabled()
    }
    async function submit(editor: typeof page, status:number) {
      const received=editor.waitForResponse(r=>new URL(r.url()).pathname===api+'iot/twin-bindings:unify')
      await editor.getByTestId('p09-submit').click()
      const response=await received
      expect(response.status(), await response.text()).toBe(status)
      return response.json()
    }
    const first=await submit(page,200)
    const stale=await submit(second,409)
    expect(stale.code).toBe('BINDING_REVISION_CONFLICT')
    await second.getByTestId('p09-reload-binding').click()
    await expect(second.getByTestId('p09-submit')).toBeEnabled()
    const current=await submit(second,200)
    expect(current.revision).toBe(first.revision+1)
    await second.getByText('修订记录',{exact:false}).first().click()
    await expect(second.locator('.binding-history')).toContainText('原位置')
    const path=api+'iot/twin-bindings/'+encodeURIComponent(first.bindingId)+'/revisions'
    const history=await (await page.request.get(path)).json()
    expect(history.items[0]).toMatchObject({revision:current.revision,before:{pointId:'C01'},after:{pointId:'C01'}})
    expect(history.items[0].actor).not.toBe(history.items[1].actor)
    await asBrowser(audit,baseURL!,{role:'project_admin',project:'bridge'})
    await audit.goto('/ops/audit-and-shells')
    await audit.getByTestId('audit-actor').fill(history.items[0].actor)
    await expect(audit.getByTestId('project-audit')).toContainText(first.bindingId)
    const logged=await (await audit.request.get(api+'project-audit-events',{params:{actor:history.items[0].actor,action:'unifyIotTwinBinding',limit:1}})).json()
    expect(logged.items[0]).toMatchObject({target:first.bindingId,revision:String(current.revision),previousRevision:String(first.revision)})
    const denied=await page.request.get(api+'project-audit-events')
    expect(denied.status()).toBe(403)
    await asBrowser(audit,baseURL!,{role:'project_admin',project:'energy'})
    const other=await (await audit.request.get(api+'project-audit-events',{params:{action:'unifyIotTwinBinding'}})).json()
    expect(other.items).not.toContainEqual(expect.objectContaining({target:first.bindingId}))
  } finally {await second.close();await audit.close()}
})

test('独立会话区分发布与切回并校验时间过滤', async({page,browser,baseURL})=>{
  const reader=await browser.newPage({baseURL})
  await asBrowser(page,baseURL!,{role:'project_admin',project:'energy'})
  const state=async()=> (await page.request.get(api+'project-setup')).json()
  const start=await state(), version='qa.'+randomUUID().slice(0,8)
  const config=await (await page.request.get(api+'assets/PROJECT-SETUP/versions/'+start.currentVersion+'/content')).json()
  const change={version,expectedGeneration:start.generation,configuration:config}
  try {
    expect((await page.request.post(api+'project-setup/preview',{data:change})).status()).toBe(200)
    const res=await page.request.post(api+'project-setup/publications',{data:change});expect(res.status(),await res.text()).toBe(200)
    expect((await state()).currentVersion).toBe(version)
  } finally {
    const now=await state()
    if(now.currentVersion===version){
      const response=await page.request.post(api+'project-setup/publications',{data:{version:start.currentVersion,expectedGeneration:now.generation}})
      expect(response.status()).toBe(200)
    }
  }
  try{
    await asBrowser(reader,baseURL!,{role:'project_admin',project:'energy'})
    const events=async(params:Record<string,string>)=>(await reader.request.get(api+'project-audit-events',{params})).json()
    expect((await events({action:'publishProjectSetup'})).items).toContainEqual(expect.objectContaining({revision:version,previousRevision:start.currentVersion}))
    expect((await events({action:'rollbackProjectSetup'})).items).toContainEqual(expect.objectContaining({revision:start.currentVersion,previousRevision:version}))
    expect((await events({from:'2199-01-01T00:00:00Z'})).total).toBe(0)
    expect((await reader.request.get(api+'project-audit-events',{params:{from:'2030-01-01T00:00:00Z',to:'2020-01-01T00:00:00Z'}})).status()).toBe(422)
  }finally{await reader.close()}
})
