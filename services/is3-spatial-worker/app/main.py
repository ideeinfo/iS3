"""Calculate registered polygon/GeoTIFF statistics on the private platform network."""
import base64
import json
import math
import os
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request
from contextlib import ExitStack
from typing import Annotated, Optional

import anyio
import numpy as np
import rasterio
import shapely
from fastapi import FastAPI, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field, StringConstraints, ValidationError
from rasterio.io import MemoryFile
from rasterio.merge import merge
from rasterio.warp import Resampling, calculate_default_transform, reproject, transform_bounds, transform_geom
from rasterio.windows import Window, from_bounds
from shapely.geometry import shape
from starlette.concurrency import run_in_threadpool
from starlette.datastructures import UploadFile

MAX_VECTOR_BYTES = 4 * 1024**2
MAX_RASTER_BYTES = 16 * 1024**2
MAX_RASTER_PIXELS = 1_048_576
MAX_WORK_PIXELS = 3_000_000
MAX_VERTICES = 100_000
BLOCK_CELLS = 4096
ID = Annotated[str, StringConstraints(min_length=1, max_length=128)]

app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
compute_slot = anyio.Semaphore(1)


class ObjectLink(BaseModel):
    model_config = ConfigDict(extra="forbid")
    objectId: ID
    featureIds: list[ID] = Field(min_length=1, max_length=64)


class AnalysisRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    objectId: ID
    featureIdField: ID
    objects: list[ObjectLink] = Field(max_length=128)
    validateOnly: bool


class ProcessDemRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    verticalDatum: str = Field(default="EGM2008", min_length=1, max_length=64)
    geoidOffsetM: Optional[float] = None
    maxGridDim: int = Field(default=129, ge=8, le=512)


class ProcessOrthoRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    maxDim: int = Field(default=1024, ge=32, le=2048)


# Coarse EGM2008 geoid undulation (N = h_WGS84 - H_orthometric, meters) control grid across China/East Asia
# plus smooth fallback harmonic approximation elsewhere. Users can always override with surveyed geoidOffsetM.
_EGM2008_EAST_ASIA_LATS = [18.0, 22.3, 26.0, 30.2, 31.3, 35.0, 39.9, 45.0]
_EGM2008_EAST_ASIA_LONS = [100.0, 108.0, 114.2, 116.4, 120.2, 121.5, 126.0]
_EGM2008_EAST_ASIA_N = [
    [-25.0, -14.0, -3.5, -1.0, 6.5, 9.5, 18.0],
    [-26.5, -15.5, -2.5, 0.5, 8.2, 11.2, 19.5],
    [-31.0, -18.5, -4.5, -1.5, 9.2, 12.1, 21.0],
    [-36.0, -22.5, -7.8, -4.2, 10.8, 13.0, 22.0],
    [-37.5, -23.5, -8.5, -5.0, 10.6, 11.42, 21.5],
    [-41.0, -26.0, -10.5, -7.2, 7.5, 9.8, 20.0],
    [-43.0, -28.0, -12.0, -8.5, 4.2, 6.8, 17.5],
    [-39.0, -25.0, -11.5, -8.0, 2.0, 4.5, 14.0],
]


def estimate_geoid_offset_m(lon: float, lat: float, vertical_datum: str, explicit_offset: Optional[float]):
    if explicit_offset is not None:
        if not math.isfinite(explicit_offset) or abs(explicit_offset) > 120.0:
            raise InvalidInput("大地水准面改正 geoidOffsetM 须在 -120 至 +120 米范围内")
        return round(float(explicit_offset), 4), "explicit"
    datum = vertical_datum.strip().upper()
    if datum in {"WGS84", "WGS84-ELLIPSOID", "ELLIPSOID", "EPSG:4979"}:
        return 0.0, "datum-fixed"
    if datum in {"HKPD", "HKPD-1980"}:
        return -3.214, "datum-fixed"
    # Bilinear interpolation inside East Asia table, smooth global harmonic fallback outside.
    if _EGM2008_EAST_ASIA_LONS[0] <= lon <= _EGM2008_EAST_ASIA_LONS[-1] and _EGM2008_EAST_ASIA_LATS[0] <= lat <= _EGM2008_EAST_ASIA_LATS[-1]:
        i = max(0, min(len(_EGM2008_EAST_ASIA_LATS) - 2,
                       next((idx - 1 for idx, v in enumerate(_EGM2008_EAST_ASIA_LATS) if v > lat), len(_EGM2008_EAST_ASIA_LATS) - 2)))
        j = max(0, min(len(_EGM2008_EAST_ASIA_LONS) - 2,
                       next((idx - 1 for idx, v in enumerate(_EGM2008_EAST_ASIA_LONS) if v > lon), len(_EGM2008_EAST_ASIA_LONS) - 2)))
        ty = (lat - _EGM2008_EAST_ASIA_LATS[i]) / (_EGM2008_EAST_ASIA_LATS[i + 1] - _EGM2008_EAST_ASIA_LATS[i])
        tx = (lon - _EGM2008_EAST_ASIA_LONS[j]) / (_EGM2008_EAST_ASIA_LONS[j + 1] - _EGM2008_EAST_ASIA_LONS[j])
        n00 = _EGM2008_EAST_ASIA_N[i][j]
        n01 = _EGM2008_EAST_ASIA_N[i][j + 1]
        n10 = _EGM2008_EAST_ASIA_N[i + 1][j]
        n11 = _EGM2008_EAST_ASIA_N[i + 1][j + 1]
        val = (n00 * (1 - tx) + n01 * tx) * (1 - ty) + (n10 * (1 - tx) + n11 * tx) * ty
        return round(float(val), 3), "estimated-egm2008"
    rad_lon, rad_lat = math.radians(lon), math.radians(lat)
    approx = 18.0 * math.cos(rad_lat) * math.sin(rad_lon - 0.9) - 12.0 * math.sin(2.0 * rad_lat) * math.cos(rad_lon)
    return round(float(approx), 3), "estimated-egm2008"


def _encode_height_cm(values):
    scaled = np.rint(np.asarray(values, dtype="float64") * 100.0)
    if not np.isfinite(scaled).all() or np.any(np.abs(scaled) > 2147483647):
        raise InvalidInput("高程非有限或超出 32 位厘米格网可用范围")
    return scaled.astype("<i4" if np.any(np.abs(scaled) > 32767) else "<i2")


def _height_grid(values, valid):
    encoded = _encode_height_cm(values[valid])
    result = np.full(values.shape, np.iinfo(encoded.dtype).min, dtype=encoded.dtype)
    result[valid] = encoded
    return {"heightEncoding": f"int{encoded.itemsize * 8}-le-cm",
            "heightsCm": base64.b64encode(result.tobytes()).decode("ascii")}


def process_dem_raster(source: bytes, spec: ProcessDemRequest):
    with rasterio.Env(GDAL_DISABLE_READDIR_ON_OPEN="EMPTY_DIR", PROJ_NETWORK="OFF"), ExitStack() as stack:
        memory = stack.enter_context(MemoryFile(source))
        raster = stack.enter_context(memory.open(driver="GTiff"))
        if raster.driver != "GTiff" or raster.count != 1 or raster.crs is None:
            raise InvalidInput("自有地形须为带坐标系信息的单波段 GeoTIFF")
        if raster.width < 2 or raster.height < 2 or raster.width * raster.height > MAX_RASTER_PIXELS * 4:
            raise InvalidInput(f"自有地形像元数须在 4 至 {MAX_RASTER_PIXELS * 4:,} 之间")
        west, south, east, north = transform_bounds(raster.crs, "EPSG:4326", *raster.bounds, densify_pts=21)
        if not (-180 <= west < east <= 180 and -90 <= south < north <= 90):
            raise InvalidInput("自有地形转换至 WGS84 后的地理范围无效")
        center_lon = (west + east) / 2.0
        center_lat = (south + north) / 2.0
        geoid_offset, geoid_source = estimate_geoid_offset_m(center_lon, center_lat, spec.verticalDatum, spec.geoidOffsetM)

        dst_transform, dst_w, dst_h = calculate_default_transform(
            raster.crs, "EPSG:4326", raster.width, raster.height, *raster.bounds
        )
        scale_down = max(dst_w / spec.maxGridDim, dst_h / spec.maxGridDim, 1.0)
        out_w = max(2, min(spec.maxGridDim, int(round(dst_w / scale_down))))
        out_h = max(2, min(spec.maxGridDim, int(round(dst_h / scale_down))))
        out_transform = rasterio.transform.from_bounds(west, south, east, north, out_w, out_h)

        src_band = raster.read(1, masked=True).astype("float64")
        src_vals = (src_band * raster.scales[0] + raster.offsets[0]).filled(np.nan)
        finite_src = src_vals[np.isfinite(src_vals)]
        if finite_src.size == 0:
            raise InvalidInput("自有地形不包含有效高程像元")
        native_min = round(float(finite_src.min()), 4)
        native_max = round(float(finite_src.max()), 4)

        dst_arr = np.full((out_h, out_w), np.nan, dtype="float64")
        reproject(
            source=src_vals,
            destination=dst_arr,
            src_transform=raster.transform,
            src_crs=raster.crs,
            src_nodata=np.nan,
            dst_transform=out_transform,
            dst_crs="EPSG:4326",
            dst_nodata=np.nan,
            resampling=Resampling.bilinear,
        )
        # 椭球高以厘米保存，各位宽的最小值仅用于缺测。
        ellipsoid_arr = dst_arr + geoid_offset
        valid_mask = np.isfinite(ellipsoid_arr)
        if not valid_mask.any():
            raise InvalidInput("自有地形重投影后无有效高程值")
        ellip_min = round(float(ellipsoid_arr[valid_mask].min()), 4)
        ellip_max = round(float(ellipsoid_arr[valid_mask].max()), 4)

        return {
            "kind": "dem_terrain_grid",
            "crs": "EPSG:4326",
            "sourceCrs": raster.crs.to_string(),
            "sourceWidth": int(raster.width),
            "sourceHeight": int(raster.height),
            "bounds": [round(float(west), 7), round(float(south), 7), round(float(east), 7), round(float(north), 7)],
            "centerLon": round(float(center_lon), 7),
            "centerLat": round(float(center_lat), 7),
            "columns": int(out_w),
            "rows": int(out_h),
            "verticalDatum": spec.verticalDatum.strip(),
            "geoidOffsetM": geoid_offset,
            "geoidSource": geoid_source,
            "nativeRangeM": [native_min, native_max],
            "ellipsoidRangeM": [ellip_min, ellip_max],
            "metresPerUnit": 0.01,
            **_height_grid(ellipsoid_arr, valid_mask),
        }


def process_ortho_raster(source: bytes, spec: ProcessOrthoRequest):
    with rasterio.Env(GDAL_DISABLE_READDIR_ON_OPEN="EMPTY_DIR", PROJ_NETWORK="OFF"), ExitStack() as stack:
        memory = stack.enter_context(MemoryFile(source))
        raster = stack.enter_context(memory.open(driver="GTiff"))
        if raster.driver != "GTiff" or raster.count not in {1, 3, 4} or raster.crs is None:
            raise InvalidInput("自有正射影像须为带坐标系信息的 1/3/4 波段 GeoTIFF")
        if raster.width < 2 or raster.height < 2 or raster.width * raster.height > MAX_RASTER_PIXELS * 8:
            raise InvalidInput(f"自有正射影像像元数须在 4 至 {MAX_RASTER_PIXELS * 8:,} 之间")
        west, south, east, north = transform_bounds(raster.crs, "EPSG:4326", *raster.bounds, densify_pts=21)
        if not (-180 <= west < east <= 180 and -90 <= south < north <= 90):
            raise InvalidInput("自有正射影像转换至 WGS84 后的地理范围无效")

        dst_transform, dst_w, dst_h = calculate_default_transform(
            raster.crs, "EPSG:4326", raster.width, raster.height, *raster.bounds
        )
        scale_down = max(dst_w / spec.maxDim, dst_h / spec.maxDim, 1.0)
        out_w = max(2, min(spec.maxDim, int(round(dst_w / scale_down))))
        out_h = max(2, min(spec.maxDim, int(round(dst_h / scale_down))))
        out_transform = rasterio.transform.from_bounds(west, south, east, north, out_w, out_h)

        # Read source bands and normalize to uint8 RGBA
        raw_bands = []
        valid_union = np.zeros((raster.height, raster.width), dtype=bool)
        band_indices = [1, 1, 1] if raster.count == 1 else [1, 2, 3]
        for idx in band_indices:
            masked = raster.read(idx, masked=True)
            valid_union |= ~np.ma.getmaskarray(masked)
            arr = masked.astype("float64").filled(np.nan)
            if raster.dtypes[idx - 1] == "uint8":
                norm = np.clip(np.nan_to_num(arr, nan=0.0), 0, 255).astype("uint8")
            else:
                finite = arr[np.isfinite(arr)]
                if finite.size == 0:
                    norm = np.zeros_like(arr, dtype="uint8")
                else:
                    lo, hi = np.percentile(finite, [2, 98])
                    span = (hi - lo) if hi > lo else 1.0
                    norm = np.clip((np.nan_to_num(arr, nan=lo) - lo) / span * 255.0, 0, 255).astype("uint8")
            raw_bands.append(norm)
        if raster.count == 4:
            alpha_src = raster.read(4).astype("uint8")
        else:
            alpha_src = np.where(valid_union, 255, 0).astype("uint8")
        raw_bands.append(alpha_src)

        out_rgba = np.zeros((4, out_h, out_w), dtype="uint8")
        for b in range(4):
            reproject(
                source=raw_bands[b],
                destination=out_rgba[b],
                src_transform=raster.transform,
                src_crs=raster.crs,
                dst_transform=out_transform,
                dst_crs="EPSG:4326",
                resampling=Resampling.bilinear if b < 3 else Resampling.nearest,
            )
        out_mem = stack.enter_context(MemoryFile())
        with out_mem.open(driver="PNG", width=out_w, height=out_h, count=4, dtype="uint8") as png_ds:
            png_ds.write(out_rgba)
        png_bytes = out_mem.read()
        return {
            "kind": "ortho_imagery_png",
            "crs": "EPSG:4326",
            "sourceCrs": raster.crs.to_string(),
            "sourceWidth": int(raster.width),
            "sourceHeight": int(raster.height),
            "outputWidth": int(out_w),
            "outputHeight": int(out_h),
            "bandCount": int(raster.count),
            "bounds": [round(float(west), 7), round(float(south), 7), round(float(east), 7), round(float(north), 7)],
            "centerLon": round(float((west + east) / 2.0), 7),
            "centerLat": round(float((south + north) / 2.0), 7),
            "pngBytes": len(png_bytes),
            "pngBase64": base64.b64encode(png_bytes).decode("ascii"),
        }


class InvalidInput(ValueError):
    pass


def feature_collection(source: bytes):
    try:
        document = json.loads(source)
    except (ValueError, UnicodeError) as error:
        raise InvalidInput("GeoJSON 无法解析") from error
    if (not isinstance(document, dict) or document.get("type") != "FeatureCollection"
            or document.get("crs") is not None or not isinstance(document.get("features"), list)
            or not 0 < len(document["features"]) <= 10000):
        raise InvalidInput("请提供 1 至 10000 个要素的 WGS84 GeoJSON FeatureCollection")
    return document["features"]


def projected_polygon(feature, crs):
    if not isinstance(feature, dict) or feature.get("type") != "Feature":
        raise InvalidInput("GeoJSON 要素格式不符")
    geometry = feature.get("geometry")
    if not isinstance(geometry, dict) or geometry.get("type") not in {"Polygon", "MultiPolygon"}:
        raise InvalidInput("计算范围和建筑要素需要 Polygon 或 MultiPolygon")
    try:
        original = shape(geometry)
        min_x, min_y, max_x, max_y = original.bounds
        if (original.is_empty or not original.is_valid or shapely.get_num_coordinates(original) > MAX_VERTICES
                or not (-180 <= min_x <= max_x <= 180 and -90 <= min_y <= max_y <= 90)
                or max_x - min_x >= 180):
            raise InvalidInput("范围或建筑轮廓的坐标、拓扑或顶点数无效")
        projected = shape(transform_geom("EPSG:4326", crs, geometry))
        if not projected.is_valid or not math.isfinite(projected.area) or projected.area <= 0:
            raise InvalidInput("轮廓转换到栅格坐标系后无效")
        return projected
    except (KeyError, TypeError, shapely.errors.GEOSException) as error:
        raise InvalidInput("轮廓坐标格式有误") from error


def read_raster(stack, source, label):
    memory = stack.enter_context(MemoryFile(source))
    raster = stack.enter_context(memory.open(driver="GTiff"))
    unit = (raster.units[0] or "").strip().lower() if raster.count else ""
    if (raster.driver != "GTiff" or raster.count != 1 or raster.crs is None
            or not raster.crs.is_projected or not math.isclose(raster.crs.linear_units_factor[1], 1)
            or raster.transform.a <= 0 or raster.transform.e >= 0 or raster.transform.b != 0 or raster.transform.d != 0
            or not all(map(math.isfinite, raster.transform[:6]))
            or raster.width * raster.height > MAX_RASTER_PIXELS
            or unit not in {"", "m", "meter", "meters", "metre", "metres"}):
        raise InvalidInput(f"{label}需要单波段米制投影 GeoTIFF，最多 {MAX_RASTER_PIXELS:,} 个像元")
    return raster


def grid_window(raster, geom):
    area = geom.intersection(shapely.box(*raster.bounds))
    if area.is_empty or area.area <= 0:
        return None
    window = from_bounds(*area.bounds, transform=raster.transform)
    left = max(0, math.floor(window.col_off))
    top = max(0, math.floor(window.row_off))
    right = min(raster.width, math.ceil(window.col_off + window.width))
    bottom = min(raster.height, math.ceil(window.row_off + window.height))
    return Window(left, top, right - left, bottom - top)


def summarize(raster, unit, window, water):
    valid_area = wet_area = weighted_sum = 0.0
    maximum = None
    if window is not None:
        width = int(window.width)
        transform = raster.window_transform(window)
        values = raster.read(1, window=window, masked=True).astype("float64")
        values = (values * raster.scales[0] + raster.offsets[0]).filled(np.nan).ravel()
        shapely.prepare(unit)
        cell_area = -transform.a * transform.e
        for start in range(0, values.size, BLOCK_CELLS):
            ids = np.arange(start, min(start + BLOCK_CELLS, values.size))
            ids = ids[np.isfinite(values[ids])]
            if not ids.size:
                continue
            x = transform.c + (ids % width) * transform.a
            y = transform.f + (ids // width) * transform.e
            cells = shapely.box(x, y + transform.e, x + transform.a, y)
            full = shapely.covers(unit, cells)
            areas = np.zeros(ids.size)
            areas[full] = cell_area
            partial = np.flatnonzero(~full)
            touched = partial[shapely.intersects(unit, cells[partial])]
            areas[touched] = shapely.area(shapely.intersection(cells[touched], unit))
            inside = areas > 0
            areas, samples = areas[inside], values[ids[inside]]
            if not areas.size:
                continue
            valid_area += float(areas.sum())
            if water:
                if (samples < 0).any():
                    raise InvalidInput("水深栅格包含未标记为缺测的负水深")
                wet_area += float(areas[samples > 0].sum())
                deepest = float(samples.max())
                maximum = deepest if maximum is None else max(maximum, deepest)
            else:
                weighted_sum += float(np.dot(areas, samples))
    coverage = min(1.0, valid_area / unit.area)
    if water:
        return {"coverage": coverage, "inundatedAreaM2": wet_area if valid_area else None, "maxDepthM": maximum}
    return {"coverage": coverage, "meanGroundM": weighted_sum / valid_area if valid_area else None}


def calculate(spec, boundary, footprints, terrain, depth=None):
    with rasterio.Env(GDAL_DISABLE_READDIR_ON_OPEN="EMPTY_DIR", PROJ_NETWORK="OFF"), ExitStack() as stack:
        ground = read_raster(stack, terrain, "地形")
        water = read_raster(stack, depth, "水深") if depth is not None else None
        if water is not None:
            if water.crs != ground.crs:
                raise InvalidInput("水深和地形的投影坐标系不同，请先完成空间配准")
            for size, other, delta in zip(
                (ground.transform.a, ground.transform.e), (water.transform.a, water.transform.e),
                (ground.transform.c - water.transform.c, ground.transform.f - water.transform.f),
            ):
                offset = delta / size
                if not math.isclose(size, other) or not math.isclose(offset, round(offset), abs_tol=1e-6, rel_tol=0):
                    raise InvalidInput("水深和地形的格网未对齐，请先完成空间配准")

        region = shapely.union_all([projected_polygon(feature, ground.crs) for feature in feature_collection(boundary)])
        if not region.is_valid or not 0 < region.area or shapely.get_num_coordinates(region) > MAX_VERTICES:
            raise InvalidInput("区域边界转换后无效或过于复杂")
        index = {}
        for feature in feature_collection(footprints):
            attributes = feature.get("properties") if isinstance(feature, dict) else None
            identifier = attributes.get(spec.featureIdField) if isinstance(attributes, dict) else None
            if spec.featureIdField == "$id" and isinstance(feature, dict):
                identifier = feature.get("id")
            if isinstance(identifier, bool) or not isinstance(identifier, (int, str)):
                raise InvalidInput("建筑轮廓中有要素缺少有效编号")
            key = str(identifier).strip()
            if not key or len(key) > 128 or key in index:
                raise InvalidInput("建筑轮廓要素编号为空、过长或重复")
            index[key] = feature

        units = {spec.objectId: region}
        for link in spec.objects:
            if link.objectId in units or len(set(link.featureIds)) != len(link.featureIds):
                raise InvalidInput("工程对象或其要素重复")
            if any(key not in index for key in link.featureIds):
                raise InvalidInput(f"对象 {link.objectId} 的要素不在选定轮廓版本中")
            geometry = shapely.union_all([projected_polygon(index[key], ground.crs) for key in link.featureIds])
            if not region.covers(geometry) or shapely.get_num_coordinates(geometry) > MAX_VERTICES:
                raise InvalidInput(f"对象 {link.objectId} 的轮廓超出区域范围或过于复杂")
            units[link.objectId] = geometry

        windows = {key: (grid_window(ground, geom), grid_window(water, geom) if water else None)
                   for key, geom in units.items()}
        if sum(int(window.width * window.height) for pair in windows.values() for window in pair if window) > MAX_WORK_PIXELS:
            raise InvalidInput("计算范围过大，请缩小区域或分区提交")

        result = {"crs": ground.crs.to_string(), "objects": []}
        if not spec.validateOnly:
            for key, geom in units.items():
                ground_window, water_window = windows[key]
                row = {"objectId": key, "areaM2": geom.area, "ground": summarize(ground, geom, ground_window, False)}
                if water is not None:
                    row["depth"] = summarize(water, geom, water_window, True)
                result["objects"].append(row)
        return result


def require_token(request):
    server = os.environ.get("IS3_SPATIAL_WORKER_TOKEN")
    if not server:
        raise HTTPException(503, "空间计算凭据未配置")
    if not secrets.compare_digest(request.headers.get("authorization", ""), "Bearer " + server):
        raise HTTPException(403, "空间计算访问被拒绝")


async def verified_part(form, name, limit):
    uploaded = form.get(name)
    if not isinstance(uploaded, UploadFile):
        raise InvalidInput("缺少计算输入 " + name)
    contents = await uploaded.read(limit + 1)
    if not contents or len(contents) > limit:
        raise InvalidInput("计算输入大小无效 " + name)
    return contents


@app.get("/health")
def health():
    return {"status": "UP"} if os.environ.get("IS3_SPATIAL_WORKER_TOKEN") else {"status": "UNCONFIGURED"}


@app.post("/internal/v1/region-statistics")
async def region_statistics(request: Request):
    require_token(request)
    raw_size = request.headers.get("content-length")
    if raw_size is not None and (not raw_size.isdecimal() or int(raw_size) > 2 * (MAX_VECTOR_BYTES + MAX_RASTER_BYTES) + 131072):
        raise HTTPException(413, "计算输入超过容量")
    try:
        async with compute_slot, request.form(max_files=4, max_fields=1) as form:
            spec = AnalysisRequest.model_validate_json(form.get("spec", ""))
            boundary = await verified_part(form, "boundary", MAX_VECTOR_BYTES)
            footprints = await verified_part(form, "footprints", MAX_VECTOR_BYTES)
            terrain = await verified_part(form, "terrain", MAX_RASTER_BYTES)
            depth = await verified_part(form, "depth", MAX_RASTER_BYTES) if "depth" in form else None
            return await run_in_threadpool(calculate, spec, boundary, footprints, terrain, depth)
    except InvalidInput as error:
        raise HTTPException(422, str(error)) from error
    except (ValidationError, rasterio.errors.RasterioError, shapely.errors.GEOSException, ValueError) as error:
        raise HTTPException(422, "空间资料的文件、几何或格网无法读取") from error


@app.post("/internal/v1/process-dem")
async def process_dem(request: Request):
    require_token(request)
    try:
        async with compute_slot, request.form(max_files=1, max_fields=1) as form:
            raw_spec = form.get("spec")
            spec = ProcessDemRequest.model_validate_json(raw_spec) if raw_spec else ProcessDemRequest()
            dem = await verified_part(form, "dem", MAX_RASTER_BYTES * 2)
            return await run_in_threadpool(process_dem_raster, dem, spec)
    except InvalidInput as error:
        raise HTTPException(422, str(error)) from error
    except (ValidationError, rasterio.errors.RasterioError, ValueError) as error:
        raise HTTPException(422, "自有地形 GeoTIFF 无法解析或坐标系无效") from error


@app.post("/internal/v1/process-ortho")
async def process_ortho(request: Request):
    require_token(request)
    try:
        async with compute_slot, request.form(max_files=1, max_fields=1) as form:
            raw_spec = form.get("spec")
            spec = ProcessOrthoRequest.model_validate_json(raw_spec) if raw_spec else ProcessOrthoRequest()
            ortho = await verified_part(form, "ortho", MAX_RASTER_BYTES * 2)
            return await run_in_threadpool(process_ortho_raster, ortho, spec)
    except InvalidInput as error:
        raise HTTPException(422, str(error)) from error
    except (ValidationError, rasterio.errors.RasterioError, ValueError) as error:
        raise HTTPException(422, "自有正射影像 GeoTIFF 无法解析或坐标系无效") from error


# === Online GIS (Train 3): Copernicus CDSE Sentinel-2 L2A & AWS Copernicus DEM GLO-30 ===
_CDSE_TOKEN_CACHE: dict[str, tuple[str, float]] = {}


class OnlineGisSearchRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    bbox: list[float] = Field(min_length=4, max_length=4)
    startDate: str = Field(default="2026-06-01")
    endDate: str = Field(default="2026-12-31")
    maxCloudCover: float = Field(default=30.0, ge=0.0, le=100.0)
    limit: int = Field(default=6, ge=1, le=20)
    cdseClientId: Optional[str] = None
    cdseClientSecret: Optional[str] = None


class OnlineGisFetchDemRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    bbox: list[float] = Field(min_length=4, max_length=4)
    verticalDatum: str = Field(default="EGM2008", min_length=1, max_length=64)
    geoidOffsetM: Optional[float] = None
    maxGridDim: int = Field(default=129, ge=16, le=256)


class OnlineGisFetchSentinel2Request(BaseModel):
    model_config = ConfigDict(extra="forbid")
    bbox: list[float] = Field(min_length=4, max_length=4)
    startDate: str = Field(default="2026-06-01")
    endDate: str = Field(default="2026-12-31")
    maxCloudCover: float = Field(default=30.0, ge=0.0, le=100.0)
    width: int = Field(default=512, ge=64, le=1536)
    height: int = Field(default=512, ge=64, le=1536)
    cdseClientId: Optional[str] = None
    cdseClientSecret: Optional[str] = None


def _validate_bbox(bbox: list[float]):
    w, s, e, n = bbox
    if not (all(math.isfinite(x) for x in bbox) and -180 <= w < e <= 180 and -90 <= s < n <= 90):
        raise InvalidInput("地理范围 bbox 无效，须为 [west, south, east, north]")
    if (e - w) > 0.5 or (n - s) > 0.5:
        raise InvalidInput("单次在线获取范围超出 0.5°×0.5° 上限，请缩小工程范围")
    return w, s, e, n


def _get_cdse_token(client_id: Optional[str], client_secret: Optional[str]) -> str:
    cid = (client_id or os.environ.get("CDSE_CLIENT_ID") or "").strip()
    sec = (client_secret or os.environ.get("CDSE_CLIENT_SECRET") or "").strip()
    if not cid or not sec:
        raise InvalidInput("未配置 Copernicus CDSE OAuth Client ID 或 Secret，请在系统管理中配置")
    cached = _CDSE_TOKEN_CACHE.get(cid)
    if cached and cached[1] > time.time() + 60:
        return cached[0]
    body = urllib.parse.urlencode({
        "grant_type": "client_credentials",
        "client_id": cid,
        "client_secret": sec,
    }).encode("utf-8")
    req = urllib.request.Request(
        "https://identity.dataspace.copernicus.eu/auth/realms/CDSE/protocol/openid-connect/token",
        data=body,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as err:
        raise HTTPException(502, f"CDSE 认证失败 ({err.code})") from err
    except Exception as err:
        raise HTTPException(503, f"无法连接 CDSE 认证服务: {err}") from err
    token = payload.get("access_token")
    if not token:
        raise HTTPException(502, "CDSE 未返回有效 access_token")
    expires_in = int(payload.get("expires_in", 3600))
    _CDSE_TOKEN_CACHE[cid] = (token, time.time() + expires_in)
    return token


def _copernicus_dem_tile_name(lon: float, lat: float) -> str:
    lat_deg = math.floor(lat)
    lon_deg = math.floor(lon)
    ns = "N" if lat_deg >= 0 else "S"
    ew = "E" if lon_deg >= 0 else "W"
    return f"Copernicus_DSM_COG_10_{ns}{abs(lat_deg):02d}_00_{ew}{abs(lon_deg):03d}_00_DEM"


def _dem_tiles(w, s, e, n):
    # GLO-30 以西北角采样点定位，实际覆盖向西、向北各错开半个像元。
    tiles = []
    half_y = .5 / 3600
    for lat in range(max(-90, math.floor(s - half_y)), min(90, math.ceil(n - half_y))):
        band = abs(lat + .5)
        step = next(size for start, size in [(85, 10), (80, 5), (70, 3), (60, 2), (50, 1.5), (0, 1)] if band >= start)
        half_x = step / 7200
        for lon in range(math.floor(w + half_x), math.ceil(e + half_x)):
            tiles.append(_copernicus_dem_tile_name(lon if lon < 180 else -180, lat))
    if not tiles or len(tiles) > 4:
        raise InvalidInput("在线地形瓦片覆盖不足，请检查范围")
    return tiles


def _tile_url(tile):
    return f"https://copernicus-dem-30m.s3.eu-central-1.amazonaws.com/{tile}/{tile}.tif"


def _search_online_gis_sync(spec: OnlineGisSearchRequest):
    w, s, e, n = _validate_bbox(spec.bbox)
    tiles = _dem_tiles(w, s, e, n)
    dem_tile = tiles[0]
    dem_url = _tile_url(dem_tile)

    sentinel_items = []
    stac_warning = None
    try:
        token = _get_cdse_token(spec.cdseClientId, spec.cdseClientSecret)
        stac_body = json.dumps({
            "collections": ["sentinel-2-l2a"],
            "bbox": [w, s, e, n],
            "datetime": f"{spec.startDate}T00:00:00Z/{spec.endDate}T23:59:59Z",
            "limit": min(50, max(spec.limit * 3, 20)),
        }).encode("utf-8")
        req = urllib.request.Request(
            "https://sh.dataspace.copernicus.eu/api/v1/catalog/1.0.0/search",
            data=stac_body,
            headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=25) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        for feat in data.get("features", []):
            props = feat.get("properties", {})
            cc = props.get("eo:cloud_cover")
            if cc is not None and float(cc) > spec.maxCloudCover:
                continue
            sentinel_items.append({
                "id": feat.get("id"),
                "datetime": props.get("datetime"),
                "cloudCover": round(float(cc), 2) if cc is not None else None,
                "platform": props.get("platform"),
                "resolutionM": 10,
            })
            if len(sentinel_items) >= spec.limit:
                break
    except Exception as err:
        stac_warning = str(err)

    return {
        "bbox": [w, s, e, n],
        "demCandidate": {
            "product": "Copernicus DEM GLO-30 (COG)",
            "tileName": dem_tile,
            "tileNames": tiles,
            "sourceUrl": dem_url,
            "resolutionM": 30,
            "verticalDatum": "EGM2008",
            "note": "GLO-30 为含地表地物的 DSM，精测积水建议上传自有裸地 DTM GeoTIFF",
        },
        "sentinel2Candidates": sentinel_items,
        "warning": stac_warning,
    }


def _fetch_online_dem_sync(spec: OnlineGisFetchDemRequest):
    w, s, e, n = _validate_bbox(spec.bbox)
    center_lon, center_lat = (w + e) / 2.0, (s + n) / 2.0
    tiles = _dem_tiles(w, s, e, n)
    geoid_offset, geoid_source = estimate_geoid_offset_m(center_lon, center_lat, spec.verticalDatum, spec.geoidOffsetM)

    with rasterio.Env(
        GDAL_DISABLE_READDIR_ON_OPEN="EMPTY_DIR",
        CPL_VSIL_CURL_ALLOWED_EXTENSIONS=".tif",
        GDAL_HTTP_TIMEOUT="25",
        PROJ_NETWORK="OFF",
    ), ExitStack() as stack:
        sources = []
        for tile in tiles:
            try:
                src = stack.enter_context(rasterio.open("/vsicurl/" + _tile_url(tile)))
            except rasterio.errors.RasterioIOError as exc:
                raise InvalidInput(f"在线地形瓦片 {tile} 无法读取，未登记地形") from exc
            if (src.count != 1 or src.crs != "EPSG:4326" or not src.transform.is_rectilinear
                    or min(src.res) < 1 / 4000 or max(src.res) > 1):
                raise InvalidInput("在线地形瓦片的坐标系或采样分辨率无效")
            sources.append(src)

        # 只读取工程范围内的原生像元。在共同格网上先核对接缝，再对整幅进行一次双线性采样。
        dx, dy = (min(src.res[i] for src in sources) for i in (0, 1))
        x0, y0 = sources[0].bounds.left, sources[0].bounds.top
        left = x0 + math.floor((w - x0) / dx + 1e-8) * dx
        top = y0 - math.floor((y0 - n) / dy + 1e-8) * dy
        width = math.ceil((e - left) / dx - 1e-8)
        height = math.ceil((top - s) / dy - 1e-8)
        if min(width, height) < 1 or width * height > 4100000:
            raise InvalidInput("在线地形范围或像元数量无效")
        mosaic, transform = merge(sources, bounds=(left, top - height * dy, left + width * dx, top),
                                  res=(dx, dy), nodata=np.nan, dtype="float64",
                                  resampling=Resampling.bilinear)
        if not np.isfinite(mosaic).all():
            raise InvalidInput("在线地形瓦片覆盖不足或存在缺测，未登记地形")
        out_w = max(8, min(spec.maxGridDim, int(math.ceil((e - w) / dx - 1e-8))))
        out_h = max(8, min(spec.maxGridDim, int(math.ceil((n - s) / dy - 1e-8))))
        arr = np.full((out_h, out_w), np.nan, dtype="float64")
        reproject(source=mosaic[0], destination=arr, src_transform=transform, src_crs="EPSG:4326",
                  dst_transform=rasterio.transform.from_bounds(w, s, e, n, out_w, out_h),
                  dst_crs="EPSG:4326", dst_nodata=np.nan, resampling=Resampling.bilinear)
        if not np.isfinite(arr).all():
            raise InvalidInput("在线地形拼接覆盖不足，未登记地形")

    finite = arr[np.isfinite(arr)]
    if finite.size == 0:
        raise InvalidInput("在线 Copernicus DEM 在该范围无有效高程值")
    native_min = round(float(finite.min()), 4)
    native_max = round(float(finite.max()), 4)
    ellip = arr + geoid_offset
    valid = np.isfinite(ellip)
    ellip_min = round(float(ellip[valid].min()), 4)
    ellip_max = round(float(ellip[valid].max()), 4)

    return {
        "kind": "dem_terrain_grid",
        "crs": "EPSG:4326",
        "sourceCrs": "EPSG:4326",
        "sourceProduct": f"Copernicus DEM GLO-30 ({len(tiles)} 幅)",
        "tileNames": tiles,
        "bounds": [round(float(w), 7), round(float(s), 7), round(float(e), 7), round(float(n), 7)],
        "centerLon": round(float(center_lon), 7),
        "centerLat": round(float(center_lat), 7),
        "columns": int(out_w),
        "rows": int(out_h),
        "verticalDatum": spec.verticalDatum.strip(),
        "geoidOffsetM": geoid_offset,
        "geoidSource": geoid_source,
        "nativeRangeM": [native_min, native_max],
        "ellipsoidRangeM": [ellip_min, ellip_max],
        "metresPerUnit": 0.01,
        **_height_grid(ellip, valid),
    }


def _fetch_online_sentinel2_sync(spec: OnlineGisFetchSentinel2Request):
    w, s, e, n = _validate_bbox(spec.bbox)
    token = _get_cdse_token(spec.cdseClientId, spec.cdseClientSecret)
    evalscript = """
//VERSION=3
function setup() {
  return { input: ["B04", "B03", "B02", "dataMask"], output: { bands: 4 } };
}
function evaluatePixel(sample) {
  return [Math.min(1, sample.B04 * 2.5), Math.min(1, sample.B03 * 2.5), Math.min(1, sample.B02 * 2.5), sample.dataMask];
}
""".strip()
    payload = json.dumps({
        "input": {
            "bounds": {"bbox": [w, s, e, n], "properties": {"crs": "http://www.opengis.net/def/crs/EPSG/0/4326"}},
            "data": [{
                "type": "sentinel-2-l2a",
                "dataFilter": {
                    "timeRange": {"from": f"{spec.startDate}T00:00:00Z", "to": f"{spec.endDate}T23:59:59Z"},
                    "maxCloudCoverage": spec.maxCloudCover,
                    "mosaickingOrder": "leastCC",
                },
            }],
        },
        "output": {
            "width": spec.width,
            "height": spec.height,
            "responses": [{"identifier": "default", "format": {"type": "image/png"}}],
        },
        "evalscript": evalscript,
    }).encode("utf-8")
    req = urllib.request.Request(
        "https://sh.dataspace.copernicus.eu/api/v1/process",
        data=payload,
        headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json", "Accept": "image/png"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=45) as resp:
            png_bytes = resp.read()
    except urllib.error.HTTPError as err:
        detail = err.read().decode("utf-8", errors="ignore")[:240]
        raise HTTPException(502, f"Sentinel-2 Process API 错误 ({err.code}): {detail}") from err
    except Exception as err:
        raise HTTPException(503, f"Sentinel-2 拉取失败: {err}") from err
    if not png_bytes.startswith(b"\x89PNG"):
        raise HTTPException(502, "Sentinel-2 未返回有效 PNG 影像")
    return {
        "kind": "ortho_imagery_png",
        "crs": "EPSG:4326",
        "sourceProduct": f"Copernicus Sentinel-2 L2A ({spec.startDate}..{spec.endDate})",
        "bounds": [round(float(w), 7), round(float(s), 7), round(float(e), 7), round(float(n), 7)],
        "outputWidth": spec.width,
        "outputHeight": spec.height,
        "pngBytes": len(png_bytes),
        "pngBase64": base64.b64encode(png_bytes).decode("ascii"),
    }


@app.post("/internal/v1/online-gis/search")
async def online_gis_search(request: Request):
    require_token(request)
    try:
        spec = OnlineGisSearchRequest.model_validate_json(await request.body())
        return await run_in_threadpool(_search_online_gis_sync, spec)
    except InvalidInput as error:
        raise HTTPException(422, str(error)) from error
    except ValidationError as error:
        raise HTTPException(422, "在线 GIS 检索参数无效") from error


@app.post("/internal/v1/online-gis/fetch-dem")
async def online_gis_fetch_dem(request: Request):
    require_token(request)
    try:
        spec = OnlineGisFetchDemRequest.model_validate_json(await request.body())
        async with compute_slot:
            return await run_in_threadpool(_fetch_online_dem_sync, spec)
    except InvalidInput as error:
        raise HTTPException(422, str(error)) from error
    except (ValidationError, rasterio.errors.RasterioError, ValueError) as error:
        raise HTTPException(422, f"在线 DEM 获取或重投影失败: {error}") from error


@app.post("/internal/v1/online-gis/fetch-sentinel2")
async def online_gis_fetch_sentinel2(request: Request):
    require_token(request)
    try:
        spec = OnlineGisFetchSentinel2Request.model_validate_json(await request.body())
        async with compute_slot:
            return await run_in_threadpool(_fetch_online_sentinel2_sync, spec)
    except InvalidInput as error:
        raise HTTPException(422, str(error)) from error
    except ValidationError as error:
        raise HTTPException(422, "在线 Sentinel-2 参数无效") from error


class ConvertOsgbSpec(BaseModel):
    model_config = ConfigDict(extra="forbid")
    maxTiles: int = Field(default=16, ge=1, le=48)
    originLon: Optional[float] = None
    originLat: Optional[float] = None
    originHeightM: float = Field(default=0.0)


@app.post("/internal/v1/convert-osgb")
async def convert_osgb(request: Request):
    require_token(request)
    from app.osgb_converter import OsgbConversionError, convert_osgb_archive

    form = await request.form()
    spec_raw = form.get("spec")
    archive_part = form.get("archive")
    if not isinstance(archive_part, UploadFile):
        raise HTTPException(422, "缺少 OSGB 压缩包文件 (archive)")
    try:
        spec = ConvertOsgbSpec.model_validate_json(spec_raw) if isinstance(spec_raw, str) and spec_raw.strip() else ConvertOsgbSpec()
    except ValidationError as error:
        raise HTTPException(422, "OSGB 转换参数无效") from error
    archive_bytes = await archive_part.read()
    if not archive_bytes or len(archive_bytes) > 64 * 1024 * 1024:
        raise HTTPException(413, "OSGB 压缩包须在 1 字节至 64 MiB 之间")
    try:
        async with compute_slot:
            return await run_in_threadpool(
                convert_osgb_archive,
                archive_bytes,
                spec.maxTiles,
                spec.originLon,
                spec.originLat,
                spec.originHeightM,
            )
    except OsgbConversionError as error:
        raise HTTPException(422, str(error)) from error
