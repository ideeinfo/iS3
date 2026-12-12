// 仅保存当前工作台已校验的解码字节。每次重用前都向服务器重新鉴权、核验摘要。
type Entry = { tag: string; blob: Blob }
const maxItem = 8 * 1024 * 1024
const maxBytes = 24 * 1024 * 1024
const maxEntries = 16

export class SceneAssetCache {
  private readonly items = new Map<string, Entry>()
  private bytes = 0
  private generation = 0

  clear() {
    this.generation++
    this.items.clear()
    this.bytes = 0
  }

  private remove(key: string) {
    const existing = this.items.get(key)
    if (existing) {
      this.bytes -= existing.blob.size
      this.items.delete(key)
    }
  }

  async read(key: string, signal: AbortSignal | undefined, fetchCurrent: (tag?: string) => Promise<Response>) {
    const generation = this.generation
    const cached = this.items.get(key)
    const check = () => {
      signal?.throwIfAborted()
      if (generation !== this.generation) throw new DOMException('场景已切换', 'AbortError')
    }
    try {
      check()
      const response = await fetchCurrent(cached?.tag)
      check()
      const tag = response.headers.get('ETag')
      let blob: Blob
      if (response.status === 304) {
        if (!cached || cached.tag !== tag) throw new Error('ASSET_TAG_MISMATCH')
        blob = cached.blob
      } else {
        const digest = tag?.match(/^W\/"is3-([a-f0-9]{64})"$/)?.[1]
        if (!digest || !tag || response.status !== 200 || !globalThis.crypto?.subtle) {
          this.remove(key)
          return response
        }
        blob = await response.blob()
        check()
        const buffer = await crypto.subtle.digest('SHA-256', await blob.arrayBuffer())
        check()
        const actual = Array.from(new Uint8Array(buffer), v => v.toString(16).padStart(2, '0')).join('')
        if (actual !== digest) throw new Error('ASSET_INTEGRITY_MISMATCH')
      }
      this.remove(key)
      if (blob.size <= maxItem) {
        while (this.items.size >= maxEntries || this.bytes + blob.size > maxBytes) {
          this.remove(this.items.keys().next().value!)
        }
        this.items.set(key, { tag, blob })
        this.bytes += blob.size
      }
      return new Response(blob, { headers: { ETag: tag } })
    } catch (error) {
      if (this.items.get(key) === cached) this.remove(key)
      throw error
    }
  }
}
