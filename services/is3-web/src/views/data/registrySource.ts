import type { components } from '../../generated/platform.openapi'

export type RegistryObject = components['schemas']['ObjectRow']
export type RegistryTemplate = components['schemas']['RegistryTemplate']
export type RegistryFieldMap = RegistryTemplate['fieldMap']
export type RegistrySourceRow = { rowNo: number; values: Record<string, string> }
export type EditableRow = Omit<RegistryObject, 'kind'> & { kind: RegistryObject['kind'] | '' }

export const registryKinds = ['area', 'facility', 'zone', 'entrance', 'point', 'component'] as const
export const defaultFieldMap: RegistryFieldMap = {
  objectId: '设备或对象编号',
  parentId: '上级编号',
  kind: '对象类别',
  name: '名称',
}

export function canonicalRegistryKind(kind: string) {
  return kind === 'monitor_point' ? 'point' : kind
}

export function isMonitorPoint({ kind }: { kind: string }) {
  return canonicalRegistryKind(kind) === 'point'
}

export function encodeSource(rows: readonly EditableRow[], map: RegistryFieldMap): RegistrySourceRow[] {
  return rows.map(row => ({
    rowNo: row.rowNo,
    values: {
      [map.objectId]: row.objectId.trim(),
      [map.parentId]: row.parentId.trim(),
      [map.kind]: row.kind,
      [map.name]: row.name.trim(),
    },
  }))
}

export function inferMap(first: RegistrySourceRow): RegistryFieldMap {
  const aliases: Record<keyof RegistryFieldMap, string[]> = {
    objectId: [defaultFieldMap.objectId, 'objectId', '对象编号', 'building_id', 'monCode'],
    parentId: [defaultFieldMap.parentId, 'parentId', '上级对象', 'parent_id'],
    kind: [defaultFieldMap.kind, 'kind', '类别', 'object_type'],
    name: [defaultFieldMap.name, 'name', '对象名称', 'building_name', 'monName'],
  }
  const pick = (field: keyof RegistryFieldMap) => aliases[field].find(key => key in first.values) ?? defaultFieldMap[field]
  return { objectId: pick('objectId'), parentId: pick('parentId'), kind: pick('kind'), name: pick('name') }
}

export function editRows(rows: readonly RegistrySourceRow[], map: RegistryFieldMap, defaultParent = ''): EditableRow[] {
  return rows.map(({ rowNo, values }) => {
    const knownBuilding = 'building_id' in values
    const knownPoint = 'monCode' in values
    const kind = canonicalRegistryKind(values[map.kind] || '') || (knownBuilding ? 'facility' : knownPoint ? 'point' : '')
    return {
      rowNo,
      objectId: values[map.objectId] ?? '',
      parentId: values[map.parentId] || defaultParent,
      kind: registryKinds.find(item => item === kind) ?? '',
      name: values[map.name] ?? '',
    }
  })
}

export function delimitedRecords(source: string, delimiter = ',', limit = Infinity, partial = false) {
  const value = source.replace(/^\uFEFF/, '')
  const records: { rowNo: number; cells: string[] }[] = []
  let rowNo = 1
  let recordStart = 1
  let cell = ''
  let cells: string[] = []
  let quoted = false
  let closedQuote = false
  const finish = () => {
    cells.push(cell)
    if (cells.some(part => part.trim() !== '')) records.push({ rowNo: recordStart, cells })
    cell = ''
    cells = []
    quoted = false
    closedQuote = false
  }
  for (let index = 0; index < value.length; index++) {
    const char = value[index]
    if (quoted) {
      if (char === '"') {
        if (value[index + 1] === '"') {
          cell += '"'
          index++
        } else {
          quoted = false
          closedQuote = true
        }
      } else if (char === '\r' || char === '\n') {
        if (char === '\r' && value[index + 1] === '\n') index++
        cell += '\n'
        rowNo++
      } else {
        cell += char
      }
    } else if (char === delimiter) {
      cells.push(cell)
      cell = ''
      closedQuote = false
    } else if (char === '\r' || char === '\n') {
      if (char === '\r' && value[index + 1] === '\n') index++
      finish()
      if (records.length >= limit) return records
      recordStart = ++rowNo
    } else if (char === '"' && cell.length === 0 && !closedQuote) {
      quoted = true
    } else {
      if (closedQuote || char === '"') throw new Error('CSV_SYNTAX')
      cell += char
    }
  }
  if (!partial) {
    if (quoted) throw new Error('CSV_SYNTAX')
    finish()
  }
  return records
}

export function csvSource(source: string): RegistrySourceRow[] {
  const [header, ...rows] = delimitedRecords(source)
  const columns = header?.cells.map(part => part.trim()) ?? []
  if (columns.length === 0 || rows.length === 0 || columns.some(part => part === '')
      || new Set(columns).size !== columns.length || rows.some(row => row.cells.length !== columns.length)) {
    throw new Error('CSV_COLUMNS')
  }
  return rows.map(row => ({
    rowNo: row.rowNo,
    values: Object.fromEntries(row.cells.map((part, index) => [columns[index], part.trim()])),
  }))
}

export function registryCommandKey(): string {
  const random = crypto.getRandomValues(new Uint8Array(16))
  return 'registry-' + Array.from(random, byte => byte.toString(16).padStart(2, '0')).join('')
}
