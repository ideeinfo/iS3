import { strFromU8, unzipSync } from 'fflate'
import type { RegistrySourceRow } from './registrySource'

const workbook = 'xl/workbook.xml'
const relationships = 'xl/_rels/workbook.xml.rels'
const sharedStrings = 'xl/sharedStrings.xml'
const workbookParts = new Set([workbook, relationships, sharedStrings])
const worksheetPath = /^xl\/worksheets\/[\w.-]+\.xml$/u
const maximumExpandedBytes = 16 * 1024 * 1024

export function firstWorksheet(bytes: Uint8Array, limit = Infinity) {
  let expandedSize = 0
  const parts = unzipSync(bytes, {
    filter(entry) {
      if (!workbookParts.has(entry.name) && !worksheetPath.test(entry.name)) return false
      expandedSize += entry.originalSize
      if (expandedSize > maximumExpandedBytes) throw new Error('WORKBOOK_LIMIT')
      return true
    },
  })
  const book = readXml(parts, workbook)
  const links = readXml(parts, relationships)
  const initial = book.getElementsByTagNameNS('*', 'sheet')[0]
  const sheetRef = initial?.getAttribute('r:id') ?? initial?.getAttributeNS(
    'http://schemas.openxmlformats.org/officeDocument/2006/relationships', 'id',
  )
  const relationship = Array.from(links.getElementsByTagNameNS('*', 'Relationship'))
    .find(link => link.getAttribute('Id') === sheetRef)
  const target = relationship?.getAttribute('Target')
  if (!target || relationship?.getAttribute('TargetMode') === 'External') throw new Error('WORKBOOK_SHEET')
  const base = 'https://workbook.invalid'
  const location = new URL(target, base + '/xl/workbook.xml')
  const path = location.pathname.slice(1)
  if (location.origin !== base || !worksheetPath.test(path)) throw new Error('WORKBOOK_SHEET')

  const strings = parts[sharedStrings]
    ? Array.from(readXml(parts, sharedStrings).getElementsByTagNameNS('*', 'si'), cellText)
    : []
  const source = readXml(parts, path)
  const sheet = source.getElementsByTagNameNS('*', 'row')
  const rows = Array.from(sheet).slice(0, limit)
    .map((row, index) => ({ rowNo: Number(row.getAttribute('r') ?? index + 1), cells: workbookCells(row, strings) }))
  return { name: initial.getAttribute('name') || '', rows, count: sheet.length }
}

export function workbookSource(bytes: Uint8Array): RegistrySourceRow[] {
  const { rows } = firstWorksheet(bytes)
  const header = rows.find(row => row.rowNo === 1)?.cells
  const columns = new Map(Array.from(header ?? []).filter(([column, name]) => column >= 1 && name))
  if (!columns.size || new Set(columns.values()).size !== columns.size) throw new Error('WORKBOOK_HEADERS')

  const records: RegistrySourceRow[] = []
  for (const row of rows) {
    if (row.rowNo < 6) continue
    if (Array.from(row.cells).some(([column, value]) => column >= 1 && value && !columns.has(column))) {
      throw new Error('WORKBOOK_HEADERS')
    }
    const values = Object.fromEntries(Array.from(columns, ([column, name]) => [name, row.cells.get(column) ?? '']))
    if (Object.values(values).some(value => value !== '')) records.push({ rowNo: row.rowNo, values })
  }
  if (!records.length) throw new Error('WORKBOOK_ROWS')
  return records
}

function readXml(parts: Record<string, Uint8Array>, name: string): Document {
  if (!parts[name]) throw new Error('WORKBOOK_PART')
  const text = strFromU8(parts[name])
  if (/<!DOCTYPE/iu.test(text)) throw new Error('WORKBOOK_XML')
  const xml = new DOMParser().parseFromString(text, 'application/xml')
  if (xml.getElementsByTagName('parsererror').length) throw new Error('WORKBOOK_XML')
  return xml
}

function workbookCells(row: Element, strings: readonly string[]): Map<number, string> {
  const cells = new Map<number, string>()
  for (const cell of Array.from(row.getElementsByTagNameNS('*', 'c'))) {
    const coordinate = /^([A-Z]{1,3})[1-9][0-9]*$/u.exec(cell.getAttribute('r') ?? '')
    if (!coordinate) throw new Error('WORKBOOK_COORDINATE')
    const column = Array.from(coordinate[1]).reduce((index, letter) => index * 26 + letter.charCodeAt(0) - 64, 0) - 1
    const raw = cell.getElementsByTagNameNS('*', 'v')[0]?.textContent ?? ''
    const type = cell.getAttribute('t')
    if (type === 'e' && raw) throw new Error('WORKBOOK_VALUE')
    const value = type === 'inlineStr' ? cellText(cell) : (type === 's' && raw ? strings[Number(raw)] : raw)
    if (value === undefined) throw new Error('WORKBOOK_VALUE')
    cells.set(column, value.trim())
  }
  return cells
}

function cellText(parent: Element): string {
  return Array.from(parent.getElementsByTagNameNS('*', 't'), part => part.textContent ?? '').join('')
}
