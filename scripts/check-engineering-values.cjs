const fs=require('fs'),ts=require('../services/is3-web/node_modules/typescript'),path=require('path')
const assert = require('node:assert/strict')
const base=path.resolve('services/is3-web/src')
function load(src){
 const data=fs.readFileSync(src+'.ts','utf8')
 const js=ts.transpileModule(data,{compilerOptions:{module:ts.ModuleKind.CommonJS,target:ts.ScriptTarget.ES2022}}).outputText
 const ex={};new Function('exports','require',js)(ex,name=>load(path.resolve(path.dirname(src),name)));return ex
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
const {projectInstant} = load(base + '/views/iot/projectTimestamp')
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
