const { chromium, expect } = require('../services/is3-web/node_modules/@playwright/test')
const { mkdirSync, writeFileSync } = require('node:fs')
const { join } = require('node:path')

async function main() {
  const origin = process.env.IS3_GUIDE_WEB
  const report = process.env.IS3_GUIDE_REPORT
  const [projectId, otherProject, modelPoint, gisPoint] = process.argv.slice(2)
  if (!report || !origin || !projectId || !otherProject || projectId === otherProject || !modelPoint || !gisPoint)
    throw Error('指定两个隔离演练工程、模型和 GIS 测点，以及 IS3_GUIDE_WEB、IS3_GUIDE_REPORT')
  const password = process.env.IS3_AUTH_SEED_PASSWORD
  if (!password) throw Error('须提供测试环境的种子账号口令')
  mkdirSync(report, { recursive:true })
  const browser = await chromium.launch({ channel:'chrome' })
  async function login(project) {
    const context = await browser.newContext({ viewport:{ width:1512, height:982 }, locale:'zh-CN' })
    const p = await context.newPage()
    const reply = await p.request.post(origin + '/poc/v1/auth/login', { headers:{Origin:origin},
      data:{mode:'password', username:'qian.iot@is3.test', password, projectId:project, role:'iot_engineer'} })
    expect(reply.status()).toBe(200)
    expect(await reply.json()).toMatchObject({projectId:project,role:'iot_engineer'})
    p.setDefaultTimeout(12000)
    await p.goto(origin + '/iot/twin-unify')
    const tabs = p.getByRole('group', { name:'绑定方式', exact:true })
    await expect(tabs.or(p.getByTestId('p09-mode')).first()).toBeVisible()
    if (await tabs.isVisible()) await tabs.getByRole('button', { name:'构件布点', exact:true }).click()
    return p
  }
  async function bindings(page) {
    const reply = await page.request.get(origin+'/poc/v1/iot/twin-bindings')
    expect(reply.status()).toBe(200)
    return (await reply.json()).pointLocations
  }
  async function select(page,id) {
    await page.getByTestId('p09-point').getByTestId('point-row-'+id).click()
  }
  function coordinateLabel(c) {
    return [c.e,c.n,c.u].map(x=>x.toFixed(3)).join(' / ')
  }
  async function place(p,pointId,method) {
    const tid=id=>p.getByTestId(id)
    await select(p,pointId)
    await expect(tid('p09-geometry')).toHaveAttribute('data-state','ready')
    const isModel = method==='model-surface'
    const modeLabel=isModel?'模型':'GIS 地图'
    await tid('p09-mode').getByText(modeLabel,{exact:true}).click()
    const viewport = isModel ? tid('p09-geometry').locator('canvas') : tid('p09-gis-canvas')
    await expect(viewport).toBeVisible()
    if (!isModel) await expect(tid('p09-gis-viewport')).toHaveAttribute('data-state','ready')
    const button = tid('p09-place')
    await expect(button).toBeEnabled()
    await button.click()
    const bounds=await viewport.boundingBox()
    const center={x:bounds.x+bounds.width*0.5,y:bounds.y+bounds.height*0.5}
    const ring=isModel ? await tid('model-focus').boundingBox() : null
    const candidates=isModel ? [
      ...(ring ? [[ring.x+ring.width/2,ring.y+ring.height/2]] : []),
      ...[[0,0],[0,12],[0,-12],[10,0],[-10,0],[0,30],[0,-30],[-25,12],[25,12]].map(([dx,dy])=>[center.x+dx,center.y+dy]),
    ] : [[center.x+bounds.width*.025,center.y+bounds.height*.022]]
    let found=false
    for (const [x,y] of candidates) {
      await p.mouse.click(x,y)
      if (!(await button.innerText()).includes('取消布点')) { found=true; break }
    }
    expect(found,method+' 没有拾取到表面').toBe(true)
    const [response] = await Promise.all([
      p.waitForResponse(r=>new URL(r.url()).pathname==='/poc/v1/iot/point-placements/'+encodeURIComponent(pointId)
        && r.request().method()==='PUT'),
      tid('p09-submit').click(),
    ])
    const outcome=await response.json()
    expect(response.status(),outcome.code+' '+outcome.message).toBe(200)
    const sent=response.request().postDataJSON()
    expect(outcome.pointId).toBe(pointId)
    expect(sent.coordinate.placement).toMatchObject({method,unit:'m'})
    expect(sent.coordinate.placement.asset.version).toBeTruthy()
    expect(sent.coordinate.placement.configurationVersion).toBeTruthy()
    await expect(tid('p09-result')).toContainText('位置已保存')
    const recorded=(await bindings(p)).find(x=>x.pointId===pointId)
    expect(recorded.coordinate).toEqual(sent.coordinate)
    await p.screenshot({path:join(report,isModel?'13a-model-placement.png':'13b-gis-placement.png')})
    return {pointId,component:sent.bimElementId,coordinate:recorded.coordinate}
  }
  try {
    const other=await login(otherProject), before=await bindings(other)
    const p=await login(projectId)
    const placements=[await place(p,modelPoint,'model-surface'), await place(p,gisPoint,'gis-surface')]
    await p.context().close()
    const reread=await login(projectId)
    for (const item of placements) {
      await select(reread,item.pointId)
      await expect(reread.locator('main')).toContainText(coordinateLabel(item.coordinate))
      await expect(reread.getByTestId('p09-component')).toHaveText(item.component ?? '—')
      await expect(reread.getByTestId('p09-point')).toContainText(item.pointId)
      const stored=(await bindings(reread)).find(x=>x.pointId===item.pointId)
      expect(stored.coordinate).toEqual(item.coordinate)
      if (item.coordinate.placement.method==='gis-surface') {
        await expect(reread.getByTestId('gis-focus')).toBeVisible()
        await expect(reread.getByTestId('gis-focus')).toHaveText(item.pointId)
      } else {
        await expect(reread.getByTestId('model-focus')).toBeVisible()
        await expect(reread.getByTestId('model-focus')).toContainText(item.pointId)
      }
    }
    expect(await bindings(other)).toEqual(before)
    const result={projectId,otherProject,placements,reloaded:true,signedInAgain:true,otherProjectUnchanged:true}
    writeFileSync(join(report,'placement.json'),JSON.stringify(result,null,2)+'\n')
    console.log(JSON.stringify(result))
  } finally { await browser.close() }
}
main().catch(err=>{console.error(err.message);process.exitCode=1})
