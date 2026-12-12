const fs=require('fs'),ts=require('../services/is3-web/node_modules/typescript'),path=require('path')
const assert = require('node:assert/strict')
const base=path.resolve('services/is3-web/src')
function load(src){
 const data=fs.readFileSync(src+'.ts','utf8')
 const js=ts.transpileModule(data,{compilerOptions:{module:ts.ModuleKind.CommonJS,target:ts.ScriptTarget.ES2022}}).outputText
 const ex={};new Function('exports','require',js)(ex,name=>name==='fflate'?require('../services/is3-web/node_modules/fflate'):load(path.resolve(path.dirname(src),name)));return ex
}
const {readAsciiGrid,sampleRaster,depthHighlightMask}=load(base+'/adapters/rasterGrid')
const {buildFloodReplay}=load(base+'/views/scenes/floodReplay')
for (const time of ['0815','0830']) {
 const grid=readAsciiGrid(fs.readFileSync('samples/files/depth-'+time+'.asc','utf8'))
 for(const thresholdM of [0,0.3]){
   const [f]=buildFloodReplay([{grid}],['2026-11-16T08:'+time.slice(-2)+':00+08:00'],[270,-295],{thresholdM,leadMinutes:[]})
   const expected = time === '0815' ? [0.14,641550,350] : [0.31,926400,61675]
   assert.equal(f.displayValue, expected[0])
   assert.equal(f.floodedAreaM2, expected[thresholdM === 0 ? 1 : 2])
   assert.equal(depthHighlightMask(grid,thresholdM).filter(Boolean).length * grid.cellSize ** 2, f.floodedAreaM2)
   console.log(time, f.displayValue, thresholdM, f.floodedAreaM2)
 }
}
const small=readAsciiGrid('ncols 4\nnrows 1\nxllcorner 0\nyllcorner 0\ncellsize 0.1\nNODATA_value -9999\n0 1 2 3\n')
assert.equal(sampleRaster(small, 0.3, 0.05).col, 4)
assert.equal(sampleRaster(small, 0.29999999999999993, 0.05).col, 3)
assert.equal(sampleRaster(small, 0.4, 0.05), undefined)
const vertical = readAsciiGrid('ncols 1\nnrows 3\nxllcorner 0\nyllcorner -0.1\ncellsize 0.1\nNODATA_value -9999\n0\n1\n-9999\n')
assert.equal(sampleRaster(vertical, 0, 0).value, null)
const {bindingInterval,projectInstant} = load(base + '/views/iot/projectTimestamp')
assert.equal(bindingInterval('0001-01-01T00:00:00Z', null, 'Asia/Shanghai', '初始', '至今'), '初始 → 至今')
assert.equal(bindingInterval('2026-11-16T00:10:00Z', '2026-11-16T00:35:00Z', 'Asia/Shanghai', '初始', '至今'),
  '2026-11-16 08:10:00 → 2026-11-16 08:35:00')
assert.equal(bindingInterval(null, null, 'UTC', 'Initial', 'Present'), '')
for (const tz of ['Asia/Shanghai','UTC']) {
  process.env.TZ = tz
  assert.equal(projectInstant('2026-11-16T08:10', 'Asia/Shanghai').toISOString(), '2026-11-16T00:10:00.000Z')
  assert.equal(projectInstant('2026-11-16T08:35', 'Asia/Shanghai').toISOString(), '2026-11-16T00:35:00.000Z')
}
for (const wall of ['2026-03-08T02:30','2026-11-01T01:30']) {
  assert(Number.isNaN(projectInstant(wall, 'America/New_York').getTime()))
}
const {frameObservation} = load(base + '/views/iot/frameObservation')
const sampledAt = '2026-11-16T08:15:00+08:00'
const sample = { sampledAt, channel: 'h', deviceId: 'A', value: 0.12, sequence: 1 }
const multiple = [sample, {...sample, deviceId:'B', value:0.1}, {...sample, sequence:2, value:0}]
assert.equal(frameObservation(multiple, sampledAt), 'ambiguous')
assert.equal(frameObservation(multiple, sampledAt, sample).value, 0)
assert.equal(frameObservation(multiple, sampledAt, {deviceId:'B', channel:'h'}).value, 0.1)
assert.equal(frameObservation(multiple, sampledAt, {deviceId:'B', channel:'q'}), undefined)
console.log('水深、湿格面积、小数网格、工程时区和多通道同刻观测通过')

const {inspectDelivery} = load(base+'/views/projects/deliveryTables')
const t = zh => zh
const objects = [['area','A'],['component','S','A'],['point','C1','S'],['point','C2','S'],
 ['facility','B','A'],['zone','F','B'],['point','M','F'],['point','N','F']]
 .map(([kind,objectId,parentId])=>({kind,objectId,parentId,name:objectId}))
const times=['2026-11-15T23:45:00+08:00','2026-11-16T00:00:00+08:00']
const bridge = {
 gauges:['C1','C2'].map(pointId=>({pointId,deviceId:pointId,channel:'crack',sampledAt:times[1],crack_mm:'0.14'})),
 mesh:[{objectId:'S',node:'128',displayNode:'1',positive:'down',east_m:'300',north_m:'-310',up_m:'6'}],
 displacement:['base','recompute'].flatMap((phase,i)=>times.map((at,n)=>({phase,node:'128',sampledAt:at,displacement_mm:[['2','3.2'],['1.8','2.8']][i][n]})))
}
const checkBridge = body => inspectDelivery('bridge',objects,body,t)
assert.deepEqual(checkBridge(bridge).series.map(pair=>pair.map(row=>row[1])),[[.002,.0032],[.0018,.0028]])
assert.throws(()=>checkBridge({...bridge,gauges:bridge.gauges.slice(1)}),/未全部提供/)
assert.throws(()=>checkBridge({...bridge,displacement:bridge.displacement.slice(1)}),/相同的时次/)
const swapped = bridge.displacement.map(row=>({...row,phase:row.phase==='base'?'recompute':'base'}))
assert.equal(checkBridge({...bridge,displacement:swapped}).series[0][1][1],.0028)
const energy = {
 buildings:[{buildingId:'B',year:'2023',area_m2:'46240',electricity_kwh:'3699200'}],
 meters:['M','N'].map(pointId=>({pointId,buildingId:'B',floorId:'F',deviceId:pointId,channel:'power'})),
 readings:['M','N'].flatMap((pointId,i)=>times.map((at,n)=>({pointId,sampledAt:at,electricity_wh:[['1000',''],['2000','0']][i][n]})))
}
const checked = inspectDelivery('energy',objects,energy,t)
assert.equal(checked.metrics[0].value,80)
assert.deepEqual(checked.daily.map(d=>[d.day,d.pointId,d.valid,d.kWh,d.missing]),[
 ['2026-11-15','M',1,1,0],['2026-11-15','N',1,2,0],['2026-11-16','M',0,0,1],['2026-11-16','N',1,0,0]])
assert.throws(()=>inspectDelivery('energy',objects,{...energy,readings:energy.readings.concat(energy.readings)},t),/重复/)
console.log('桥梁漏点、期次交换、毫米换算、建筑强度、同刻分表、日界与缺测核对通过')

async function checkDeliveryUpload() {
  const { uploadDeliveryFile } = load(base+'/views/projects/deliveryUpload')
  const size = 1024 * 1024
  const contents = new Blob([Buffer.alloc(size,1), Buffer.alloc(size,2), Buffer.from('尾片')])
  const ref = { assetId:'MODEL', version:'1' }
  const digest = b => require('node:crypto').createHash('sha256').update(b).digest('hex')
  const meta = { ...ref, mediaType:'application/octet-stream', byteSize:contents.size, sha256:digest(new Uint8Array(await contents.arrayBuffer())) }
  const file = { ref, contents, name:'结构.fbx', meta }
  const requests=[], received=[]
  const cache=new Map()
  Object.defineProperty(globalThis, 'sessionStorage', {configurable:true,value:{
    getItem:k=>cache.get(k),setItem:(k,v)=>cache.set(k,v),removeItem:k=>cache.delete(k),
  }})
  const session={sessionId:'A',...ref,scope:'project',kind:'generic',state:'open',expiresAt:new Date(Date.now()+86400000).toISOString(),
    files:[{fileKey:'f',logicalPath:file.name,mediaType:meta.mediaType,byteSize:contents.size,totalChunks:3,uploadedChunks:[]}],chunkSize:size}
  let previous, exists=false, denied=false
  const api = {
    sessionContext:()=> 'test',
    uploadAsset:async (_ref, input) => { assert.equal(input.size,1); return meta },
    json:async (route, options) => {
      requests.push(options.method ?? 'GET')
      if(route==='/open/assets') return exists?[meta]:[]
      if(route==='/assets/upload-sessions'){
        assert.equal(options.body.files[0].logicalPath,file.name)
        assert.equal(options.body.chunkSize,size)
        assert.equal(options.body.scope,'project')
        return session
      }
      if(route.endsWith('/{sessionId}') && !options.method)return session
      if(options.method==='DELETE')return
      if(route.endsWith('/commit')){
        assert.equal(digest(Buffer.concat(received)),meta.sha256)
        return {asset:meta}
      }
      assert.equal(options.method,'PUT')
      if(denied) throw Object.assign(new Error('校验未通过'),{status:422})
      const part=Buffer.from(await options.binary.arrayBuffer())
      assert.equal(digest(part),options.headers['X-IS3-Chunk-Sha256'])
      const index=options.params.chunkIndex
      if(index===1 && !previous){ previous=part; throw new TypeError('连接中断') }
      if(index===1)assert.deepEqual(part,previous)
      assert.equal(received.length,index)
      received.push(part)
    },
  }
  const signal=new AbortController().signal
  assert.equal(await uploadDeliveryFile(api,{...file,contents:new Blob(['1'])},signal),meta)
  assert.equal(await uploadDeliveryFile(api,file,signal),meta)
  assert.deepEqual(requests,['GET','POST','PUT','PUT','PUT','PUT','POST'])
  requests.length=0
  exists=true
  assert.equal(await uploadDeliveryFile(api,file,signal),meta)
  assert.deepEqual(requests,['GET'])
  requests.length=0
  exists=false; denied=true
  await assert.rejects(uploadDeliveryFile(api,file,signal),/校验未通过/)
  assert.deepEqual(requests,['GET','POST','PUT','DELETE'])
  assert.equal(cache.size,0)
  requests.length=0
  received.length=0
  denied=false
  const first=new AbortController()
  let disconnected=true
  const savedApi=api.json
  api.json=async (route,options)=>{
    if(options.params?.chunkIndex===1 && disconnected){
      first.abort()
      disconnected=false
      throw new DOMException('刷新','AbortError')
    }
    if(options.params?.chunkIndex===2 && requests.at(-1)!=='520'){
      requests.push('520')
      throw Object.assign(new Error('网关暂时不可用'),{status:520})
    }
    return savedApi(route,options)
  }
  await assert.rejects(uploadDeliveryFile(api,file,first.signal),{name:'AbortError'})
  assert.equal(cache.size,1)
  session.files[0].uploadedChunks=[0]
  assert.equal(await uploadDeliveryFile(api,file,signal),meta)
  assert.equal(cache.size,0)
  assert.deepEqual(requests,['GET','POST','PUT','GET','GET','PUT','520','PUT','POST'])
  console.log('小文件直传、逐片校验、断网重试、刷新续传、网关 520、原件复用、拒绝时终止会话通过')
}
async function checkWallReplay() {
  const {createReplayRasterReader}=load(base+'/adapters/platformRasterSource')
  const times=Array.from({length:6},(_,i)=>new Date(Date.UTC(2026,10,16,0,i)).toISOString())
  const scene={gridVersion:'matrix-a',breaksM:[.1],colorRamp:['#000000','#ffffff']}
  let context='unit:site-a:viewer', manifests=0, reads=0, denied=false, version='matrix-a'
  const api={
    sessionContext:()=>context,
    json:async(_path,{params})=>{
      manifests++
      return {resultId:params.resultId,gridVersion:version,
        files:times.map((simulationTime,i)=>({simulationTime,file:{assetId:String(i),version:'1'}}))}
    },
    readFile:async (file,signal,range,representation)=>{
      assert.equal(representation,'ascii-grid')
      assert.equal(range,undefined)
      reads++
      if(denied)throw Error('FORBIDDEN')
      return {text:async()=> 'ncols 1\nnrows 1\nxllcorner 0\nyllcorner 0\ncellsize 1\nNODATA_value -9999\n'+file.assetId}
    }
  }
  const life=new AbortController()
  const read=createReplayRasterReader(api,scene,'result',life.signal)
  const initial=await Promise.all([read(times[0]),read('2026-11-16T08:00:00+08:00'),read(times[1])])
  assert.equal(initial[0],initial[1])
  assert.equal(initial[1].grid.values[0],0)
  assert.equal(initial[2].grid.values[0],1)
  assert.deepEqual([manifests,reads],[1,2])
  for(const i of [2,3,0,4,0])await read(times[i])
  assert.equal(reads,5)
  await read(times[1])
  assert.equal(reads,6)
  context='unit:site-a:operator'
  await assert.rejects(read(times[1]),/STALE_CONTEXT/)
  context='unit:site-b:viewer'
  await assert.rejects(read(times[0]),/STALE_CONTEXT/)
  const other=createReplayRasterReader(api,scene,'result',life.signal)
  denied=true
  await assert.rejects(other(times[0]),/FORBIDDEN/)
  denied=false
  version='matrix-b'
  await assert.rejects(other(times[0]),/GRID_MISMATCH/)
  version='matrix-a'
  assert.equal((await other(times[0])).grid.values[0],0)
  assert.equal(manifests,4)
  const prefetched={resultId:'result',gridVersion:'matrix-a',files:[{simulationTime:times[0],file:{assetId:'8',version:'1'}}]}
  const shared=createReplayRasterReader(api,scene,'result',life.signal,prefetched)
  assert.equal((await shared(times[0])).grid.values[0],8)
  assert.equal(manifests,4)
  const mismatch=createReplayRasterReader(api,scene,'result',life.signal,{...prefetched,gridVersion:'matrix-b'})
  const before=reads
  await assert.rejects(mismatch(times[0]),/GRID_MISMATCH/)
  assert.equal(reads,before)
  denied=true
  await assert.rejects(other(times[2],true),/FORBIDDEN/)
  denied=false
  const kept=reads
  assert.equal((await other(times[0])).grid.values[0],0)
  assert.equal(reads,kept)
  assert.equal((await other(times[2])).grid.values[0],2)
  const late=other(times[3])
  life.abort()
  await assert.rejects(late,{name:'AbortError'})
  await assert.rejects(other(times[0]),{name:'AbortError'})
  console.log('四屏并发合并、时间等价、帧淘汰、换岗换工程、拒绝重试、版本与迟到响应校验通过')
}
async function checkSceneAssetCache() {
  const {SceneAssetCache}=load(base+'/api/sceneAssetCache')
  const {createHash,webcrypto}=require('node:crypto')
  if (!globalThis.crypto) globalThis.crypto=webcrypto
  const tag=body=>'W/"is3-'+createHash('sha256').update(body).digest('hex')+'"'
  const file=(body,etag=tag(body))=>new Response(body,{headers:{ETag:etag,'Content-Type':'application/octet-stream'}})
  const hit=etag=>new Response(null,{status:304,headers:{ETag:etag}})
  const cache=new SceneAssetCache()
  const original=Buffer.from('首次完整回读')
  const first=async etag=>{assert.equal(etag,undefined);return file(original)}
  const fresh=async etag=>{assert.equal(etag,tag(original));return hit(etag)}
  const read=callback=>cache.read('a',undefined,callback)
  assert.equal(await (await read(first)).text(),original.toString())
  assert.equal(await (await read(fresh)).text(),original.toString())
  await assert.rejects(read(async()=>{throw Error('403')}),/403/)
  await read(first)
  await assert.rejects(read(async()=>hit(tag('不匹配'))),/TAG_MISMATCH/)
  await assert.rejects(read(async()=>file('被改写',tag(original))),/INTEGRITY_MISMATCH/)
  await read(first)
  cache.clear()
  await read(first)
  const delayed=read(async etag=>{cache.clear(); return hit(etag)})
  await assert.rejects(delayed,{name:'AbortError'})
  const ctrl=new AbortController()
  ctrl.abort()
  await assert.rejects(cache.read('b',ctrl.signal,()=>assert.fail()),{name:'AbortError'})
  await read(first)
  for(let i=0;i<16;i++)await cache.read(String(i),undefined,first)
  await read(first)
  // 即使未达到条数上限，四个 8 MiB 文件也应淘汰第一个。
  const large=Buffer.alloc(8*1024*1024,45)
  for(let i=0;i<4;i++)await cache.read('large'+i,undefined,async()=>file(large))
  await cache.read('large0',undefined,first)
  await cache.read('large3',undefined,async etag=>{assert.equal(etag,tag(large));return hit(etag)})
  await cache.read('oversize',undefined,async()=>file(Buffer.alloc(large.length+1)))
  await cache.read('oversize',undefined,first)
  console.log('场景条件回读、摘要与权限失效、迟到响应、16 条和 24 MiB 上限、超限文件通过')
}

Promise.all([checkDeliveryUpload(),checkWallReplay(),checkSceneAssetCache()]).catch(e=>{console.error(e.message);process.exitCode=1})

const {heightSamples} = load(base + '/adapters/heightSamples')
const wide = Buffer.alloc(16)
;[-32768, 50000, 884886, -2147483648].forEach((value, i) => wide.writeInt32LE(value, i * 4))
const wideSample = heightSamples(wide.toString('base64'), 4, .01, 'int32-le-cm')
assert.deepEqual([0, 1, 2, 3].map(wideSample), [-32768, 50000, 884886, undefined])
assert.equal(heightSamples('6APoA+gD6AM=', 4, .01)(0), 1000)
assert.throws(() => heightSamples(wide.toString('base64'), 4, .01))
assert.throws(() => heightSamples(wide.toString('base64'), 4, 1, 'int32-le-cm'))
assert.throws(() => heightSamples(wide.toString('base64'), 4, .01, 'int64'))
