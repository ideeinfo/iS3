import { strToU8, zipSync } from 'fflate'

export type TemplateCategory = 'registry' | 'dictionary' | 'asset' | 'telemetry' | 'plan' | 'blueprint'

export interface TemplateFieldSpec {
  field: string
  type: string
  required: boolean
  ruleZh: string
  ruleEn: string
  example: string
}

export interface TemplateContext {
  projectId?: string
  rootParentId?: string
  originLon?: number
  originLat?: number
  localCrs?: string
  pointId?: string
  objectId?: string
}

export const TEMPLATE_SPECS: Record<TemplateCategory, {
  titleZh: string
  titleEn: string
  summaryZh: string
  summaryEn: string
  fields: TemplateFieldSpec[]
}> = {
  registry: {
    titleZh: '基础台账导入规范（CSV & iS3 五行表头 XLSX）',
    titleEn: 'Registry Import Specification (CSV & 5-Row Header XLSX)',
    summaryZh: 'CSV 使用 UTF-8 编码首行表头；XLSX 遵循 iS3 官方 5 行表头约定（第 1 行 B 列起为列名，第 2～5 行为字段元数据说明，第 6 行起为业务数据）。所有对象的 parentId 必须已在当前工程存在或出现在同批次前序行中。',
    summaryEn: 'CSV uses UTF-8 with header on row 1; XLSX follows iS3 5-row header convention (row 1 col B+ headers, rows 2-5 metadata, data starting at row 6). Every parentId must exist in the project or an earlier row.',
    fields: [
      { field: 'objectId / 设备或对象编号', type: 'string', required: true, ruleZh: '工程内唯一对象编码（建议大写字母/数字/短横线）', ruleEn: 'Unique object code in project', example: 'FAC-NEW-01' },
      { field: 'parentId / 所属上级编号', type: 'string', required: true, ruleZh: '必须指向当前工程已登记的根区域或上级对象', ruleEn: 'Must reference an existing parent object', example: 'AREA-01' },
      { field: 'kind / 对象类型', type: 'enum', required: true, ruleZh: '允许值：area / facility / entrance / point / building / span', ruleEn: 'Allowed: area / facility / entrance / point / building / span', example: 'point' },
      { field: 'name / 对象名称', type: 'string', required: true, ruleZh: '对象中文或英文展示名称', ruleEn: 'Human-readable label', example: '北侧监测点-01' },
    ],
  },
  dictionary: {
    titleZh: '元数据字典 JSON 规范（常规属性 vs 时序三标签）',
    titleEn: 'Metadata Dictionary JSON Spec (General vs Timeseries)',
    summaryZh: '时序感知类字典（dictCategory="timeseries"）必须完整包含 ts_identity（对象标识）、ts_time（采样时间）和 ts_field（至少一个数值测项）三类语义标签，缺失任一标签将被服务端拒绝发布。',
    summaryEn: 'Timeseries dictionaries (dictCategory="timeseries") MUST contain all three tags: ts_identity, ts_time, and ts_field.',
    fields: [
      { field: 'dictCode', type: 'string', required: true, ruleZh: '小写字母、数字和下划线（如 mon_water_depth）', ruleEn: 'snake_case dictionary code', example: 'mon_settlement' },
      { field: 'version', type: 'string', required: true, ruleZh: '字典版本号（如 1、2）', ruleEn: 'Version string', example: '1' },
      { field: 'dictCategory', type: 'enum', required: true, ruleZh: 'general（常规属性主表）或 timeseries（时序感知表）', ruleEn: 'general or timeseries', example: 'timeseries' },
      { field: 'fields[].tag', type: 'enum', required: true, ruleZh: '时序字典须含 ts_identity / ts_time / ts_field', ruleEn: 'Required for timeseries: ts_identity / ts_time / ts_field', example: 'ts_field' },
    ],
  },
  asset: {
    titleZh: '受控文件资产登记与 GIS-SCENE v1 规范',
    titleEn: 'Controlled Asset Upload & GIS-SCENE v1 Spec',
    summaryZh: '支持上传三维模型（.gltf/.glb/.fbx）、水工栅格（.asc）、正射影像/地形（.webp/.tif/.png）、矢量边界（.geojson）及场景定位 JSON（GIS-SCENE v1）。服务端自动计算 byteSize 与 SHA-256 指纹，同版本号若内容不同返回 409。',
    summaryEn: 'Upload 3D models, ASCII rasters, orthophoto/DEM, GeoJSON, or GIS-SCENE v1 JSON. Server computes byteSize and SHA-256 automatically.',
    fields: [
      { field: 'assetId', type: 'string', required: true, ruleZh: '资产逻辑编号（如 GIS-SCENE、DISPLAY、MODEL-01）', ruleEn: 'Logical asset identifier', example: 'GIS-SCENE' },
      { field: 'version', type: 'string', required: true, ruleZh: '版本号，内容变更时需递增版本', ruleEn: 'Version label (bump on content change)', example: '1' },
      { field: 'scope', type: 'enum', required: false, ruleZh: 'shared（推荐，可共享预览）/ project / private', ruleEn: 'shared (recommended) / project / private', example: 'shared' },
      { field: 'GIS-SCENE schema', type: 'json', required: false, ruleZh: '包含 originLon / originLat / localCrs / bounds 供三维 GIS 底图对齐', ruleEn: 'Contains originLon/originLat/localCrs/bounds', example: '{"version":"1","originLon":121.5}' },
    ],
  },
  telemetry: {
    titleZh: '物联试采与报文导入规范（NDJSON / CSV）',
    titleEn: 'IoT Telemetry Sandbox & Import Spec (NDJSON / CSV)',
    summaryZh: 'NDJSON 每行一条 JSON 报文，CSV 首行为字段名。所有原始报文必须提供 deviceId、channel、sampledAt（ISO-8601 带时区）、seq（非负整数）和与换算模板 field 一致的数值载荷；null 值将按缺测（missing）保留而不会归零。',
    summaryEn: 'One JSON object per line (NDJSON) or CSV with header. Include deviceId, channel, sampledAt (ISO-8601), seq (>=0), and template field payload.',
    fields: [
      { field: 'deviceId', type: 'string', required: true, ruleZh: '网关采集设备编号（与绑定配置一致）', ruleEn: 'Device identifier', example: 'DEV-CUSTOM-01' },
      { field: 'channel', type: 'string', required: true, ruleZh: '设备测点通道编码', ruleEn: 'Channel code', example: 'ch1' },
      { field: 'sampledAt', type: 'date-time', required: true, ruleZh: 'ISO-8601 采集时刻（含 +08:00 或 Z）', ruleEn: 'ISO-8601 timestamp with timezone', example: '2026-11-28T09:00:00+08:00' },
      { field: 'seq', type: 'integer', required: true, ruleZh: '非负报文序号，同时间同序号不同值触发 409 冲突', ruleEn: 'Non-negative sequence number', example: '1' },
      { field: 'payload.<field>', type: 'number|null', required: true, ruleZh: '原始读数，null 表示缺测留空', ruleEn: 'Raw numeric value or null for missing', example: '120' },
    ],
  },
  plan: {
    titleZh: '应急预案条款批量导入规范（JSON / CSV）',
    titleEn: 'Emergency Plan Clause Import Spec (JSON / CSV)',
    summaryZh: '适用于任意工程项目的预案知识库建设。objectId 可填写具体承灾体对象编号，或填写通配符 "*" 覆盖当前项目全部对象；validFrom 必须早于 validUntil，超期预案在检索时将自动触发超期拦截提示。',
    summaryEn: 'Works for any project. Use a specific objectId or "*" for project-wide coverage. validFrom must precede validUntil.',
    fields: [
      { field: 'planId / version', type: 'string', required: true, ruleZh: '预案编号与版本号（联合主键）', ruleEn: 'Plan ID and version', example: 'PLAN-GEN-01 / 1' },
      { field: 'hazard', type: 'string', required: true, ruleZh: '灾种关键词（如 内涝、结构变形、高能耗告警）', ruleEn: 'Hazard keyword', example: '结构变形' },
      { field: 'objectId', type: 'string', required: true, ruleZh: '承灾体对象编码，或 "*" 通配全工程', ruleEn: 'Target objectId or "*"', example: '*' },
      { field: 'clause / condition', type: 'string', required: true, ruleZh: '条款编号及触发阈值判据', ruleEn: 'Clause title & trigger condition', example: '裂缝 > 0.10mm' },
      { field: 'validFrom / validUntil', type: 'date-time', required: true, ruleZh: 'ISO-8601 生效与失效时刻', ruleEn: 'ISO-8601 validity window', example: '2026-01-01T00:00:00+08:00' },
    ],
  },
  blueprint: {
    titleZh: 'AI 孪生配置蓝图 JSON 规范（Dry-Run → 人工审批提交）',
    titleEn: 'AI Blueprint JSON Spec (Dry-Run -> Human Commit)',
    summaryZh: 'AI 配置助手仅允许发起 Dry-Run 预检与拓扑校验，严禁直接写库。所有配置变更均须经由具有 data/iot/integrator 岗位的人工用户核对后提交（commitBlueprint）。',
    summaryEn: 'AI Config Assistant may only run Dry-Run validation; human operator approval is strictly required to commit.',
    fields: [
      { field: 'blueprintId / version', type: 'string', required: true, ruleZh: '蓝图唯一编号与版本', ruleEn: 'Blueprint ID & version', example: 'BP-CUSTOM-01 / 1' },
      { field: 'steps', type: 'array', required: true, ruleZh: '包含目标对象、字典、物联绑定的编排步骤列表', ruleEn: 'Ordered configuration steps', example: '[{stepId:"S1",...}]' },
    ],
  },
}

function escapeXml(value: string): string {
  return value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;')
}

function columnLetter(indexZeroBased: number): string {
  let n = indexZeroBased + 1
  let result = ''
  while (n > 0) {
    const rem = (n - 1) % 26
    result = String.fromCharCode(65 + rem) + result
    n = Math.floor((n - 1) / 26)
  }
  return result
}

/**
 * 生成 100% 兼容 iS3 `registryWorkbook.ts` 的官方 5 行表头 .xlsx 工作簿
 * （第 1 行 B 列起为字段列名，第 2~5 行为元数据说明，第 6 行 B 列起为业务数据）
 */
export function buildRegistryXlsxBytes(ctx: TemplateContext = {}): Uint8Array {
  const parent = ctx.rootParentId
  const rows: Array<{ rowNo: number; cols: string[] }> = [
    { rowNo: 1, cols: ['', '设备或对象编号', '所属上级编号', '对象类型', '对象名称'] },
    { rowNo: 2, cols: ['字段编码', 'objectId', 'parentId', 'kind', 'name'] },
    { rowNo: 3, cols: ['数据类型', 'string', 'string', 'enum', 'string'] },
    { rowNo: 4, cols: ['是否必填', '必填', '必填', '必填', '必填'] },
    { rowNo: 5, cols: ['填报说明', '项目内唯一编号', '填入当前工程的上级对象编号', 'facility/entrance/point/building/span', '展示名称'] },
  ]
  if (parent) rows.push(
    { rowNo: 6, cols: ['1', 'FAC-NEW-01', parent, 'facility', '新建工程设施-01'] },
    { rowNo: 7, cols: ['2', 'PT-NEW-01', 'FAC-NEW-01', 'point', '新建监测测点-01'] },
  )
  const rowXml = rows.map(row => {
    const cells = row.cols.map((val, idx) => {
      if (!val) return ''
      const ref = `${columnLetter(idx)}${row.rowNo}`
      return `<c r="${ref}" t="inlineStr"><is><t>${escapeXml(val)}</t></is></c>`
    }).filter(Boolean).join('')
    return `<row r="${row.rowNo}">${cells}</row>`
  }).join('')

  const contentTypes = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
</Types>`

  const rootRels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>`

  const workbookXml = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets><sheet name="台账标准模板" sheetId="1" r:id="rId1"/></sheets>
</workbook>`

  const workbookRels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
</Relationships>`

  const sheetXml = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <sheetData>${rowXml}</sheetData>
</worksheet>`

  return zipSync({
    '[Content_Types].xml': strToU8(contentTypes),
    '_rels/.rels': strToU8(rootRels),
    'xl/workbook.xml': strToU8(workbookXml),
    'xl/_rels/workbook.xml.rels': strToU8(workbookRels),
    'xl/worksheets/sheet1.xml': strToU8(sheetXml),
  })
}

export function buildRegistryCsv(ctx: TemplateContext = {}): string {
  const rows = ['rowNo,objectId,parentId,kind,name']
  if (ctx.rootParentId) rows.push(
    `2,FAC-NEW-01,"${ctx.rootParentId.replaceAll('"', '""')}",facility,新建工程设施-01`,
    '3,PT-NEW-01,FAC-NEW-01,point,新建监测测点-01',
  )
  return '\uFEFF' + rows.join('\n') + '\n'
}

export function buildDictionaryJson(
  kind: 'general' | 'timeseries' | 'low_lying_point' | 'building_resilience_valuation',
): string {
  if (kind === 'low_lying_point') {
    return JSON.stringify({
      dictCode: 'low_lying_point',
      version: '1',
      dictCategory: 'general',
      label: '防汛低洼点标准字典（同济校园防灾）',
      fields: [
        { code: 'model_code', label: '低洼点模型编码', type: 'string', required: true },
        { code: 'lon', label: 'WGS84 经度', type: 'number', unit: '°', required: true },
        { code: 'lat', label: 'WGS84 纬度', type: 'number', unit: '°', required: true },
        { code: 'depth', label: '设计/实测最大积水深度', type: 'number', unit: 'm', required: true },
        { code: 'area', label: '积水汇水面积', type: 'number', unit: 'm²', required: true },
        { code: 'volume', label: '积水总容积', type: 'number', unit: 'm³', required: false },
        { code: 'risk_level', label: '内涝风险等级', type: 'string', required: true },
        { code: 'drainage_capacity', label: '排水泵站排涝能力', type: 'number', unit: 'm³/h', required: false },
      ],
    }, null, 2) + '\n'
  }
  if (kind === 'building_resilience_valuation') {
    return JSON.stringify({
      dictCode: 'building_resilience_valuation',
      version: '1',
      dictCategory: 'general',
      label: '建筑抗震韧性评价标准字典（同济校园防灾）',
      fields: [
        { code: 'building_code', label: '建筑楼栋编号', type: 'string', required: true },
        { code: 'stage1_level', label: '一阶段评价等级', type: 'string', required: true },
        { code: 'stage2_level', label: '二阶段韧性星级', type: 'string', required: true },
        { code: 'repair_cost', label: '预计修复费用', type: 'number', unit: '万元', required: true },
        { code: 'repair_days', label: '预计功能恢复时间', type: 'number', unit: 'd', required: true },
        { code: 'damage_ratio', label: '结构损伤比', type: 'number', unit: '%', required: false },
        { code: 'resilience_index', label: '综合韧性指数', type: 'number', unit: '1', required: true },
      ],
    }, null, 2) + '\n'
  }
  if (kind === 'general') {
    return JSON.stringify({
      dictCode: 'asset_general_info',
      version: '1',
      dictCategory: 'general',
      label: '工程对象基础属性表',
      fields: [
        { code: 'object_id', label: '对象编号', type: 'string', required: true },
        { code: 'design_elevation', label: '设计标高', type: 'number', unit: 'm', required: false },
        { code: 'owner_unit', label: '管养单位', type: 'string', required: false },
      ],
    }, null, 2) + '\n'
  }
  return JSON.stringify({
    dictCode: 'mon_custom_sensor',
    version: '1',
    dictCategory: 'timeseries',
    label: '通用传感器时序监测表',
    fields: [
      { code: 'point_id', label: '测点编号', type: 'string', tag: 'ts_identity', required: true },
      { code: 'sampled_at', label: '采样时间', type: 'datetime', tag: 'ts_time', required: true },
      { code: 'measured_value', label: '物理量换算值', type: 'number', unit: 'm', tag: 'ts_field', required: true },
    ],
  }, null, 2) + '\n'
}

export function buildGisSceneJson(ctx: TemplateContext = {}): string {
  const lon = ctx.originLon ?? 121.5012
  const lat = ctx.originLat ?? 31.2816
  return JSON.stringify({
    schemaVersion: '1',
    projectId: ctx.projectId || 'PRJ-CUSTOM-01',
    localCrs: ctx.localCrs || 'ENU-LOCAL',
    originLon: lon,
    originLat: lat,
    elevationDatum: 'LOCAL-Z',
    basemap: {
      provider: 'osm-fallback',
      extentMeters: 1600,
    },
    bounds: {
      west: Number((lon - 0.008).toFixed(6)),
      south: Number((lat - 0.006).toFixed(6)),
      east: Number((lon + 0.008).toFixed(6)),
      north: Number((lat + 0.006).toFixed(6)),
    },
  }, null, 2) + '\n'
}

export function buildTelemetryNdjson(ctx: TemplateContext = {}): string {
  const device = 'DEV-CUSTOM-01'
  const rows = [
    { deviceId: device, channel: 'ch1', sampledAt: '2026-11-28T09:00:00+08:00', seq: 1, payload: { raw_mm: 120 } },
    { deviceId: device, channel: 'ch1', sampledAt: '2026-11-28T09:05:00+08:00', seq: 2, payload: { raw_mm: 145 } },
    { deviceId: device, channel: 'ch1', sampledAt: '2026-11-28T09:10:00+08:00', seq: 3, payload: { raw_mm: null } },
  ]
  void ctx
  return rows.map(r => JSON.stringify(r)).join('\n') + '\n'
}

export function buildTelemetryCsv(): string {
  return '\uFEFF' + [
    'deviceId,channel,sampledAt,seq,field,value',
    'DEV-CUSTOM-01,ch1,2026-11-28T09:00:00+08:00,1,raw_mm,120',
    'DEV-CUSTOM-01,ch1,2026-11-28T09:05:00+08:00,2,raw_mm,145',
    'DEV-CUSTOM-01,ch1,2026-11-28T09:10:00+08:00,3,raw_mm,',
  ].join('\n') + '\n'
}

export function buildPlansJson(ctx: TemplateContext = {}): string {
  return JSON.stringify([
    {
      planId: 'PLAN-GEN-01',
      version: '1',
      hazard: '内涝',
      objectId: ctx.objectId || '*',
      clause: '通用应急处置第1条',
      condition: '实测或推演水位超过门槛高程',
      source: '工程应急处置规范（2026版）',
      bodyText: '当监测测点或推演水深超过设定门槛时，启动沙袋封堵、排水泵开启与人员疏散引导。',
      validFrom: '2026-01-01T00:00:00+08:00',
      validUntil: '2027-12-31T23:59:59+08:00',
    },
    {
      planId: 'PLAN-STRUCT-01',
      version: '1',
      hazard: '结构变形',
      objectId: '*',
      clause: '结构安全预警第2条',
      condition: '裂缝宽度 > 0.10 mm 或沉降 > 5 mm',
      source: '结构健康监测处置规程（2026版）',
      bodyText: '触发二级结构变形阈值时，通知专业研究岗开展有限元复算并发布限行提示。',
      validFrom: '2026-01-01T00:00:00+08:00',
      validUntil: '2027-12-31T23:59:59+08:00',
    },
  ], null, 2) + '\n'
}

export function buildPlansCsv(ctx: TemplateContext = {}): string {
  const obj = ctx.objectId || '*'
  return '\uFEFF' + [
    'planId,version,hazard,objectId,clause,condition,source,bodyText,validFrom,validUntil',
    `PLAN-GEN-01,1,内涝,${obj},通用应急处置第1条,水位超过门槛高程,工程应急处置规范,启动排水泵并引导周边人员疏散,2026-01-01T00:00:00+08:00,2027-12-31T23:59:59+08:00`,
    'PLAN-STRUCT-01,1,结构变形,*,结构安全预警第2条,裂缝宽度 > 0.10 mm,结构健康监测规程,启动人工复核与限载通行措施,2026-01-01T00:00:00+08:00,2027-12-31T23:59:59+08:00',
  ].join('\n') + '\n'
}

export function buildBlueprintJson(ctx: TemplateContext = {}): string {
  return JSON.stringify({
    blueprintId: 'BP-GENERIC-01',
    version: '1',
    projectId: ctx.projectId || 'PRJ-CUSTOM-01',
    summary: '通用工程物联与数字孪生标准装配蓝图（仅 Dry-Run 预检，提交须人工审批）',
    steps: [
      { stepId: 'S1', operation: 'publishDictionary', dictCode: 'mon_custom_sensor', version: '1' },
      { stepId: 'S2', operation: 'upsertIotTask', taskCode: 'IOT-TASK-GENERIC-01', protocol: 'mqtt' },
    ],
  }, null, 2) + '\n'
}

export function triggerFileDownload(data: string | Uint8Array, filename: string, mimeType: string) {
  const blob = data instanceof Uint8Array
    ? new Blob([data.slice().buffer], { type: mimeType })
    : new Blob([data], { type: mimeType })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.appendChild(link)
  link.click()
  link.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}
