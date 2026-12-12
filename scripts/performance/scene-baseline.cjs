// 已授权的验收驱动负责创建独立的浏览器上下文与会话。仅写入计数、耗时和工程版本。
const {writeFileSync} = require('node:fs')
const {join} = require('node:path')
const {platform, arch, cpus, totalmem} = require('node:os')
const assert = require('node:assert/strict')

const network = {offline:false, latency:35, downloadThroughput:5000000, uploadThroughput:1250000}
const pathFor = mode => mode === 'wall' ? '/scenes/quad-sync' : '/scenes/cockpit'
const afterPaint = page => page.evaluate(() => new Promise(done =>
  requestAnimationFrame(() => requestAnimationFrame(() => done(performance.now())))))
const sleep = ms => new Promise(done => setTimeout(done, ms))

async function prepare(c, page, natural = false) {
  const dev = await c.newCDPSession(page)
  await dev.send('Network.enable')
  await dev.send('Network.setCacheDisabled', {cacheDisabled:true})
  await dev.send('Network.emulateNetworkConditions', network)
  await page.addInitScript(() => {
    const contexts = []
    let lost = 0
    const original = HTMLCanvasElement.prototype.getContext
    HTMLCanvasElement.prototype.getContext = function(kind, ...options) {
      const result = Reflect.apply(original, this, [kind, ...options])
      if (result && /webgl/.test(kind) && !contexts.some(ref => ref.deref() === result)) {
        contexts.push(new WeakRef(result))
        this.addEventListener('webglcontextlost', () => lost++)
      }
      return result
    }
    window.is3Resources = () => {
      const refs = contexts.map(ref => ref.deref()).filter(ctx => ctx && !ctx.isContextLost())
      return {canvas: document.querySelectorAll('canvas').length, liveGl: refs.length,
        detachedGl: refs.filter(ctx => !ctx.canvas.isConnected).length, lost,
        elements:document.querySelectorAll('*').length}
    }
  })
  return async () => {
    const before = await dev.send('Runtime.getHeapUsage')
    if (!natural) await dev.send('HeapProfiler.collectGarbage')
    const heap = natural ? before : await dev.send('Runtime.getHeapUsage')
    const dom = await dev.send('Memory.getDOMCounters')
    return {heapBytes:before.usedSize, retainedBytes:natural ? null : heap.usedSize, buffers:heap.backingStorageSize,
      ...dom,...await page.evaluate(() => window.is3Resources())}
  }
}

async function ready(page, mode) {
  if (mode === 'empty') {
    await page.getByText('工程配置尚未发布', {exact:false}).waitFor({timeout:90000})
  } else if (mode === 'cockpit') {
    await page.locator('[data-testid=p17-water-viewport][data-state=ready][data-geography=ready][data-buildings="715"]').waitFor({timeout:120000})
    await page.getByTestId('p17-simulated').filter({hasText:/0\.(140|310)/}).waitFor({timeout:60000})
  } else {
    await page.getByTestId('p18-load-evidence').click({timeout:90000})
    await page.locator('[data-testid=p18-quadrant] .flood-grid[data-status=ready] canvas').first().waitFor({timeout:90000})
    assert.equal(await page.getByTestId('p18-quadrant').count(), 4)
  }
  return afterPaint(page)
}

async function interact(page, mode) {
  let action
  if (mode === 'empty') {
    action = () => page.getByTestId('navigation-toggle').click()
  } else if (mode === 'cockpit') {
    const current = (await page.getByTestId('p17-simulated').innerText()).includes('0.140')
    action = async () => {
      await page.getByTestId('p17-replay').getByRole('button',{name:current?'08:30':'08:15',exact:true}).click()
      await page.getByTestId('p17-simulated').filter({hasText:current?'0.310':'0.140'}).waitFor({timeout:45000})
    }
  } else {
    const frames = page.getByTestId('p18-quadrant')
    const old = await frames.first().getAttribute('data-frame')
    const slider = page.getByTestId('p18-time').getByRole('slider')
    const end = await slider.getAttribute('aria-valuenow') === '0'
    action = async () => {
      await slider.press(end?'End':'Home')
      await page.waitForFunction(previous => {
        const nodes = [...document.querySelectorAll('[data-testid=p18-quadrant]')]
        return nodes.length === 4 && nodes[0].dataset.frame !== previous &&
          nodes.every(n => n.dataset.frame === nodes[0].dataset.frame)
          && !!document.querySelector('[data-testid=p18-quadrant] .flood-grid[data-status=ready] canvas')
      },old,{timeout:45000})
    }
  }
  const start = await page.evaluate(() => performance.now())
  await action()
  return Math.round((await afterPaint(page)) - start)
}

async function switchTo(page, mode) {
  const toggle = page.getByTestId('navigation-toggle')
  if (await toggle.getAttribute('aria-expanded') === 'false') await toggle.click()
  const before = await page.evaluate(() => [performance.timeOrigin,performance.now()])
  await page.locator('.shell-nav .el-menu-item[title="'+(mode==='wall'?'多屏同步联动矩阵':'综合态势驾驶舱')+'"]').click()
  const end = await ready(page,mode)
  assert.equal(await page.evaluate(() => performance.timeOrigin), before[0])
  return Math.round(end-before[1])
}

module.exports = async ({browser,session,sample,empty,entry,dir}) => {
  const rounds = entry==='probe'?1:3
  const report = {incompleteLoads:[],started:new Date().toISOString(), browser:browser.version(), platform:platform(),arch:arch(),
    cpu:cpus()[0].model, memory:totalmem(), network, renderer:'SwiftShader', samples:[], stability:[], errors:[]}
  const save = () => writeFileSync(join(dir,'scene-'+entry+'.json'),JSON.stringify(report,null,2)+'\n')
  let bundle
  async function open(mode) {
    const project = mode==='empty'?empty:sample
    const {c,page,api} = await session(project,'viewer')
    try {
      const setup = await (await api.get('/api/v1/project-setup')).json()
      if (mode==='empty') assert.equal(setup.generation,0)
      else assert.equal(setup.currentVersion,'flood.2')
      page.on('pageerror', e => report.errors.push({mode,type:e.name}))
      page.on('crash', () => report.errors.push({mode,type:'crash'}))
      const read = await prepare(c,page)
      const response = await page.goto(pathFor(mode),{waitUntil:'domcontentloaded',timeout:90000})
      assert.ok(response.ok() && response.headers()['cf-ray'])
      const firstMs = Math.round(await ready(page,mode))
      const context = await page.evaluate(() => ({
        viewport:[innerWidth,innerHeight,devicePixelRatio],
        bundle:[...document.scripts].map(s=>s.src).find(src=>src.includes('/assets/index-'))?.split('/').pop(),
      }))
      assert.ok(context.bundle)
      if (bundle) assert.equal(context.bundle,bundle)
      bundle=context.bundle
      return {c,page,read,details:{mode,project,generation:setup.generation,version:setup.currentVersion,firstMs,...context}}
    } catch(error) {
      await c.close()
      throw error
    }
  }
  if (entry === 'metal' || entry === 'natural') {
    report.forcedGc = entry !== 'natural'
    const run = require('./scene-endurance.cjs')
    return run({ browser, session, sample, dir, report, save, prepare, pathFor, ready, interact, switchTo, sleep })
  }
  for (let i=0;i<rounds;i++) {
    for (const mode of ['empty','cockpit','wall']) {
      let active
      try {
        active=await open(mode)
      } catch(error) {
        report.incompleteLoads.push({mode,round:i+1,type:error.name})
        save()
        if(error.name!=='TimeoutError')throw error
        active=await open(mode)
      }
      const {c,page,read,details}=active
      try {
        const sample = {...details,operations:[],initial:await read()}
        report.samples.push(sample)
        save()
        const requests = {manifests:0, contents:0}
        const countRequest = request => {
          const path = new URL(request.url()).pathname
          if (/\/results\/[^/]+\/manifest$/.test(path)) requests.manifests++
          if (/\/assets\/[^/]+\/versions\/[^/]+\/content$/.test(path)) requests.contents++
        }
        if(mode==='wall') page.on('request',countRequest)
        try {
          for(let j=0;j<(entry==='probe'?2:8);j++) sample.operations.push(await interact(page,mode))
        } finally {
          page.off('request',countRequest)
          if(mode==='wall') sample.frameRequests=requests
        }
        sample.afterOperations=await read()
        save()
        if(mode!=='empty') {
          sample.switchMs=await switchTo(page,mode==='cockpit'?'wall':'cockpit')
          sample.afterSwitch=await read()
        }
        save()
        console.log('首帧',mode,i+1,details.firstMs,'毫秒',sample.operations.length,'次操作')
      } finally {await c.close()}
    }
  }
  if(entry!=='probe') {
    const {c,page,read} = await open('cockpit')
    try {
      const begin=Date.now()
      let mode='cockpit'
      for(let k=0;k<=60;k++){
        await sleep(Math.max(0,begin+10000*k-Date.now()))
        const row={k}
        if(k>0 && k%6===0){
          mode=mode==='wall'?'cockpit':'wall'
          row.switchMs=await switchTo(page,mode)
        }
        row.mode=mode
        row.operationMs=await interact(page,mode)
        if(k%3===0)row.resources=await read()
        row.elapsedMs=Date.now()-begin
        report.stability.push(row)
        if(k%6===0)console.log('持续运行',row.elapsedMs,'毫秒',mode)
        save()
      }
    } finally {await c.close()}
  }
  report.finished=new Date().toISOString()
  save()
  assert.equal(report.errors.length,0)
  for(const row of report.samples) {
    // 沙田基准只有两个时次，首帧已载入，往返最多再读取另一个时次一次。
    if(row.mode==='wall') {
      assert.equal(row.frameRequests.manifests,0,'切帧重复请求成果清单')
      assert.ok(row.frameRequests.contents<=1,'切帧重复请求栅格')
    }
    assert.equal(row.afterOperations.lost,0,'操作过程中丢失图形上下文')
    if(row.afterSwitch)assert.equal(row.afterSwitch.lost,0,'切换过程中丢失图形上下文')
  }
  for(const row of report.stability) {
    if(!row.resources)continue
    assert.equal(row.resources.lost,0,'持续运行中丢失图形上下文')
    // 切换后继续运行三轮再检查，给卸载时正在结束的异步工作留出时间。
    if(row.k%6===3)assert.equal(row.resources.detachedGl,0,'旧画布仍保留图形上下文')
  }
}

module.exports.prepare = prepare

if (require.main===module) {
  const {chromium}=require('../../services/is3-web/node_modules/@playwright/test')
  const {IS3_EMPTY_STATE,IS3_SHATIN_STATE,IS3_PERF_DIR,IS3_EMPTY_PROJECT,IS3_SHATIN_PROJECT}=process.env
  async function run() {
    const natural = process.argv.includes('--natural')
    const metal = natural || process.argv.includes('--metal')
    assert.ok(IS3_SHATIN_STATE && IS3_PERF_DIR && IS3_SHATIN_PROJECT)
    if (!metal) assert.ok(IS3_EMPTY_STATE && IS3_EMPTY_PROJECT)
    const browser=await chromium.launch(metal
      ? {channel:'chromium',args:['--enable-gpu','--enable-webgl','--use-angle=metal']}
      : {args:['--enable-webgl','--enable-unsafe-swiftshader','--use-angle=swiftshader']})
    async function session(project) {
      const c=await browser.newContext({baseURL:'https://is3.ontobase.ai',locale:'zh-CN',timezoneId:'Asia/Shanghai',
        viewport:{width:1512,height:982},deviceScaleFactor:1,
        storageState:!metal && project===IS3_EMPTY_PROJECT?IS3_EMPTY_STATE:IS3_SHATIN_STATE})
      const status=await c.request.get('/api/v1/auth/me')
      assert.ok(status.ok())
      const identity=await status.json()
      assert.equal(identity.projectId,project)
      assert.equal(identity.role,'viewer')
      return {c,page:await c.newPage(),api:c.request}
    }
    try {
      await module.exports({browser,session,empty:IS3_EMPTY_PROJECT,sample:IS3_SHATIN_PROJECT,
        entry:natural?'natural':metal?'metal':process.argv.includes('--probe')?'probe':'baseline',dir:IS3_PERF_DIR})
    } finally {await browser.close()}
  }
  run().catch(error=>{console.error('性能采样中止',error.name);process.exitCode=1})
}
