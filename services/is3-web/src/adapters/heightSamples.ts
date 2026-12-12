export function heightSamples(base64: string, count: number, metresPerUnit: number, encoding?: string) {
  const wide = encoding === 'int32-le-cm'
  if (encoding !== undefined && ((!wide && encoding !== 'int16-le-cm') || metresPerUnit !== 0.01)) {
    throw new Error('高程格网编码与单位不匹配')
  }
  const stride = wide ? 4 : 2
  if (typeof base64 !== 'string' || !Number.isSafeInteger(count) || count < 4 || count > 1024 * 1024
    || base64.length !== 4 * Math.ceil(count * stride / 3)) throw new Error('高程格网长度有误')
  const bytes = Uint8Array.from(atob(base64), char => char.charCodeAt(0))
  if (bytes.byteLength !== count * stride) throw new Error('高程格网长度有误')
  const values = new DataView(bytes.buffer)
  const missing = wide ? -2147483648 : -32768
  return (index: number) => {
    const value = wide ? values.getInt32(index * 4, true) : values.getInt16(index * 2, true)
    return value === missing ? undefined : value
  }
}
