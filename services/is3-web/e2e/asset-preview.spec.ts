import { expect, test, type Page } from '@playwright/test'
import { readFileSync } from 'node:fs'
import { zipSync, strToU8 } from 'fflate'
import { fixtureSession, isAccountRoute } from './official-runtime'
import { buildRegistryXlsxBytes } from '../src/utils/dataTemplates'

const sample = (name: string) => readFileSync(new URL('../../../samples/files/' + name,import.meta.url))
const files: Record<string, { name: string; data: Buffer }> = {
  RASTER:{ name:'depth.asc',data:sample('depth-0815.asc') },
  TERRAIN:{ name:'terrain.tif',data:sample('case-spatial/shatin/elevation-source.tif') },
  FLOAT:{ name:'terrain.tif',data:sample('case-spatial/bridge/elevation-source.tif') },
  IMAGE:{ name:'map.webp',data:sample('case-spatial/shatin/orthophoto.webp') },
  MODEL:{ name:'survey.glb',data:sample('case-spatial/shatin/ns23/ns23.glb') },
  IFC:{ name:'survey.ifc',data:sample('case-spatial/shatin/ns23/ns23.ifc') },
  ZIP:{ name:'inputs.zip',data:Buffer.from(zipSync({'nested/example.txt':strToU8('entry'),'imagery.bin':new Uint8Array(90000)}, {level:0})) },
  CSV:{ name:'readings.csv',data:Buffer.from('point,reading\n"A,1","two\nlines"\n') },
  TSV:{ name:'readings.tsv',data:Buffer.from('point\treading\nT01\t0.17\n') },
  XLS:{ name:'records.xlsx',data:Buffer.from(buildRegistryXlsxBytes()) },
  GEO:{ name:'features.geojson',data:Buffer.from('{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Point","coordinates":[1,2]}}]}') },
  CONFIG:{ name:'project-setup.json',data:Buffer.from(JSON.stringify({profile:{label:'中文'.repeat(800)},lastField:'visible at end'})) },
  LARGE:{ name:'large.json',data:Buffer.from(JSON.stringify({label:'测'.repeat(350000),tail:'complete download only'})) },
  TEXT:{ name:'readme.md',data:Buffer.from('项目文件说明\n') },
  UNKNOWN:{ name:'asset.bin',data:Buffer.from([0xf1,0x80,0x01,0x09]) },
  CORRUPT:{ name:'invalid.json',data:Buffer.from('{"unfinished":') },
  DISGUISED:{ name:'notes.txt',data:Buffer.from([65,0,0x01,0x02]) },
  EMPTY:{ name:'empty.txt',data:Buffer.alloc(0) },
}
async function catalog(page: Page, additions: typeof files = {}) {
  await fixtureSession(page,['project_admin', 'viewer'])
  const assets = { ...files, ...additions }
  const requests: { id:string; range:string|undefined }[] = []
  await page.route('**/{api,poc}/v1/**',async route=>{
    const path = new URL(route.request().url()).pathname
    if (isAccountRoute(path)) return route.fallback()
    if (path.endsWith('/open/assets')) return route.fulfill({json:Object.entries(assets).map(([id,f])=>({
      assetId:id, version:'1', fileName:f.name, byteSize:f.data.length, mediaType:'application/octet-stream',
    }))})
    if (path.endsWith('/objects')) return route.fulfill({json:[]})
    const id = path.split('/')[4], f=assets[id]
    if (!f) return route.fulfill({status:404,json:{code:'NOT_FOUND'}})
    const range=route.request().headers().range
    requests.push({id,range})
    if (!range) return route.fulfill({body:f.data})
    const match=/^bytes=(\d+)-(\d+)$/.exec(range)!
    const start=Number(match[1]),end=Math.min(Number(match[2]),f.data.length-1)
    return route.fulfill({status:206,headers:{'Content-Range':`bytes ${start}-${end}/${f.data.length}`},body:f.data.subarray(start,end+1)})
  })
  await page.goto('/data/explorer')
  return requests
}
async function select(page:Page, id:string) {
  await page.getByTestId('p06-asset-search').fill(id)
  await page.getByTestId('p06-asset-'+id).click()
  return page.getByTestId('p06-preview')
}

test('P06 renders typed contents and preserves controlled original downloads',async({page})=>{
  const requests=await catalog(page)
  for (const [id,kind] of [['CONFIG','json'],['IMAGE','image'],['TERRAIN','graphic'],['FLOAT','graphic'],['RASTER','graphic'],['GEO','graphic'],['IFC','ifc'],['CSV','table'],['TSV','table'],['XLS','table'],['ZIP','zip'],['TEXT','text'],['MODEL','model']]) {
    const view=await select(page,id)
    await expect(view).toHaveAttribute('data-kind',kind)
    if (kind==='image'||kind==='graphic') await expect.poll(()=>view.locator('img').evaluate((img:HTMLImageElement)=>img.naturalWidth)).toBeGreaterThan(0)
    if (id==='TERRAIN') await expect(view.locator('figcaption')).toContainText('-1 – 227')
    if (id==='FLOAT') await expect(view.locator('figcaption')).toContainText('23.869')
    if (id==='CONFIG') await expect(view.locator('pre')).toContainText('visible at end')
    if (id==='IFC') await expect(view).toContainText('IFC4')
    if (id==='CSV') await expect(view.getByRole('cell',{name:'A,1'})).toBeVisible()
    if (id==='TSV') await expect(view.getByRole('cell',{name:'0.17'})).toBeVisible()
    if (id==='XLS') await expect(view.getByRole('table')).toContainText('对象')
    if (id==='ZIP') {
      await expect(view).toContainText('nested/example.txt')
      expect(requests.filter(r=>r.id===id).every(r=>r.range)).toBe(true)
    }
    if (id==='MODEL') await expect(view.locator('canvas')).toBeVisible({timeout:30000})
  }
  for (const id of ['UNKNOWN','DISGUISED']) {
    const view=await select(page,id)
    await expect(view).toHaveAttribute('data-kind','unknown')
    await expect(view.locator('pre')).toHaveCount(0)
    const pending=page.waitForEvent('download')
    await view.getByRole('button',{name:'下载原件'}).click()
    expect((await pending).suggestedFilename()).toBe(files[id].name)
  }
  await expect(await select(page,'CORRUPT')).toHaveAttribute('data-status','invalid')
  await expect(await select(page,'EMPTY')).toHaveAttribute('data-kind','empty')
})

test('P06 opens a PDF with its original content type and bytes',async({page})=>{
  await page.setContent('<p>Inspection report</p>')
  const data = await page.pdf({format:'A5'})
  await catalog(page,{REPORT:{name:'inspection.pdf',data}})
  const preview = await select(page,'REPORT')
  await expect(preview).toHaveAttribute('data-kind','pdf')
  const document = preview.locator('object[type="application/pdf"]')
  await expect(document).toBeVisible()
  const { type, size } = await document.evaluate(async el=>{
    const blob = await (await fetch((el as HTMLObjectElement).data)).blob()
    return { type:blob.type, size:blob.size }
  })
  expect(type).toBe('application/pdf')
  expect(size).toBe(data.byteLength)
})

test('P06 grows the catalog and keeps the pager reachable when resizing or filtering',async({page})=>{
  await catalog(page)
  await page.setViewportSize({width:1180,height:670})
  const list=page.getByTestId('p06-asset-table'), pager=page.getByTestId('p06-asset-pagination')
  await expect(list.getByRole('row').nth(1)).toBeVisible()
  const initial=(await list.boundingBox())!
  await page.setViewportSize({width:1180,height:1020})
  await expect.poll(async()=>(await list.boundingBox())!.height).toBeGreaterThan(initial.height+280)
  await page.getByTestId('p06-asset-search').fill('MODEL')
  await expect(list.locator('tbody tr')).toHaveCount(1)
  await expect.poll(async()=>Math.abs(1020-((await pager.boundingBox())!.y+(await pager.boundingBox())!.height))).toBeLessThan(60)
  await page.setViewportSize({width:720,height:740})
  await select(page,'IMAGE')
  await expect(page.getByTestId('p06-preview').locator('img')).toBeVisible()
  await expect(pager).toBeInViewport()
  await expect.poll(()=>page.locator('main').evaluate(e=>e.scrollWidth-e.clientWidth)).toBeLessThan(3)
})

test('P06 discards stale reads and keeps denied or partial contents distinct',async({page})=>{
  const requests = await catalog(page)
  let release:()=>void=()=>{}
  const delayed = new Promise<void>(resolve=>{release=resolve})
  await page.route('**/assets/IMAGE/versions/1/content', async route=>{
    await delayed
    await route.fulfill({status:403,json:{code:'FORBIDDEN_SCOPE'}}).catch(()=>{})
  })
  const preview = await select(page,'IMAGE')
  await expect(preview).toHaveAttribute('data-status','loading')
  await select(page,'CONFIG')
  await expect(preview).toHaveAttribute('data-kind','json')
  release()
  await expect(preview.locator('pre')).toContainText('visible at end')
  await select(page,'IMAGE')
  await expect(preview).toHaveAttribute('data-status','denied')
  await expect(preview.getByRole('button',{name:'下载原件'})).toHaveCount(0)
  await expect(preview.locator('img,pre')).toHaveCount(0)
  await select(page,'LARGE')
  await expect(preview).toHaveAttribute('data-kind','json')
  await expect(preview.getByRole('status')).toContainText('仅显示部分内容')
  await expect(preview.locator('pre')).not.toContainText('complete download only')
  expect(requests.filter(r=>r.id==='LARGE').map(r=>r.range)).toEqual(['bytes=0-255','bytes=0-1048575'])
})
