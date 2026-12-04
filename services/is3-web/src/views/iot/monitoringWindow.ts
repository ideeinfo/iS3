export function rollingWindow(now: number, minutes: number) {
  return [new Date(now - minutes * 60_000).toISOString(), new Date(now).toISOString()] as const
}

export function latestSample<T extends { sampledAt: string; value?: number | null }>(series: readonly { series: T[] }[]) {
  let latest: T | undefined
  for (const channel of series) {
    for (const sample of channel.series) {
      if (sample.value != null && Number.isFinite(Date.parse(sample.sampledAt))
        && (!latest || Date.parse(sample.sampledAt) > Date.parse(latest.sampledAt))) latest = sample
    }
  }
  return latest
}
