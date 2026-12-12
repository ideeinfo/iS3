import base64
import json
import unittest
from unittest.mock import patch
import app.main as worker

import numpy as np
from rasterio.io import MemoryFile
from rasterio.transform import from_origin
from rasterio.warp import transform_geom
from shapely.geometry import box, mapping

from app.main import (
    AnalysisRequest,
    InvalidInput,
    ProcessDemRequest,
    ProcessOrthoRequest,
    calculate,
    process_dem_raster,
    process_ortho_raster,
)

ORIGIN = from_origin(500000, 2250020, 10, 10)
CRS = "EPSG:32650"


def feature(key, outline):
    return {"type": "Feature", "id": key, "properties": {"source": key},
            "geometry": transform_geom(CRS, "EPSG:4326", mapping(outline))}


def vector(*features):
    return json.dumps({"type": "FeatureCollection", "features": features}).encode()


def grid(values, transform=ORIGIN):
    with MemoryFile() as memory:
        with memory.open(driver="GTiff", width=2, height=2, count=1, dtype="float32",
                         crs=CRS, transform=transform, nodata=-9999) as output:
            output.write(np.array(values, dtype="float32"), 1)
        return memory.read()


class SpatialRegionsTest(unittest.TestCase):
    def setUp(self):
        self.binding = AnalysisRequest(objectId="ROOT", featureIdField="source", validateOnly=False, objects=[
            {"objectId": "A", "featureIds": ["f-a"]},
            {"objectId": "B", "featureIds": ["f-b"]},
            {"objectId": "C", "featureIds": ["f-c"]},
        ])
        self.boundary = vector(feature("region", box(500000.1, 2250000.1, 500019.9, 2250019.9)))
        self.footprints = vector(feature("f-a", box(500001, 2250011, 500009, 2250019)),
                                 feature("f-b", box(500011, 2250011, 500019, 2250019)),
                                 feature("f-c", box(500011, 2250001, 500019, 2250009)))
        self.ground = grid([[10, 20], [30, -9999]])
        self.water = grid([[.25, 0], [.4, -9999]])

    def test_maps_analytics_to_objects_including_zero_and_nodata(self):
        receipt = calculate(self.binding, self.boundary, self.footprints, self.ground, self.water)
        objects = {row["objectId"]: row for row in receipt["objects"]}
        self.assertEqual(set(objects), {"ROOT", "A", "B", "C"})
        self.assertAlmostEqual(objects["A"]["areaM2"], 64, places=5)
        self.assertAlmostEqual(objects["A"]["depth"]["inundatedAreaM2"], 64, places=5)
        self.assertAlmostEqual(objects["A"]["depth"]["maxDepthM"], .25)
        self.assertAlmostEqual(objects["B"]["ground"]["meanGroundM"], 20)
        self.assertEqual(objects["B"]["depth"], {"coverage": 1, "inundatedAreaM2": 0, "maxDepthM": 0})
        self.assertEqual(objects["C"]["ground"], {"coverage": 0, "meanGroundM": None})
        self.assertEqual(objects["C"]["depth"], {"coverage": 0, "inundatedAreaM2": None, "maxDepthM": None})

    def test_requires_verified_grid_alignment(self):
        shifted = grid([[.25, 0], [.4, 0]], from_origin(500001, 2250020, 10, 10))
        with self.assertRaisesRegex(InvalidInput, "未对齐"):
            calculate(self.binding, self.boundary, self.footprints, self.ground, shifted)

    def test_preflight_rejects_unknown_feature(self):
        self.binding.validateOnly = True
        self.binding.objects[0].featureIds = ["absent"]
        with self.assertRaisesRegex(InvalidInput, "不在选定轮廓版本"):
            calculate(self.binding, self.boundary, self.footprints, self.ground)

    def test_rejects_a_feature_outside_region(self):
        self.binding.validateOnly = True
        boundary = vector(feature("partial", box(500002, 2250012, 500019.9, 2250019.9)))
        with self.assertRaisesRegex(InvalidInput, "超出区域范围"):
            calculate(self.binding, boundary, self.footprints, self.ground)

    def test_process_dem_converts_utm_and_applies_egm2008_offset(self):
        # Non-case location near Hangzhou (UTM 51N around 120.2E, 30.2N)
        transform = from_origin(230000, 3345000, 10, 10)
        with MemoryFile() as mem:
            with mem.open(driver="GTiff", width=16, height=16, count=1, dtype="float32",
                          crs="EPSG:32651", transform=transform, nodata=-9999) as ds:
                ds.write(np.full((16, 16), 25.0, dtype="float32"), 1)
            dem_bytes = mem.read()
        out = process_dem_raster(dem_bytes, ProcessDemRequest(verticalDatum="EGM2008"))
        self.assertEqual(out["crs"], "EPSG:4326")
        self.assertEqual(out["verticalDatum"], "EGM2008")
        self.assertGreater(out["geoidOffsetM"], 5.0)
        self.assertEqual(out["nativeRangeM"], [25.0, 25.0])
        self.assertAlmostEqual(out["ellipsoidRangeM"][0], 25.0 + out["geoidOffsetM"], places=2)
        raw = base64.b64decode(out["heightsCm"])
        self.assertEqual(len(raw), out["rows"] * out["columns"] * 2)

        explicit = process_dem_raster(dem_bytes, ProcessDemRequest(verticalDatum="EGM2008", geoidOffsetM=12.34))
        self.assertEqual(explicit["geoidSource"], "explicit")
        self.assertAlmostEqual(explicit["geoidOffsetM"], 12.34, places=3)

    def test_centimetre_grid_never_silently_clips(self):
        for height in [-500, -327.68, 327.68, 500]:
            with self.assertRaisesRegex(InvalidInput, "超出"):
                worker._encode_height_cm(np.array([height]))
        self.assertEqual(worker._encode_height_cm(np.array([-327.67, 0, 327.67])).tolist(),
                         [-32767, 0, 32767])

    def test_dem_requires_whole_tile_and_valid_height(self):
        for height in (100, 500):
            with MemoryFile() as mem:
                with mem.open(driver="GTiff", width=100, height=100, count=1, dtype="float32",
                              crs="EPSG:4326", transform=from_origin(114, 23, .01, .01)) as ds:
                    ds.write(np.full((100, 100), height, dtype="float32"), 1)
                if height == 500:
                    with self.assertRaisesRegex(InvalidInput, "超出"):
                        process_dem_raster(mem.read(), ProcessDemRequest(verticalDatum="WGS84"))
                with patch.object(worker.rasterio, "open", side_effect=lambda url: mem.open()):
                    def fetch(west):
                        return worker._fetch_online_dem_sync(worker.OnlineGisFetchDemRequest(
                            bbox=[west, 22.1, 114.15, 22.3], geoidOffsetM=0))
                    with self.assertRaisesRegex(InvalidInput, "覆盖不足"):
                        fetch(113.95)
                    if height == 500:
                        with self.assertRaisesRegex(InvalidInput, "超出"):
                            fetch(114.01)
                    else:
                        self.assertEqual(fetch(114.01)["ellipsoidRangeM"], [100, 100])

    def test_process_dem_keeps_a_detailed_survey_grid(self):
        transform = from_origin(114.18, 22.39, .00005, .00005)
        with MemoryFile() as mem:
            with mem.open(driver="GTiff", width=401, height=401, count=1, dtype="float32",
                          crs="EPSG:4326", transform=transform, nodata=-9999) as ds:
                ds.write(np.full((401, 401), 12.0, dtype="float32"), 1)
            dem_bytes = mem.read()
        out = process_dem_raster(dem_bytes, ProcessDemRequest(verticalDatum="HKPD", maxGridDim=512))
        self.assertEqual((out["columns"], out["rows"]), (401, 401))
        self.assertEqual(out["nativeRangeM"], [12.0, 12.0])
        self.assertEqual(len(base64.b64decode(out["heightsCm"])), 401 * 401 * 2)

    def test_process_ortho_reprojects_rgb_geotiff_to_png(self):
        transform = from_origin(230000, 3345000, 5, 5)
        with MemoryFile() as mem:
            with mem.open(driver="GTiff", width=32, height=24, count=3, dtype="uint8",
                          crs="EPSG:32651", transform=transform) as ds:
                ds.write(np.full((24, 32), 40, dtype="uint8"), 1)
                ds.write(np.full((24, 32), 160, dtype="uint8"), 2)
                ds.write(np.full((24, 32), 220, dtype="uint8"), 3)
            ortho_bytes = mem.read()
        out = process_ortho_raster(ortho_bytes, ProcessOrthoRequest(maxDim=64))
        self.assertEqual(out["crs"], "EPSG:4326")
        self.assertEqual(out["bandCount"], 3)
        png = base64.b64decode(out["pngBase64"])
        self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))
        self.assertGreater(out["bounds"][2], out["bounds"][0])
        self.assertGreater(out["bounds"][3], out["bounds"][1])
