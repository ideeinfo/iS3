import type { PlatformClient } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { checkProjectSetup, replayService, type RunPlan } from '../../stores/projectSetup'
import type { DeliveryData } from './deliveryTables'

type Project = components['schemas']['ProjectSummary']
type Ref = components['schemas']['AssetRef']
type Meta = components['schemas']['FileMeta']
type Translate = (zh:string, en:string) => string
export type DeliveryFile = { ref: Ref; contents: Blob; name:string; meta:Meta }

export async function prepareDelivery(project: Project, data: DeliveryData, sources: Record<string, File>,
    t: Translate) {
  const files: DeliveryFile[] = []
  const outputs:components['schemas']['BusinessSetupOutput'][] = []
  const version = '1'
  const bridge = data.kind === 'bridge'
  const metric = bridge ? 'CRACK-OBS' : 'CAMPUS-INTENSITY'
  const metricRun = bridge ? 'BRIDGE-CRACK' : 'CAMPUS-ENERGY'
  const spatialRef = project.spatial.localCrs
  const verticalDatum = project.spatial.verticalDatum
  if (!spatialRef || !verticalDatum) throw Error(t('请先登记坐标与高程基准', 'Register spatial and height datums first'))
  async function register(id:string, contents:Blob, name:string, mediaType:string) {
    const hash = await crypto.subtle.digest('SHA-256', await contents.arrayBuffer())
    const sha256 = Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, '0')).join('')
    const ref = { assetId:id + '-' + sha256.slice(0,16), version }
    const meta:Meta = { ...ref, byteSize:contents.size, mediaType, sha256 }
    files.push({ ref, contents, name, meta })
    return { ref, meta }
  }
  async function generate(id:string, document:Record<string, unknown>) {
    const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(JSON.stringify(document)))
    const assetId = id + '-' + Array.from(new Uint8Array(hash).slice(0,8), b => b.toString(16).padStart(2,'0')).join('')
    outputs.push({ assetId,document })
    return {assetId, version}
  }
  for (const [key,file] of Object.entries(sources)) {
    if (!file.size || file.size > 64 * 1024 * 1024) throw Error(t('文件为空或超出 64 MiB', 'Empty or over 64 MiB') + ' · ' + file.name)
    if (/\.(xlsx|csv)$/i.test(file.name)) await register('SOURCE-' + key.toUpperCase(), file, file.name,
      /\.csv$/i.test(file.name) ? 'text/csv' : 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet')
  }
  const model = async (key:string, name:string, primary=false) => {
    const file = sources[key]
    if (!file || !(primary ? /\.(gltf|glb)$/i : /\.fbx$/i).test(file.name))
      throw Error(t('请核对模型格式', 'Check model format') + ' · ' + name)
    const start = await file.slice(0,100).text()
    const binary = /^glTF/.test(start)
    if (primary ? !(binary || /^\s*\{/.test(start)) : !/Kaydara FBX Binary|FBX .*project file/i.test(start))
      throw Error(t('无法识别模型', 'Invalid model') + ' · ' + file.name)
    return (await register(name, file, file.name, primary ? binary ? 'model/gltf-binary' : 'model/gltf+json' : 'application/octet-stream')).ref
  }
  const primary = await model('primary', bridge ? 'MODEL-BRIDGE' : 'MODEL-CAMPUS',true)
  const structure = await model('structure','STRUCTURE')
  const interactive = bridge ? await model('sensors','GAUGES') : structure
  const runs:RunPlan[] = []
  const timeZone = 'Asia/Shanghai'
  const modelVersion = primary.assetId + '-v1'
  const gridVersion = bridge ? 'G-B1' : 'building-v1'
  async function plan(runId:string, result:string, objectId:string, output:Ref, times:string[], mapping?:Ref, parent?:string) {
    const manifest = await generate('MAN-' + runId, {
      resultId:result, taskId:'FILE-' + runId, objectId, modelVersion, gridVersion, spatialRef, verticalDatum,
      quantity:mapping ? 'verticalDisplacement' : bridge ? 'crackWidthAlarm' : 'energyIntensity',
      unit:mapping ? 'm' : bridge ? 'mm' : 'kWh/m2', indexKind:mapping ? 'node' : 'twin_metric',
      index:mapping ? { mappingAsset:mapping, positive:data.mesh!.positive } : { objectKey:'objectId' },
      files:times.map(simulationTime => ({ simulationTime, file:output })),
    })
    const eventId = 'EV-' + runId
    runs.push({ key:runId, result,
      event:{ eventId, objectId, sourceTime:times[0], source:'manual', summary:project.name + ' · ' + runId },
      body:{ runId,eventId,objectId, ...replayService,scenarioStart:times[0],snapshotId:'SNAP-' + runId,
        inputs:mapping ? [manifest,mapping] : [manifest],
        ...(parent ? { parentRunId:parent,relation:'recompute' as const,triggerTime:times.at(-1) } : {}) },
    })
  }
  const table = await generate(metric, { sampledAt:data.time, items:data.metrics })
  await plan(metricRun,metric,data.area,table,[data.time])
  const mesh = data.mesh
  if (mesh && data.series) {
    const mapping = await generate('NODE-MAP',{ gridVersion, modelVersion, axis:spatialRef, mapping:'node-point',
      nodes:[{ id:mesh.node, enu:mesh.enu, objectId:mesh.objectId, displayNode:mesh.displayNode }] })
    for (const [i,frames] of data.series.entries()) {
      const values = await generate('NODE-' + (i+1), { gridVersion, objectId:mesh.objectId, node:mesh.node,
        component:'verticalDisplacement',positive:mesh.positive,unit:'m',frames })
      await plan(i ? 'BRIDGE-FEM-2' : 'BRIDGE-FEM',i ? 'FEM-SECOND':'FEM-BASE',mesh.objectId,values,
        frames.map(row=>row[0]),mapping,i ? 'BRIDGE-FEM' : undefined)
    }
  }
  if (data.daily) await generate('METER-DAY',{ timeZone, items:data.daily })
  const rule = (op:string, threshold:number, color:string, tagType:string) =>
    ({ op,threshold,color,tagType,labelZh:op + ' ' + threshold,labelEn:op + ' ' + threshold })
  const colorRules = bridge ? [rule('>',.1,'#D93026','danger'),rule('<=',.1,'#1E8E3E','success')] :
    [rule('<',85,'#008E55','success'),rule('<',100,'#2164CC','primary'),rule('>=',100,'#D93026','danger')]
  const original = { id:'structure',...structure,role:bridge?'reference':'interactive',
    labelZh:bridge?'桥梁主体':'建筑模型',labelEn:bridge?'Bridge':'Buildings' }
  const title = bridge ? ['裂缝宽度','Crack width'] : ['能耗强度','Energy intensity']
  const type = data.kind.toUpperCase()
  const configuration = checkProjectSetup({
    schemaVersion:2,
    profile:{ caseId:project.caseId, studioMode:'composite-model-studio', sceneTitleZh:project.name,sceneTitleEn:project.nameEn,
      cockpitHintZh:'点选对象核对已接收的工程成果。',cockpitHintEn:'Select an object to inspect its results.',
      homePreview:{ mode:'gis-metrics',kpiTitleZh:title[0],kpiTitleEn:title[1] },
      registration:{ primaryAssetId:primary.assetId,primaryVersion:version,labelZh:project.name,labelEn:project.nameEn,
        supportsBuiltinJob:true,supportsCompositePreview:true },
      modelLayers:bridge?[original,{id:'sensors', ...interactive,role:'interactive',labelZh:'裂缝测点',labelEn:'Crack gauges'}]:[original],
      colorRules, resultBinding:{ resultId:metric, metricLabelZh:title[0],metricLabelEn:title[1], timeZone,
        unit:bridge?'mm':'kWh/m²',decimals:bridge?2:1,objects:data.metrics.map(row => ({id:row.objectId,zh:row.name,en:row.objectId})) } },
    services:[replayService],runs, referencedAssets:[...files.map(f=>f.ref), ...outputs.map(o => ({assetId:o.assetId,version}))],
    ...(mesh ? { comparison:{ originalRunId:'BRIDGE-FEM',derivedRunId:'BRIDGE-FEM-2',node:mesh.node,timeZone } } : {}),
    iot:{ productId:'GUIDE-' + type + '-DEVICE',channel:data.points[0].channel, sampledAt:data.from,
      signal:{from:data.from,to:data.to,timeZone,intervalMinutes:bridge?5:15,mode:'all',decimals:bridge?2:3,useObservationTimes:true},
      modelAsset:interactive,points:Object.fromEntries(data.points.map(p => [p.pointId,{ ...p,componentId:p.objectId }])),
      rules:bridge ? colorRules.map(r=>({ operator:r.op,threshold:r.threshold,color:r.color,alarmLevel:r.tagType==='danger'?'High':'Normal' })) : [] },
    twin:{ group:'GUIDE-' + type + '-TWINS', template:'GUIDE-' + type + '-TWIN',model:primary.assetId,
      dictionary:'guide_' + data.kind + '_objects',telemetry:'guide_' + data.kind + '_observations',
      result:metric,kind:bridge?'component':'facility',zh:project.name,en:project.nameEn },
  })
  return { files, configuration, outputs,
    version:data.kind + '.1', expectedGeneration:0, data }
}

export async function publishDelivery(api: PlatformClient, plan: Awaited<ReturnType<typeof prepareDelivery>>,
  signal:AbortSignal, progress:(n:number)=>void, t:Translate) {
  for (const [i,f] of plan.files.entries()) {
    const saved = await api.uploadAsset(f.ref, f.contents, { scope:'project',mediaType:f.meta.mediaType,fileName:f.name,signal })
    if (saved.sha256 !== f.meta.sha256 || saved.byteSize !== f.meta.byteSize || saved.mediaType !== f.meta.mediaType)
      throw Error(t('文件摘要或格式不一致', 'Asset does not match its digest or format') + ' · ' + f.name)
    progress(i+1)
  }
  const body = { version:plan.version, expectedGeneration:plan.expectedGeneration, configuration:plan.configuration }
  await api.json('/project-setup/business/publications', { method:'POST',body:{setup:body,outputs:plan.outputs},signal })
}
