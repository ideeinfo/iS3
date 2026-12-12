import { floodTimestamp, readFloodTable } from './floodFrameTable'
import type { ListedObject } from './projectCatalog'

export type DeliveryKind = 'bridge' | 'energy'
export const columns = {
  gauges: 'pointId,deviceId,channel,sampledAt,crack_mm',
  mesh: 'objectId,node,displayNode,east_m,north_m,up_m,positive',
  displacement: 'phase,node,sampledAt,displacement_mm',
  buildings: 'buildingId,year,area_m2,electricity_kwh',
  meters: 'buildingId,floorId,pointId,deviceId,channel',
  readings: 'pointId,sampledAt,electricity_wh',
}
export type TableKey = keyof typeof columns
export const tables: Record<DeliveryKind, TableKey[]> = {
  bridge: ['gauges', 'mesh', 'displacement'], energy: ['buildings', 'meters', 'readings'],
}
type RecordRow = Record<string, string>
type Metric = { objectId: string; name: string; value: number }
type Point = { pointId: string; objectId: string; deviceId: string; channel: string; raw: number }
type Mesh = { objectId: string; node: number; displayNode: number; enu: number[]; positive: 'up' | 'down' }
export type DeliveryData = {
  kind: DeliveryKind; area: string; metrics: Metric[]; points: Point[]; time: string
  mesh?: Mesh; series?: [string, number][][]; annual?: RecordRow[]
  daily?: { day: string; pointId: string; kWh: number; missing: number; valid: number }[]
  from: string; to: string
}
type Translate = (zh: string, en: string) => string

export async function deliveryRows(file: File, key: TableKey, t: Translate) {
  const rows = await readFloodTable(file)
  const fields = columns[key].split(',')
  if (rows[0]?.cells.map(c => c.trim()).join(',') !== columns[key] || rows[0].cells.length !== fields.length)
    throw Error(t('表头不匹配，请使用对应模板', 'Unexpected header. Use the matching template.') + ' · ' + file.name)
  const data = rows.slice(1).filter(row => row.cells.some(c => c.trim())).map(row => {
    const cells = row.cells.map(c => c.trim())
    if (key === 'readings' && cells.length === fields.length - 1) cells.push('')
    if (cells.length !== fields.length || cells.some((c, i) => !c && !(key === 'readings' && i === 2)))
      throw Error(file.name + ' · ' + t('检查必填列，行 ', 'Check required fields at row ') + row.rowNo)
    return Object.fromEntries(fields.map((f, i) => [f, cells[i]])) as RecordRow
  })
  if (!data.length || data.length > 10000) throw Error(file.name + t(' 须有 1 至 10,000 行', ' requires 1 to 10,000 rows'))
  return data
}

export function inspectDelivery(kind: DeliveryKind, objects: ListedObject[], input: Partial<Record<TableKey, RecordRow[]>>, t: Translate): DeliveryData {
  const byId = new Map(objects.map(o => [String(o.objectId), o]))
  const fail = (zh: string, en: string, id = ''): never => { throw Error(t(zh, en) + (id ? ' · ' + id : '')) }
  function object(id: string, type: string, parent?: string) {
    const row = byId.get(String(id))
    if (!row || row.kind !== type || (parent && String(row.parentId) !== String(parent)))
      return fail('台账对象、类别或上级不匹配', 'Check the object, type and parent in the registry', id)
    return row
  }
  function number(text: string, positive = false) {
    const n = Number(text)
    if (!/^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/.test(text) || !Number.isFinite(n) || (positive && n <= 0))
      return fail('数值无效', 'Invalid numeric value', text)
    return n
  }
  function index(text: string) {
    const n = number(text, true)
    if (!Number.isSafeInteger(n)) return fail('编号须为正整数', 'Expected a positive integer', text)
    return n
  }
  function moment(text: string) {
    if (!floodTimestamp(text)) return fail('时间须含时区', 'Timestamp with offset required', text)
    return Date.parse(text)
  }
  function unique(values: string[]) {
    if (new Set(values).size !== values.length) fail('编号、来源或时刻重复', 'Duplicate identifier, source or time')
  }
  function checkPoints(points: Point[]) {
    unique(points.map(p => String(p.pointId)))
    unique(points.map(p => JSON.stringify([p.deviceId, p.channel])))
    if (new Set(points.map(p => p.channel)).size > 1) fail('同一批次请使用同类通道', 'Use a single channel type per batch')
  }
  if (kind === 'bridge') {
    const [m] = input.mesh!
    if (input.mesh!.length !== 1 || !['up','down'].includes(m.positive)) fail('请提供一个核值节点并指定正方向', 'Provide one check node and a positive direction')
    const area = String(object(m.objectId, 'component').parentId)
    object(area, 'area')
    const mesh: Mesh = { node: index(m.node), objectId: m.objectId, displayNode: index(m.displayNode),
      enu: [m.east_m,m.north_m,m.up_m].map(v => number(v)), positive: m.positive as Mesh['positive'] }
    const time = input.gauges![0].sampledAt
    const points = input.gauges!.map(row => {
      object(row.pointId, 'point', mesh.objectId)
      const raw = number(row.crack_mm)
      if (raw < 0 || moment(row.sampledAt) !== moment(time)) fail('裂缝宽度须非负且时刻一致', 'Use non-negative widths at one instant', row.pointId)
      return { pointId: row.pointId, objectId: row.pointId, deviceId: row.deviceId, channel: row.channel, raw }
    })
    checkPoints(points)
    const expected = objects.filter(o => o.kind === 'point' && String(o.parentId) === String(mesh.objectId))
    if (expected.length !== points.length) fail('中跨测点未全部提供，请核对台账', 'Include every gauge registered on this span')
    const series: [string, number][][] = [[], []]
    for (const row of input.displacement!) {
      const order = ['base','recompute'].indexOf(row.phase)
      if (order < 0 || index(row.node) !== mesh.node) fail('请核对节点与计算期次', 'Check node and phase')
      const frames = series[order]
      if (frames.length && moment(row.sampledAt) <= moment(frames[frames.length - 1][0])) fail('每期时次须严格递增', 'Frame times must increase within each phase')
      moment(row.sampledAt)
      frames.push([row.sampledAt, number(row.displacement_mm) / 1000])
    }
    if (series[0].length < 2 || series[0].length !== series[1].length ||
        series[0].some(([at], i) => moment(at) !== moment(series[1][i][0]))) fail('两期须有相同的时次', 'Align frame times across both phases')
    const metrics = points.map(p => ({ objectId: p.pointId, name: object(p.pointId, 'point').name, value: p.raw }))
    return { kind, area, time, mesh, metrics, points, series, from: series[0][0][0], to: series[0].at(-1)![0] }
  }
  const annual = input.buildings!
  const area = String(object(annual[0].buildingId, 'facility').parentId)
  object(area, 'area')
  unique(annual.map(b => JSON.stringify([b.buildingId,index(b.year)])))
  const year = Math.max(...annual.map(b => index(b.year)))
  for (const b of annual) {
    object(b.buildingId, 'facility', area)
    if (b.year.length !== 4 || number(b.electricity_kwh) < 0 || !Number.isFinite(number(b.electricity_kwh) / number(b.area_m2, true)))
      fail('请核对年度、面积与年用电量', 'Check year, area and annual consumption', b.buildingId)
  }
  const metrics = annual.filter(b => Number(b.year) === year).map(b => ({ objectId: b.buildingId,
    name: object(b.buildingId,'facility').name, value: number(b.electricity_kwh) / number(b.area_m2, true) }))
  if (metrics.length !== new Set(annual.map(b => b.buildingId)).size) fail('最新年度缺少建筑', 'Incomplete building coverage for the latest year')
  const meters = input.meters!
  const map = new Map(meters.map(r => [String(r.pointId), r]))
  for (const row of meters) {
    object(row.floorId, 'zone', row.buildingId)
    object(row.pointId, 'point', row.floorId)
    if (!metrics.some(b => b.objectId === row.buildingId)) fail('分表未关联建筑', 'Unknown building for meter', row.pointId)
  }
  if (metrics.some(b => !meters.some(m => m.buildingId === b.objectId))) fail('建筑缺少分表', 'Missing meter for a building')
  const daily = new Map<string, NonNullable<DeliveryData['daily']>[number]>()
  const readings = input.readings!
  unique(readings.map(r => JSON.stringify([r.pointId,moment(r.sampledAt)])))
  const first = new Map<string, number>()
  const sorted = [...readings].sort((a,b) => moment(a.sampledAt) - moment(b.sampledAt))
  for (const r of sorted) {
    if (!map.has(String(r.pointId))) fail('电表不在当前台账', 'Meter is not in this registry', r.pointId)
    const day = new Date(moment(r.sampledAt) + 8 * 3600000).toISOString().slice(0,10)
    const key = JSON.stringify([r.pointId, day])
    const item = daily.get(key) ?? { day, pointId:r.pointId, kWh:0, missing:0, valid:0 }
    if (r.electricity_wh === '') item.missing++
    else {
      const wh = number(r.electricity_wh)
      if (wh < 0) fail('区间用电量须非负', 'Interval energy must not be negative', r.pointId)
      if (!first.has(r.pointId)) first.set(r.pointId, wh)
      item.kWh += wh / 1000
      item.valid++
    }
    daily.set(key, item)
  }
  const points = meters.map(r => ({ pointId:r.pointId, deviceId:r.deviceId, channel:r.channel, objectId:r.buildingId,
    raw: first.get(r.pointId) ?? fail('分表没有有效读数', 'No valid meter reading', r.pointId) }))
  checkPoints(points)
  return { kind, points, metrics, area, annual, time: year + '-12-31T23:59:59+08:00', daily:[...daily.values()],
    from: sorted[0].sampledAt, to: sorted.at(-1)!.sampledAt }
}
