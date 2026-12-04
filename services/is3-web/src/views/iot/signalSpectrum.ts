export interface SignalValue { time: number; value: number | null }

/** Use the longest observed, regularly sampled span. Missing samples break a span. */
export function spectrum(values: SignalValue[], interval: number) {
  type Observed = { time: number; value: number }
  let span: Observed[] = []
  let longest: Observed[] = []
  for (const entry of values) {
    if (entry.value === null) {
      span = []
      continue
    }
    const previous = span.at(-1)
    if (previous && entry.time - previous.time !== interval) span = []
    span.push({ time: entry.time, value: entry.value })
    if (span.length > longest.length) longest = span
  }
  if (longest.length < 4) return []
  const n = 2 ** Math.floor(Math.log2(longest.length))
  const real = longest.slice(0, n).map(item => item.value)
  const average = real.reduce((sum, value) => sum + value, 0) / n
  const imaginary = Array<number>(n).fill(0)
  for (let index = 0; index < n; index++) real[index] -= average

  for (let index = 1, reversed = 0; index < n; index++) {
    let bit = n >>> 1
    while ((reversed & bit) !== 0) { reversed ^= bit; bit >>>= 1 }
    reversed ^= bit
    if (index < reversed) [real[index], real[reversed]] = [real[reversed], real[index]]
  }
  for (let width = 2; width <= n; width *= 2) {
    for (let start = 0; start < n; start += width) {
      for (let index = 0; index < width / 2; index++) {
        const angle = -2 * Math.PI * index / width
        const even = start + index
        const odd = even + width / 2
        const x = real[odd] * Math.cos(angle) - imaginary[odd] * Math.sin(angle)
        const y = real[odd] * Math.sin(angle) + imaginary[odd] * Math.cos(angle)
        real[odd] = real[even] - x
        imaginary[odd] = imaginary[even] - y
        real[even] += x
        imaginary[even] += y
      }
    }
  }
  return Array.from({ length: n / 2 }, (_, index) => {
    const bin = index + 1
    return {
      hz: bin / (n * interval / 1000),
      amplitude: Math.hypot(real[bin], imaginary[bin]) * (bin === n / 2 ? 1 : 2) / n,
    }
  })
}
