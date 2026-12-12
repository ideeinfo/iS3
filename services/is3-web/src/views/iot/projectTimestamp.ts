const formatters = new Map<string, Intl.DateTimeFormat>()

export function projectTimestamp(instant: number, zone: string) {
  let formatter = formatters.get(zone)
  if (!formatter) {
    formatter = new Intl.DateTimeFormat('sv-SE', { timeZone: zone, year: 'numeric', month: '2-digit',
      day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' })
    formatters.set(zone, formatter)
  }
  return formatter.format(instant).replace(' ', 'T')
}

// 用日期两侧的时差回代，拒绝夏令时跳过或重复的当地时间。
export function projectInstant(local: string, zone: string) {
  const wall = local.length === 16 ? local + ':00' : local
  const time = Date.parse(wall + 'Z')
  if (!Number.isFinite(time)) return new Date(NaN)
  const matches = new Set<number>()
  for (const delta of [-86400000, 0, 86400000]) {
    const offset = Date.parse(projectTimestamp(time + delta, zone) + 'Z') - time - delta
    if (projectTimestamp(time - offset, zone) === wall) matches.add(time - offset)
  }
  return new Date(matches.size === 1 ? [...matches][0] : NaN)
}

export function bindingInterval(start: string | null | undefined, end: string | null | undefined,
  zone: string, initial: string, present: string) {
  if (!start) return ''
  const local = (value: string) => projectTimestamp(Date.parse(value), zone).replace('T', ' ')
  return (start.startsWith('0001-') ? initial : local(start)) + ' → ' + (end ? local(end) : present)
}
