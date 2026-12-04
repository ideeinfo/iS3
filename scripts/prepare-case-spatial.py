#!/usr/bin/env python3
"""将已归档的三案例 GIS 原始栅格转为浏览器显示资料。"""
from pathlib import Path
import argparse
import json
import shutil

import numpy as np
from PIL import Image
import rasterio
from rasterio.enums import Resampling
from rasterio.transform import from_bounds
from rasterio.warp import reproject, transform, transform_bounds, transform_geom
from shapely.geometry import box, shape

CASES = {
    'shatin': {
        'folder': '01-沙田', 'id': 'PRJ-SHATIN', 'crs': 'EPSG:2326',
        'origin': [114.1917, 22.3819], 'res': [120, 120],
        'imagery': 'sentinel2-truecolor.tif', 'elevation': 'shatin-landsd-dtm-5m.tif',
        'footprints': 'shatin-landsd-building-1200m.geojson', 'white': 'shatin-building-lod1.glb',
        'elevationSource': 'Hong Kong Lands Department 5 m DTM', 'verticalDatum': 'HKPD',
        'footprintSource': 'Hong Kong Lands Department · Building Polygon',
        'license': 'Hong Kong Lands Department · CSDI Terms and Conditions',
        'licenseUrl': 'https://portal.csdi.gov.hk/csdi-webpage/doc/TNC',
    },
    'bridge': {
        'folder': '02-桥梁示范坐标', 'id': 'PRJ-BRIDGE', 'crs': 'EPSG:32651',
        'origin': [121.5, 31.28], 'bounds': [121.494, 31.274, 121.506, 31.286], 'res': [43, 44],
        'imagery': 'bridge-sentinel2-rgb-wgs84.tif', 'elevation': 'bridge-dsm-glo30.tif',
        'footprints': 'bridge-white-footprints.geojson', 'white': 'bridge-white.glb',
        'elevationSource': 'Copernicus GLO-30 DSM', 'verticalDatum': 'EGM2008',
        'footprintSource': '© OpenStreetMap contributors · ODbL 1.0',
        'license': 'Copernicus GLO-30 · ODbL 1.0',
        'licenseUrl': 'https://www.openstreetmap.org/copyright',
    },
    'siping': {
        'folder': '03-四平路', 'id': 'PRJ-SIPING', 'crs': 'EPSG:32651',
        'origin': [121.4956, 31.2854], 'bounds': [121.4913, 31.2818, 121.4999, 31.2890], 'res': [31, 29],
        'imagery': 'siping-ortho-native.tif', 'elevation': 'siping-dsm.tif',
        'footprints': 'siping-osm-buildings.geojson', 'white': 'siping-reference-white-18.glb',
        'elevationSource': 'Copernicus GLO-30 DSM', 'verticalDatum': 'EGM2008',
        'footprintSource': '© OpenStreetMap contributors · ODbL 1.0',
        'license': 'Copernicus GLO-30 · ODbL 1.0',
        'licenseUrl': 'https://www.openstreetmap.org/copyright',
    },
}


def reproject_raster(path, config, bounds, cols, rows, rgb=False):
    target = np.full((3 if rgb else 1, rows, cols), 0 if rgb else np.nan,
                     dtype=np.uint8 if rgb else np.float32)
    with rasterio.open(path) as source:
        for index, layer in enumerate(target, 1):
            reproject(
                rasterio.band(source, index), layer, src_nodata=source.nodata,
                dst_transform=from_bounds(*bounds, cols, rows), dst_crs=config['crs'],
                dst_nodata=0 if rgb else np.nan, resampling=Resampling.bilinear,
            )
    return target.transpose(1, 2, 0) if rgb else target[0]


def outline_paths(path, crs, bounds):
    west, south, east, north = bounds
    area = box(*bounds)
    outlines = []
    data = json.loads(path.read_text(encoding='utf-8'))
    for feature in data['features']:
        projected = shape(transform_geom('EPSG:4326', crs, feature['geometry']))
        if not projected.is_valid:
            projected = projected.buffer(0)
        clipped = projected.intersection(area)
        polygons = [clipped] if clipped.geom_type == 'Polygon' else getattr(clipped, 'geoms', ())
        for polygon in polygons:
            if polygon.geom_type != 'Polygon' or polygon.is_empty:
                continue
            outlines.append([
                [[round((x - west) / (east - west), 5), round((north - y) / (north - south), 5)]
                 for x, y in ring.coords]
                for ring in (polygon.exterior, *polygon.interiors)
            ])
    return outlines


def prepare(name, config, root, target):
    source = root / config['folder']
    with rasterio.open(source / config['elevation']) as raster:
        bounds = (transform_bounds('EPSG:4326', config['crs'], *config['bounds'])
                  if 'bounds' in config else raster.bounds)
        original = raster.read(1, masked=True)
        native_range = [round(float(original.min()), 2), round(float(original.max()), 2)]
    west, south, east, north = bounds
    width_m, height_m = east - west, north - south
    image_rows = max(64, round(560 * height_m / width_m))
    image = reproject_raster(source / config['imagery'], config, bounds, 560, image_rows, rgb=True)
    grid_cols, grid_rows = config['res']
    grid = reproject_raster(source / config['elevation'], config, bounds, grid_cols, grid_rows)
    assert np.isfinite(grid).sum() >= grid.size * .85, name + ' 的高程覆盖不足'
    assert np.any(image, axis=2).sum() >= image.shape[0]*image.shape[1]*.84, name + ' 的影像覆盖不足'
    rx, ry = transform('EPSG:4326', config['crs'], [config['origin'][0]], [config['origin'][1]])
    footprints = outline_paths(source / config['footprints'], config['crs'], bounds)
    dest = target / name
    dest.mkdir(parents=True, exist_ok=True)
    Image.fromarray(image).save(dest/'orthophoto.webp', quality=90, method=6)
    shutil.copy2(source / config['elevation'], dest/'elevation-source.tif')
    shutil.copy2(source / config['white'], dest/'reference-buildings.glb')
    data = {
        'projectId': config['id'], 'crs': config['crs'], 'bounds': [round(x, 3) for x in bounds],
        'widthM': round(width_m, 2), 'heightM': round(height_m, 2),
        'origin': [round((rx[0] - west) / width_m, 5), round((north - ry[0]) / height_m, 5)],
        'originLonLat': config['origin'], 'footprints': footprints,
        'grid': {'cols': grid_cols, 'rows': grid_rows,
                 'heights': [round(float(z), 2) if np.isfinite(z) else None for z in grid.ravel()],
                 'nativeRangeM': native_range},
        'sources': {
            'image': 'Contains modified Copernicus Sentinel data 2026',
            'elevation': config['elevationSource'], 'footprints': config['footprintSource'],
            'verticalDatum': config['verticalDatum'], 'license': config['license'], 'licenseUrl': config['licenseUrl'],
        },
    }
    (dest/'scene.json').write_text(json.dumps(data, ensure_ascii=False, separators=(',', ':'))+'\n',encoding='utf-8')
    print(config['id'],image.shape[:2], f'{grid_cols}×{grid_rows}', native_range, len(footprints))
    if source.joinpath('LICENSES.md').exists():
        shutil.copy2(source/'LICENSES.md', dest/'来源及许可.md')
    else:
        shutil.copy2(source/'README.md', dest/'来源及许可.md')


if __name__ == '__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    args=parser.parse_args()
    for case, metadata in CASES.items():
        prepare(case, metadata, args.source, args.output)
