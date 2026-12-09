"""Calculate registered polygon/GeoTIFF statistics on the private platform network."""
import json
import math
import os
import secrets
from contextlib import ExitStack
from typing import Annotated

import anyio
import numpy as np
import rasterio
import shapely
from fastapi import FastAPI, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field, StringConstraints, ValidationError
from rasterio.io import MemoryFile
from rasterio.warp import transform_geom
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
