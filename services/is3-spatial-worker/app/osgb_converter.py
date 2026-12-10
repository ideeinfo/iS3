"""Open-source OSGB -> OGC 3D Tiles 1.0 (tileset.json + .b3dm) converter.

Uses Debian OpenSceneGraph (`osgconv`, OSGPL/LGPL-2.1 compatible) to decode native
Smart3D / ContextCapture / DJI Terra `.osgb` LOD hierarchies, parses `metadata.xml`
(ENU:lat,lon / EPSG / SRSOrigin), packs valid glTF 2.0 binary (.glb) wrapped in
3D Tiles 1.0 `.b3dm`, computes ECEF root transform and boundingVolume.box, and
guarantees zero leftover scratch files on exit.
"""
from __future__ import annotations

import base64
import json
import math
import os
import re
import resource
import shutil
import struct
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Optional

import numpy as np
from rasterio.warp import transform as warp_transform

WGS84_A = 6378137.0
WGS84_E2 = 0.0066943799901413165


class OsgbConversionError(ValueError):
    """Raised when an OSGB archive or conversion input is invalid."""


def _enu_to_ecef_matrix(lon_deg: float, lat_deg: float, height_m: float) -> list[float]:
    """Return 4x4 column-major ENU->ECEF transform matrix (Cesium 3D Tiles spec)."""
    lon = math.radians(lon_deg)
    lat = math.radians(lat_deg)
    sin_lon, cos_lon = math.sin(lon), math.cos(lon)
    sin_lat, cos_lat = math.sin(lat), math.cos(lat)
    n_val = WGS84_A / math.sqrt(1.0 - WGS84_E2 * sin_lat * sin_lat)
    tx = (n_val + height_m) * cos_lat * cos_lon
    ty = (n_val + height_m) * cos_lat * sin_lon
    tz = (n_val * (1.0 - WGS84_E2) + height_m) * sin_lat

    # Column-major 4x4: East, North, Up, Translation
    return [
        -sin_lon, cos_lon, 0.0, 0.0,
        -sin_lat * cos_lon, -sin_lat * sin_lon, cos_lat, 0.0,
        cos_lat * cos_lon, cos_lat * sin_lon, sin_lat, 0.0,
        tx, ty, tz, 1.0,
    ]


def parse_metadata_xml(
    meta_path: Optional[Path],
    fallback_lon: Optional[float] = None,
    fallback_lat: Optional[float] = None,
    fallback_height: float = 0.0,
) -> tuple[float, float, float, str, list[float]]:
    """Parse Smart3D/ContextCapture metadata.xml SRS and SRSOrigin."""
    srs_text = "UNKNOWN"
    origin_shift = [0.0, 0.0, 0.0]

    if meta_path and meta_path.is_file():
        try:
            root = ET.fromstring(meta_path.read_text(encoding="utf-8", errors="ignore"))
            srs_el = root.find(".//SRS")
            if srs_el is not None and srs_el.text:
                srs_text = srs_el.text.strip()
            org_el = root.find(".//SRSOrigin")
            if org_el is not None and org_el.text:
                parts = [float(p.strip()) for p in org_el.text.strip().split(",")[:3]]
                if len(parts) == 3 and all(math.isfinite(x) for x in parts):
                    origin_shift = parts
        except Exception as err:
            raise OsgbConversionError(f"无法解析 metadata.xml: {err}") from err

    # Case 1: ENU:lat,lon (standard Smart3D / ContextCapture ENU format)
    enu_match = re.match(r"^ENU:\s*([+-]?\d+(?:\.\d+)?)\s*,\s*([+-]?\d+(?:\.\d+)?)$", srs_text, re.IGNORECASE)
    if enu_match:
        lat_deg = float(enu_match.group(1))
        lon_deg = float(enu_match.group(2))
        if -90 <= lat_deg <= 90 and -180 <= lon_deg <= 180:
            return lon_deg, lat_deg, fallback_height + origin_shift[2], srs_text, origin_shift

    # Case 2: EPSG:xxxx projected CRS with SRSOrigin
    if srs_text.upper().startswith("EPSG:") and origin_shift != [0.0, 0.0, 0.0]:
        try:
            xs, ys = warp_transform(srs_text, "EPSG:4326", [origin_shift[0]], [origin_shift[1]])
            lon_deg, lat_deg = float(xs[0]), float(ys[0])
            if math.isfinite(lon_deg) and math.isfinite(lat_deg):
                return lon_deg, lat_deg, fallback_height + origin_shift[2], srs_text, [0.0, 0.0, 0.0]
        except Exception:
            pass

    if fallback_lon is not None and fallback_lat is not None:
        return float(fallback_lon), float(fallback_lat), float(fallback_height), srs_text, origin_shift

    raise OsgbConversionError(
        f"无法从 metadata.xml 确定 WGS84 坐标原点（SRS={srs_text}），请提供 originLon / originLat"
    )


def _parse_obj_mesh(obj_path: Path, shift: list[float]) -> tuple[np.ndarray, np.ndarray, Optional[np.ndarray], Optional[bytes], str]:
    """Parse OBJ geometry written by osgconv into flat triangle arrays (Y-up for glTF)."""
    raw_v: list[tuple[float, float, float]] = []
    raw_vt: list[tuple[float, float]] = []
    face_v_idx: list[int] = []
    face_vt_idx: list[int] = []

    sx, sy, sz = shift
    with obj_path.open("r", encoding="utf-8", errors="ignore") as fh:
        for line in fh:
            if line.startswith("v "):
                parts = line.split()
                if len(parts) >= 4:
                    # OSGB ENU is Z-up (X=East, Y=North, Z=Up); glTF is Y-up (X=East, Y=Up, Z=-North)
                    x = float(parts[1]) + sx
                    y = float(parts[2]) + sy
                    z = float(parts[3]) + sz
                    raw_v.append((x, z, -y))
            elif line.startswith("vt "):
                parts = line.split()
                if len(parts) >= 3:
                    raw_vt.append((float(parts[1]), 1.0 - float(parts[2])))
            elif line.startswith("f "):
                tokens = line.split()[1:]
                if len(tokens) < 3:
                    continue
                parsed_v: list[int] = []
                parsed_vt: list[int] = []
                for tok in tokens:
                    sub = tok.split("/")
                    vi = int(sub[0])
                    vi = vi - 1 if vi > 0 else len(raw_v) + vi
                    parsed_v.append(vi)
                    if len(sub) > 1 and sub[1]:
                        ti = int(sub[1])
                        ti = ti - 1 if ti > 0 else len(raw_vt) + ti
                        parsed_vt.append(ti)
                # Fan triangulation
                for k in range(1, len(parsed_v) - 1):
                    face_v_idx.extend([parsed_v[0], parsed_v[k], parsed_v[k + 1]])
                    if len(parsed_vt) == len(parsed_v):
                        face_vt_idx.extend([parsed_vt[0], parsed_vt[k], parsed_vt[k + 1]])

    if not raw_v or not face_v_idx:
        raise OsgbConversionError(f"瓦片 {obj_path.name} 未包含有效三角网几何")

    v_arr = np.asarray(raw_v, dtype=np.float32)
    idx_arr = np.asarray(face_v_idx, dtype=np.int32)
    valid_mask = (idx_arr >= 0) & (idx_arr < len(v_arr))
    if not valid_mask.all():
        # Filter invalid triangles
        tri = idx_arr.reshape(-1, 3)
        ok = ((tri >= 0) & (tri < len(v_arr))).all(axis=1)
        idx_arr = tri[ok].reshape(-1)
        if idx_arr.size == 0:
            raise OsgbConversionError(f"瓦片 {obj_path.name} 顶点索引无效")

    positions = v_arr[idx_arr]
    uvs: Optional[np.ndarray] = None
    if raw_vt and len(face_vt_idx) == len(face_v_idx):
        vt_arr = np.asarray(raw_vt, dtype=np.float32)
        t_idx = np.clip(np.asarray(face_vt_idx, dtype=np.int32), 0, len(vt_arr) - 1)
        if len(t_idx) == len(positions):
            uvs = vt_arr[t_idx]

    indices = np.arange(len(positions), dtype=np.uint32)

    # Check if osgconv emitted a texture image alongside the OBJ/MTL
    tex_bytes: Optional[bytes] = None
    tex_mime = "image/jpeg"
    for ext, mime in ((".jpg", "image/jpeg"), (".jpeg", "image/jpeg"), (".png", "image/png")):
        candidates = sorted(obj_path.parent.glob(f"*{ext}"))
        if candidates:
            tex_bytes = candidates[0].read_bytes()
            tex_mime = mime
            break

    return positions, indices, uvs, tex_bytes, tex_mime


def _pack_glb(
    positions: np.ndarray,
    indices: np.ndarray,
    uvs: Optional[np.ndarray],
    tex_bytes: Optional[bytes],
    tex_mime: str,
) -> bytes:
    """Pack positions (+ optional UVs & texture) into a valid glTF 2.0 binary (.glb)."""
    pos_bytes = positions.astype("<f4").tobytes()
    idx_bytes = indices.astype("<u4").tobytes()

    bin_chunks = [pos_bytes, idx_bytes]
    buffer_views = [
        {"buffer": 0, "byteOffset": 0, "byteLength": len(pos_bytes), "target": 34962},
        {"buffer": 0, "byteOffset": len(pos_bytes), "byteLength": len(idx_bytes), "target": 34963},
    ]
    offset = len(pos_bytes) + len(idx_bytes)

    pos_min = positions.min(axis=0).astype(float).tolist()
    pos_max = positions.max(axis=0).astype(float).tolist()

    accessors = [
        {
            "bufferView": 0,
            "componentType": 5126,
            "count": int(len(positions)),
            "type": "VEC3",
            "min": pos_min,
            "max": pos_max,
        },
        {
            "bufferView": 1,
            "componentType": 5125,
            "count": int(len(indices)),
            "type": "SCALAR",
        },
    ]
    attributes: dict[str, int] = {"POSITION": 0}
    material: dict = {
        "pbrMetallicRoughness": {
            "baseColorFactor": [0.85, 0.87, 0.90, 1.0],
            "metallicFactor": 0.0,
            "roughnessFactor": 0.9,
        },
        "doubleSided": True,
    }
    gltf: dict = {
        "asset": {"version": "2.0", "generator": "iS3-OSGB-Converter/1.0"},
        "scene": 0,
        "scenes": [{"nodes": [0]}],
        "nodes": [{"mesh": 0}],
        "meshes": [{"primitives": [{"attributes": attributes, "indices": 1, "material": 0}]}],
        "materials": [material],
        "accessors": accessors,
        "bufferViews": buffer_views,
        "buffers": [],
    }

    if uvs is not None and tex_bytes is not None:
        uv_bytes = uvs.astype("<f4").tobytes()
        bin_chunks.append(uv_bytes)
        uv_view_idx = len(buffer_views)
        buffer_views.append({"buffer": 0, "byteOffset": offset, "byteLength": len(uv_bytes), "target": 34962})
        offset += len(uv_bytes)
        uv_acc_idx = len(accessors)
        accessors.append({
            "bufferView": uv_view_idx,
            "componentType": 5126,
            "count": int(len(uvs)),
            "type": "VEC2",
        })
        attributes["TEXCOORD_0"] = uv_acc_idx

        # Align texture bufferView to 4 bytes
        pad = (4 - (offset % 4)) % 4
        if pad:
            bin_chunks.append(b"\x00" * pad)
            offset += pad
        bin_chunks.append(tex_bytes)
        tex_view_idx = len(buffer_views)
        buffer_views.append({"buffer": 0, "byteOffset": offset, "byteLength": len(tex_bytes)})
        offset += len(tex_bytes)

        gltf["images"] = [{"bufferView": tex_view_idx, "mimeType": tex_mime}]
        gltf["samplers"] = [{"magFilter": 9729, "minFilter": 9987}]
        gltf["textures"] = [{"sampler": 0, "source": 0}]
        material["pbrMetallicRoughness"]["baseColorFactor"] = [1.0, 1.0, 1.0, 1.0]
        material["pbrMetallicRoughness"]["baseColorTexture"] = {"index": 0}

    bin_blob = b"".join(bin_chunks)
    bin_pad = (4 - (len(bin_blob) % 4)) % 4
    bin_blob += b"\x00" * bin_pad
    gltf["buffers"] = [{"byteLength": len(bin_blob)}]

    json_blob = json.dumps(gltf, separators=(",", ":")).encode("utf-8")
    json_pad = (4 - (len(json_blob) % 4)) % 4
    json_blob += b" " * json_pad

    total_length = 12 + 8 + len(json_blob) + 8 + len(bin_blob)
    header = struct.pack("<III", 0x46546C67, 2, total_length)
    json_chunk = struct.pack("<II", len(json_blob), 0x4E4F534A) + json_blob
    bin_chunk = struct.pack("<II", len(bin_blob), 0x004E4942) + bin_blob
    return header + json_chunk + bin_chunk


def _pack_b3dm(glb_bytes: bytes) -> bytes:
    """Wrap a glTF 2.0 binary (.glb) inside a valid 3D Tiles 1.0 .b3dm payload."""
    ft_json = b'{"BATCH_LENGTH":0}'
    # 28-byte header + ft_json must be 8-byte aligned
    ft_pad = (8 - ((28 + len(ft_json)) % 8)) % 8
    ft_json += b" " * ft_pad
    total_len = 28 + len(ft_json) + len(glb_bytes)
    header = struct.pack("<4sIIIIII", b"b3dm", 1, total_len, len(ft_json), 0, 0, 0)
    return header + ft_json + glb_bytes


def _box_from_enu_bounds(min_enu: np.ndarray, max_enu: np.ndarray) -> list[float]:
    center = (min_enu + max_enu) / 2.0
    half = np.maximum((max_enu - min_enu) / 2.0, 0.5)
    return [
        round(float(center[0]), 4), round(float(center[1]), 4), round(float(center[2]), 4),
        round(float(half[0]), 4), 0.0, 0.0,
        0.0, round(float(half[1]), 4), 0.0,
        0.0, 0.0, round(float(half[2]), 4),
    ]


def _lod_rank(path: Path) -> tuple[int, str]:
    m = re.search(r"_L(\d+)", path.stem, re.IGNORECASE)
    return (int(m.group(1)) if m else 0, path.name)


def convert_osgb_archive(
    archive_bytes: bytes,
    max_tiles: int = 16,
    fallback_lon: Optional[float] = None,
    fallback_lat: Optional[float] = None,
    fallback_height: float = 0.0,
) -> dict:
    """Convert an OSGB ZIP archive into 3D Tiles 1.0 (tileset.json + .b3dm files)."""
    if shutil.which("osgconv") is None:
        raise OsgbConversionError("当前空间处理容器未安装 OpenSceneGraph (osgconv)")

    t0 = time.perf_counter()
    tmpdir = Path(tempfile.mkdtemp(prefix="is3-osgb-"))
    try:
        in_dir = tmpdir / "input"
        work_dir = tmpdir / "work"
        in_dir.mkdir()
        work_dir.mkdir()

        zip_path = tmpdir / "source.zip"
        zip_path.write_bytes(archive_bytes)
        try:
            with zipfile.ZipFile(zip_path) as zf:
                for info in zf.infolist():
                    if info.is_dir():
                        continue
                    rel = Path(info.filename)
                    if rel.is_absolute() or ".." in rel.parts:
                        raise OsgbConversionError(f"压缩包包含非法路径: {info.filename}")
                    dest = (in_dir / rel).resolve()
                    if not str(dest).startswith(str(in_dir.resolve())):
                        raise OsgbConversionError(f"压缩包路径穿越拦截: {info.filename}")
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    with zf.open(info) as src, dest.open("wb") as dst:
                        shutil.copyfileobj(src, dst)
        except zipfile.BadZipFile as err:
            raise OsgbConversionError("OSGB 输入须为有效的 ZIP 压缩包") from err

        meta_files = list(in_dir.rglob("metadata.xml"))
        meta_path = meta_files[0] if meta_files else None
        lon_deg, lat_deg, height_m, srs_text, origin_shift = parse_metadata_xml(
            meta_path, fallback_lon, fallback_lat, fallback_height
        )

        osgb_files = sorted(in_dir.rglob("*.osgb"), key=_lod_rank)
        if not osgb_files:
            raise OsgbConversionError("压缩包内未找到任何 .osgb 倾斜摄影瓦片文件")

        selected_osgbs = osgb_files[: max(1, min(max_tiles, 48))]
        out_files: list[dict] = []
        children: list[dict] = []
        global_min_enu: Optional[np.ndarray] = None
        global_max_enu: Optional[np.ndarray] = None
        total_vertices = 0
        total_triangles = 0

        for idx, osgb_path in enumerate(selected_osgbs):
            tile_work = work_dir / f"t{idx:03d}"
            tile_work.mkdir()
            obj_out = tile_work / "mesh.obj"
            proc = subprocess.run(
                ["osgconv", "-O", "OutputTextureFiles", str(osgb_path), str(obj_out)],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                timeout=30,
                check=False,
            )
            if proc.returncode != 0 or not obj_out.is_file():
                continue

            try:
                positions, indices, uvs, tex_bytes, tex_mime = _parse_obj_mesh(obj_out, origin_shift)
            except OsgbConversionError:
                continue

            glb_bytes = _pack_glb(positions, indices, uvs, tex_bytes, tex_mime)
            b3dm_bytes = _pack_b3dm(glb_bytes)

            # Convert Y-up positions back to ENU (Z-up) for boundingVolume.box
            enu_x = positions[:, 0]
            enu_y = -positions[:, 2]
            enu_z = positions[:, 1]
            t_min = np.array([enu_x.min(), enu_y.min(), enu_z.min()], dtype=np.float64)
            t_max = np.array([enu_x.max(), enu_y.max(), enu_z.max()], dtype=np.float64)
            global_min_enu = t_min if global_min_enu is None else np.minimum(global_min_enu, t_min)
            global_max_enu = t_max if global_max_enu is None else np.maximum(global_max_enu, t_max)

            lod_num = _lod_rank(osgb_path)[0]
            geom_err = max(0.5, round(64.0 / (2.0 ** max(0, lod_num - 14)), 2)) if lod_num > 0 else 32.0
            rel_uri = f"tiles/tile_{idx:03d}.b3dm"
            out_files.append({
                "relativePath": rel_uri,
                "mediaType": "application/octet-stream",
                "byteSize": len(b3dm_bytes),
                "contentBase64": base64.b64encode(b3dm_bytes).decode("ascii"),
            })
            children.append({
                "boundingVolume": {"box": _box_from_enu_bounds(t_min, t_max)},
                "geometricError": geom_err,
                "refine": "ADD",
                "content": {"uri": rel_uri},
            })
            total_vertices += int(len(positions))
            total_triangles += int(len(indices) // 3)

        if not children or global_min_enu is None or global_max_enu is None:
            raise OsgbConversionError("所有 OSGB 瓦片均未能解析出有效三维几何")

        tileset = {
            "asset": {
                "version": "1.0",
                "tilesetVersion": "is3-osgb-1.0",
                "gltfUpAxis": "Y",
            },
            "geometricError": 256.0,
            "root": {
                "transform": _enu_to_ecef_matrix(lon_deg, lat_deg, height_m),
                "boundingVolume": {"box": _box_from_enu_bounds(global_min_enu, global_max_enu)},
                "geometricError": 128.0,
                "refine": "ADD",
                "children": children,
            },
        }
        tileset_bytes = json.dumps(tileset, ensure_ascii=False, indent=2).encode("utf-8")
        out_files.insert(0, {
            "relativePath": "tileset.json",
            "mediaType": "application/json",
            "byteSize": len(tileset_bytes),
            "contentBase64": base64.b64encode(tileset_bytes).decode("ascii"),
        })

        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        rss_kb = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
        peak_rss_mb = round(rss_kb / 1024.0, 2)

        return {
            "converter": "OpenSceneGraph (osgconv, OSGPL/LGPL-2.1) + iS3 3D Tiles 1.0 Packer",
            "sourceSrs": srs_text,
            "originLon": round(lon_deg, 7),
            "originLat": round(lat_deg, 7),
            "originHeightM": round(height_m, 3),
            "sourceOsgbCount": len(osgb_files),
            "convertedTileCount": len(children),
            "totalVertices": total_vertices,
            "totalTriangles": total_triangles,
            "elapsedMs": elapsed_ms,
            "peakRssMb": peak_rss_mb,
            "scratchDir": str(tmpdir),
            "files": out_files,
        }
    finally:
        shutil.rmtree(tmpdir, ignore_errors=True)
