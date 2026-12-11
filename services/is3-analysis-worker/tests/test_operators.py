from pathlib import Path
import sys

import pytest

sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from app.operators import InvalidInput, forecast, interpolate, inundation, profile


def test_forecast_ignores_spike_and_preserves_interval():
    observed = (
        "sampledAt,value\n"+
        "\n".join(f"2026-12-01T00:{i:02}:00+00:00,{90 if i == 3 else 2 + i}" for i in range(8))
    ).encode()
    result = forecast(observed,{"horizon":2,"unit":"m"})
    assert result["metrics"]["anomalies"] == 1
    assert result["metrics"]["sampleIntervalSeconds"] == 60
    assert result["observations"][3]["excluded"]
    assert [row["value"] for row in result["prediction"]] == [10,11]


def test_surface_preserves_measured_points_and_has_real_contours():
    raw = b"x,y,value\n0,0,0\n4,0,2\n0,4,4\n4,4,6\n"
    result = interpolate(raw,{"cells":8,"levels":[3]})
    assert result["grid"][0][0] == 0
    assert result["grid"][-1][-1] == 6
    assert result["metrics"]["cells"] == 64
    assert result["contours"]["features"]
    assert all(line["properties"]["value"] == 3 for line in result["contours"]["features"])


def test_flood_uses_connectivity_and_computes_cut_fill_in_square_metres():
    data = b"""ncols 3
nrows 3
xllcorner 0
yllcorner 0
cellsize 2
NODATA_value -9999
1 5 1
1 5 1
1 5 -9999
"""
    result = inundation(data,{"sourceRow":0,"sourceColumn":0,"waterLevel":2,"risePerStep":4,"steps":2,"targetGrade":3})
    assert result["steps"][0]["areaM2"] == 12
    assert result["steps"][0]["volumeM3"] == 12
    assert result["steps"][1]["areaM2"] == 32
    assert result["metrics"]["fillM3"] == 40
    assert result["metrics"]["cutM3"] == 24
    assert result["grid"] == [[5,1,5],[5,1,5],[5,1,None]]


def test_profile_orders_stations_and_reports_differential_displacement():
    result=profile(b"station,pointId,displacement,baseline\n4,B,11,3\n0,A,1,1",{})
    assert [row["pointId"] for row in result["sections"]] == ["A","B"]
    assert result["sections"][1]["slopePerM"] == 2
    assert result["metrics"]["maxAbsoluteChange"] == 8


def test_profile_rejects_duplicate_station_and_nonfinite_data():
    with pytest.raises(InvalidInput):
        profile(b"station,pointId,displacement\n4,B,nan\n4,A,1",{})
