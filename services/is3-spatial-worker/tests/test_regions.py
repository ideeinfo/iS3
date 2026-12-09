import json
import unittest

import numpy as np
from rasterio.io import MemoryFile
from rasterio.transform import from_origin
from rasterio.warp import transform_geom
from shapely.geometry import box, mapping

from app.main import AnalysisRequest, InvalidInput, calculate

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
