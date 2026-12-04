export type ReadRange = (start: number, end: number) => Promise<Uint8Array<ArrayBuffer>>

export async function archiveDirectory(size: number, read: ReadRange) {
  const tailStart = Math.max(0, size - 65557)
  const tail = await read(tailStart, size - 1)
  const view = new DataView(tail.buffer, tail.byteOffset, tail.byteLength)
  let eocd = tail.length - 22
  while (eocd >= 0 && !(view.getUint32(eocd, true) === 0x06054b50
    && eocd + 22 + view.getUint16(eocd + 20, true) === tail.length)) eocd--
  if (eocd < 0) throw Error('INVALID_ARCHIVE')
  if (view.getUint32(eocd + 4, true) !== 0) throw Error('UNSUPPORTED')
  const count = view.getUint16(eocd + 10, true)
  const length = view.getUint32(eocd + 12, true), start = view.getUint32(eocd + 16, true)
  if (start === 0xffffffff || length === 0xffffffff || count === 0xffff) throw Error('UNSUPPORTED')
  if (start + length > tailStart + eocd) throw Error('INVALID_ARCHIVE')
  const limit = Math.min(length, 1024 * 1024)
  const dir = !limit ? new Uint8Array() : start >= tailStart ? tail.subarray(start-tailStart, start-tailStart+limit)
    : await read(start,start+limit-1)
  const dv = new DataView(dir.buffer,dir.byteOffset,dir.byteLength)
  const rows: string[][] = []
  let pos = 0
  while (rows.length < Math.min(160, count) && pos + 46 <= dir.length) {
    if (dv.getUint32(pos,true) !== 0x02014b50) throw Error('INVALID_ARCHIVE')
    const nameLength = dv.getUint16(pos+28,true)
    const next = pos+46+nameLength+dv.getUint16(pos+30,true)+dv.getUint16(pos+32,true)
    if (next > dir.length) break
    const bytes = dir.subarray(pos+46,pos+46+nameLength)
    let name: string
    try { name = new TextDecoder('utf-8',{ fatal:true }).decode(bytes) }
    catch { name = new TextDecoder('gb18030').decode(bytes) }
    rows.push([name, String(dv.getUint32(pos+24,true))])
    pos = next
  }
  if (rows.length !== count && rows.length < 160 && limit === length) throw Error('INVALID_ARCHIVE')
  return { rows, count }
}
