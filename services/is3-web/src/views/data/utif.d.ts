declare module 'three/addons/libs/utif.module.js' {
  interface TiffPage {
    t256: number[]; t257: number[]; t258?: number[]; t277?: number[]
    t339?: number[]; t42113?: string[]; isLE: boolean; data: Uint8Array
  }
  const tiff: {
    decode(source: ArrayBuffer): TiffPage[]
    decodeImage(source: ArrayBuffer, page: TiffPage, pages: TiffPage[]): void
    toRGBA8(page: TiffPage): Uint8Array
  }
  export default tiff
}
