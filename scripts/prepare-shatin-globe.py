#!/usr/bin/env python3
"""从已归档的沙田公开资料制作 Cesium 使用的 WGS84 影像和高程。"""
import argparse
import base64
import hashlib
import io
import json
import math
from pathlib import Path
import time
from urllib.request import Request, urlopen

import numpy as np
from PIL import Image
import rasterio
from rasterio.enums import Resampling
from rasterio.transform import from_bounds
from rasterio.warp import reproject, transform_bounds


ORIGIN = (114.1917, 22.3819)
ZOOM = 16
TILE_SIZE = 256
WEB_HALF = math.pi * 6378137
ENDPOINT = 'https://mapapi.hkmapservice.gov.hk/gs/api/v1.0.0/xyz/imagery/WGS84'
IMAGE_SOURCE = 'https://portal.csdi.gov.hk/csdi-webpage/apidoc/ImageryMapAPI'
DTM_SOURCE = 'https://www.landsd.gov.hk/en/spatial-data/open-data/kf_dtm.html'
TERMS = 'https://portal.csdi.gov.hk/csdi-webpage/doc/TNC'


def project_raster(source, src_transform, src_crs, bounds, cols, rows, nodata=None):
    target = np.zeros((*source.shape[:-2], rows, cols), dtype=source.dtype)
    reproject(source, target, src_transform=src_transform, src_crs=src_crs, src_nodata=nodata,
              dst_transform=from_bounds(*bounds, cols, rows), dst_crs='EPSG:4326',
              dst_nodata=nodata, resampling=Resampling.bilinear)
    return target


def aerial(bbox, cache, download):
    west, south, east, north = transform_bounds('EPSG:4326', 'EPSG:3857', *bbox)
    metres = 2 * WEB_HALF / (2 ** ZOOM)
    first_x, last_x = (math.floor((edge + WEB_HALF) / metres) for edge in (west, east))
    first_y, last_y = (math.floor((WEB_HALF - edge) / metres) for edge in (north, south))
    width, height = ((last_x - first_x + 1) * TILE_SIZE, (last_y - first_y + 1) * TILE_SIZE)
    pieces = Image.new('RGB', (width, height))
    records = []
    cache.mkdir(parents=True, exist_ok=True)
    for y in range(first_y, last_y + 1):
        for x in range(first_x, last_x + 1):
            tile = cache / f'{ZOOM}-{x}-{y}.png'
            url = f'{ENDPOINT}/{ZOOM}/{x}/{y}.png'
            if not tile.is_file() and download:
                time.sleep(1.5)
                with urlopen(Request(url, headers={'User-Agent': 'Mozilla/5.0 iS3 mapping workstation'}), timeout=12) as response:
                    blob = response.read(1048577)
                with Image.open(io.BytesIO(blob)) as image:
                    if image.size != (TILE_SIZE, TILE_SIZE):
                        raise ValueError(f'影像瓦片大小有误 {tile.name}')
                    image.load()
                tile.write_bytes(blob)
            blob = tile.read_bytes()
            with Image.open(io.BytesIO(blob)) as image:
                pieces.paste(image.convert('RGB'), ((x - first_x) * TILE_SIZE, (y - first_y) * TILE_SIZE))
            records.append({'file': tile.name, 'url': url, 'sha256': hashlib.sha256(blob).hexdigest()})
    transform = from_bounds(first_x * metres - WEB_HALF, WEB_HALF - (last_y + 1) * metres,
                            (last_x + 1) * metres - WEB_HALF, WEB_HALF - first_y * metres, width, height)
    return np.asarray(pieces).transpose(2, 0, 1), transform, records


def build(source, cache, output, download=False):
    output.mkdir(parents=True, exist_ok=True)
    elevation = source / 'shatin-landsd-dtm-5m.tif'
    with rasterio.open(elevation) as height:
        bounds = transform_bounds(height.crs, 'EPSG:4326', *height.bounds)
        cols, rows = height.width, height.height
        heights = project_raster(height.read(1, out_dtype='float32'), height.transform, height.crs,
                                 bounds, cols, rows, height.nodata)
    valid = heights != -9999
    if valid.sum() < cols * rows * .95:
        raise ValueError('当地地貌高程覆盖不足')
    cm = np.full((rows, cols), -32768, dtype='<i2')
    cm[valid] = np.round(heights[valid] * 100).astype('<i2')
    logo = base64.b64encode((source / 'landsdlogo.jpg').read_bytes()).decode('ascii')
    photo, photo_transform, records = aerial(bounds, cache, download)
    display_side = 1080
    result = project_raster(photo, photo_transform, 'EPSG:3857', bounds, display_side, display_side)
    Image.fromarray(result.transpose(1, 2, 0)).save(output / 'aerial-wgs84.webp', quality=91, method=6)

    summary = json.loads((source / 'shatin-building-summary.json').read_text())
    model = summary['lod1Glb']
    context = {
        'projectId': 'PRJ-SHATIN', 'crs': 'EPSG:4326', 'bounds': [round(v, 10) for v in bounds],
        'verticalDatum': 'HKPD', 'columns': cols, 'rows': rows,
        'heightsCm': base64.b64encode(cm.tobytes()).decode('ascii'),
        'buildings': {'origin': [*ORIGIN, model['originElevationHKPDMetres']],
                      'count': model['buildingCount'], 'assetId': 'GIS-WHITE', 'version': '1'},
        'imagery': {'assetId': 'GIS-AERIAL', 'version': '1', 'source': IMAGE_SOURCE, 'zoom': ZOOM},
        'elevationSource': DTM_SOURCE, 'terms': TERMS, 'logoJpeg': logo,
    }
    (output / 'globe.json').write_text(json.dumps(context, ensure_ascii=False, separators=(',', ':')) + '\n')
    provenance = {'boundsWgs84': context['bounds'], 'zoom': ZOOM, 'tiles': records, 'dtmSource': DTM_SOURCE,
                  'dtmSha256': hashlib.sha256(elevation.read_bytes()).hexdigest(), 'terms': TERMS}
    (cache / 'sources.json').write_text(json.dumps(provenance, ensure_ascii=False, indent=2) + '\n')
    print(f'已归档 {len(records)} 块航空影像、{cols} × {rows} 格高程和 {model["buildingCount"]} 栋背景建筑。')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('cache', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--download-imagery', action='store_true')
    args = parser.parse_args()
    build(args.source, args.cache, args.output, args.download_imagery)
