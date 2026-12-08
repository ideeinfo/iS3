import { expect, test } from '@playwright/test'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { asBrowser, type Role } from './official-runtime'

const { pages } = JSON.parse(readFileSync(new URL('../../../ui-routes-spec.json', import.meta.url),'utf8')) as {
  pages:{ pageId:string;routePath:string }[]
}
const roles:Record<string,Role> = {P04:'project_admin',P05:'project_admin',P07:'iot_engineer',P08:'iot_engineer',P09:'iot_engineer',P10:'iot_engineer',P11:'operator',P12:'operator',P13:'operator',P14:'operator',P15:'viewer',P16:'viewer',P17:'viewer',P18:'viewer',P19:'operator',P20:'operator',P21:'operator',P22:'operator',P23:'project_admin'}
for (const {pageId,routePath} of pages) {
  test(pageId+' uses the available list viewport',async({page,baseURL})=>{
    const directory=process.env.IS3_VIEWPORT_EVIDENCE
    const measures=[]
    await asBrowser(page,baseURL!,{role:roles[pageId]??'project_admin',project:pageId==='P22'?'bridge':'water'})
    await page.goto(routePath)
    await expect(page.locator('main .shell-page > :first-child')).toBeVisible()
    await page.waitForLoadState('networkidle')
    for (const [width,height] of [[1180,670],[1180,1020],[760,820]]) {
      await page.setViewportSize({width,height})
      await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))))
      const view=await page.locator('main').evaluate(el=>({
        overflow:el.scrollWidth-el.clientWidth,
        tables:Array.from(el.querySelectorAll<HTMLElement>('.viewport-table')).filter(t=>t.offsetHeight).map(t=>({
          height:t.offsetHeight,limit:t.style.maxHeight||t.style.height,top:Math.round(t.getBoundingClientRect().top),
          fill:!!t.style.height && t.style.height!=='auto',rows:t.querySelectorAll('tbody tr').length,
        })),
        otherLists:el.querySelectorAll('tbody,ul,.el-tree,.directory-list,.suite-rows,.list').length,
      }))
      measures.push({width,height,...view})
      expect(view.overflow, pageId+' width '+width).toBeLessThanOrEqual(3)
      if (directory && height===1020) await page.screenshot({path:join(directory,pageId+'.png')})
    }
    for (let i=0;i<measures[0].tables.length;i++) {
      const a=measures[0].tables[i], b=measures[1].tables[i]
      if (a.fill && b?.fill && a.top<400) expect(b.height,pageId).toBeGreaterThan(a.height+220)
    }
    if (directory) writeFileSync(join(directory,pageId+'.json'), JSON.stringify({pageId,routePath,measures},null,2))
  })
}
