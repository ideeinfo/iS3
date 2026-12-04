export function projectClock(locale: string, timeZone?: string, timestamps: string[] = []) {
  const calendar = makeClock('en-CA', timeZone, { year: 'numeric', month: '2-digit', day: '2-digit' })
  const days = new Set(timestamps.filter(time => Number.isFinite(Date.parse(time))).map(time => calendar(time)))
  const options: Intl.DateTimeFormatOptions = {
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
    ...(days.size > 1 ? { month: '2-digit', day: '2-digit' } : {}),
  }
  return makeClock(locale, timeZone, options)
}

function makeClock(locale: string, timeZone: string | undefined, options: Intl.DateTimeFormatOptions) {
  if (timeZone) {
    try {
      const zoned = new Intl.DateTimeFormat(locale, { ...options, timeZone })
      return (time: string | number, _offsetSource?: string) => formatInstant(zoned, time)
    } catch (error) {
      if (!(error instanceof RangeError)) throw error
    }
  }
  const clock = new Intl.DateTimeFormat(locale, { ...options, timeZone: 'UTC' })
  return (time: string | number, offsetSource = typeof time === 'string' ? time : '') => {
    const offset = /([+-])(\d{2}):(\d{2})$/.exec(offsetSource)
    const minutes = offset ? (Number(offset[2]) * 60 + Number(offset[3])) * (offset[1] === '+' ? 1 : -1) : 0
    return formatInstant(clock, time, minutes * 60_000)
  }
}

function formatInstant(clock: Intl.DateTimeFormat, time: string | number, shift = 0) {
  const instant = typeof time === 'number' ? time : Date.parse(time)
  return Number.isFinite(instant) ? clock.format(instant + shift) : '—'
}
