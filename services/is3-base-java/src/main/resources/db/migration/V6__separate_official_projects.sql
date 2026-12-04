INSERT INTO project (project_id, name) VALUES
    ('PRJ-SHATIN', '香港沙田防洪示范项目'),
    ('PRJ-BRIDGE', '城市桥梁结构健康监测项目'),
    ('PRJ-SIPING', '同济四平路校区建筑能耗项目')
ON CONFLICT (project_id) DO NOTHING;

INSERT INTO project_spatial (project_id, origin_lon, origin_lat, local_crs, default_view_json) VALUES
    ('PRJ-SHATIN', 114.1917, 22.3819, 'DEMO-ENU',
        '{"crs":"DEMO-ENU","eye":[100,-550,220],"target":[270,-295,3.2],"fovDeg":45}'),
    ('PRJ-BRIDGE', 121.5000, 31.2800, 'BRIDGE-ENU',
        '{"crs":"BRIDGE-ENU","eye":[120,-240,100],"target":[0,0,0],"fovDeg":45}'),
    ('PRJ-SIPING', 121.4956, 31.2854, 'ENU',
        '{"crs":"ENU","eye":[0,-320,220],"target":[0,0,0],"fovDeg":45}')
ON CONFLICT (project_id) DO NOTHING;
