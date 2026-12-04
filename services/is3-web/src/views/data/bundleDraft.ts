import type { BundleAsset } from './assetBundle'

export type DraftAsset = Omit<BundleAsset, 'content'> & { state: 'pending' | 'staged' | 'failed' }
export type BundleDraft = {
  id: string
  revision: number
  name: string
  rows: DraftAsset[]
  issue: string
}

export type DraftArchive = { batchId: string; file: File }

// The archive is stored once. Each completed immutable upload only updates the small batch record.
async function database(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const open = indexedDB.open('is3-bundle-drafts', 1)
    open.onupgradeneeded = () => {
      open.result.createObjectStore('batches')
      open.result.createObjectStore('archives')
    }
    open.onsuccess = () => resolve(open.result)
    open.onerror = () => reject(open.error)
  })
}

export async function readDraft<T extends BundleDraft | DraftArchive>(scope: string, store: 'batches' | 'archives'): Promise<T | undefined> {
  const db = await database()
  try {
    return await new Promise<T | undefined>((resolve, reject) => {
      const get = db.transaction(store).objectStore(store).get(scope)
      get.onsuccess = () => resolve(get.result as T | undefined)
      get.onerror = () => reject(get.error)
    })
  } finally { db.close() }
}

export async function saveDraft(scope: string, batch: BundleDraft, archive?: File | null) {
  const db = await database()
  try {
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(['batches', 'archives'], 'readwrite')
      const store = tx.objectStore('batches')
      tx.oncomplete = () => resolve()
      tx.onabort = () => reject(tx.error ?? new Error('DRAFT_CHANGED'))
      tx.onerror = () => reject(tx.error)
      const get = store.get(scope)
      get.onsuccess = () => {
        const previous = get.result as BundleDraft | undefined
        if (!(archive instanceof File) && (previous?.id !== batch.id || previous.revision !== batch.revision)) {
          tx.abort()
          return
        }
        store.put({ ...batch, revision: batch.revision + 1 }, scope)
        const archives = tx.objectStore('archives')
        if (archive) archives.put({ batchId: batch.id, file: archive }, scope)
        else if (archive === null) archives.delete(scope)
      }
    })
    batch.revision++
  } finally { db.close() }
}
