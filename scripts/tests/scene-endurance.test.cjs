// 离线检查长测脚本的状态切换和异常处理，不计入真实两小时采样。
const assert = require('node:assert/strict')
const { prepare } = require('../performance/scene-baseline.cjs')
const child = require('node:child_process')
const original = child.execFileSync
child.execFileSync = () => '123456'
const run = require('../performance/scene-endurance.cjs')
child.execFileSync = original

async function check(failure, natural) {
  const report = {forcedGc:!natural, errors:[], samples:[], stability:[]}
  let collections = 0
  let tick = 0, closed = false, saved = 0
  const browser = {newBrowserCDPSession: async () => ({
    send: async () => ({processInfo: [{id: failure === 'restart' && tick > 3 ? 2 : 1,type:'GPU'}]}),
    detach: async () => {}
  })}
  const session = async () => ({
    api: {get: async () => ({json: async () => ({currentVersion:'flood.2'})})},
    c: {close: async () => {closed=true}, newCDPSession: async () => ({
      send: async method => {
        if (method === 'HeapProfiler.collectGarbage') collections++
        if (method === 'Runtime.getHeapUsage') return {usedSize:321, backingStorageSize:5}
        return {}
      }
    })},
    page: {
      on() {},addInitScript: async () => {},setViewportSize: async () => {},
      goto: async () => ({ok:()=>true,headers:()=>({'cf-ray':'fixture'})}),
      getByTestId: () => ({
        locator: () => ({evaluate: async () => failure === 'fallback' ? 'SwiftShader' : 'Metal Renderer: Apple M4'}),
        innerText: async () => (tick%2 && failure!=='stuck')?'0.310 m':'0.140 m'
      }),
      evaluate: async () => ({bundle:'fixture',viewport:[3840,2160,1]})
    }
  })
  let err
  try{
    await run({browser,session,sample:'fixture',report,save:()=>{saved++},pathFor:()=>'/',
      ready:async()=>1,interact:async()=>++tick,switchTo:async()=>1,sleep:async()=>{},
      prepare:async(c,page,skipGc)=>{
        assert.equal(skipGc,natural)
        const read=await prepare(c,page,skipGc)
        return async()=>({...await read(),lost:Number(failure==='lost'),
          detachedGl:Number(failure==='leak'||(natural && tick===4))})
      }})
  }catch(e){err=e}
  assert.ok(closed && saved)
  if(failure) {
    assert.equal(err?.name,'AssertionError')
    assert.equal(report.errors.length,1)
    assert.ok(!report.finished)
    return
  }
  assert.ifError(err)
  assert.ok(report.finished)
  assert.equal(collections,natural ? 0 : 241)
  assert.equal(report.stability.at(-1).scheduledMs,7200000)
  assert.equal(report.stability[0].resources.retainedBytes,natural ? null : 321)
  assert.equal(report.stability.length,721)
  assert.equal(report.stability.filter(r=>r.switchMs).length,24)
  assert.equal(report.stability.filter(r=>r.resources).length,241)
  assert.equal(report.stability.filter(r=>r.mode==='cockpit').length,649)
}
;(async()=>{
  const log=console.log
  console.log=()=>{}
  for (const natural of [false,true]) {
    for(const failure of [null,'fallback','lost','leak','restart','stuck']) await check(failure,natural)
  }
  console.log=log
  console.log('两组离线调度与五类异常拦截通过，回收指令为 0 和 241 次。真实运行时间另行验收。')
})().catch(e=>{console.error(e);process.exitCode=1})
