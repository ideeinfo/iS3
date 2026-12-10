package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.PointPlacementSource;
import com.tongji.is3.poc.generated.model.SavePointLocation;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingRequest;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.ConcurrentLruCache;
import java.io.IOException;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

@Component
public class PointPlacementVerifier {
    private final ProjectSetupRegistry registry;
    private final DataServiceAdapter assets;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ConcurrentLruCache<DataServiceAdapter.Asset, Set<String>> elements;
    private final ConcurrentLruCache<DataServiceAdapter.Asset, JsonNode> maps;

    public PointPlacementVerifier(ProjectSetupRegistry registry, DataServiceAdapter assets, ObjectMapper json,
                                  JdbcTemplate jdbc, Clock clock) {
        this.registry = registry;
        this.assets = assets;
        this.jdbc = jdbc;
        this.clock = clock;
        var index = new ModelElementIndex(json);
        elements = new ConcurrentLruCache<>(48, asset -> {
            try (var file = assets.verify(asset)) { return index.read(file.path()); }
            catch (IOException e) { throw invalid("构件目录无法从当前版本读取"); }
        });
        maps = new ConcurrentLruCache<>(8, asset -> {
            try (var file = assets.verify(asset)) { return json.readTree(file.path().toFile()); }
            catch (IOException e) { throw invalid("地理图层无法读取"); }
        });
    }

    public void check(SessionIdentity identity, UnifyIotTwinBindingRequest binding) {
        var coord = binding.markerCoord();
        check(identity, binding.pointId(), binding.bimElementId(), coord.crs(), coord.e().doubleValue(),
            coord.n().doubleValue(), coord.u().doubleValue(), coord.placement());
    }

    public void check(SessionIdentity identity, String pointId, SavePointLocation input) {
        var coord = input.coordinate();
        var source = coord.placement();
        if (source == null || source.method() == PointPlacementSource.MethodEnum.CONFIGURED_ANCHOR)
            throw invalid("请重新拾取模型表面或 GIS 地形");
        check(identity, pointId, input.bimElementId(), coord.crs(), coord.e().doubleValue(),
            coord.n().doubleValue(), coord.u().doubleValue(), source);
    }

    private void check(SessionIdentity identity, String pointId, String element, String crs,
                       double east, double north, double height, PointPlacementSource source) {
        var doc = registry.lockPlacementSetup(identity.projectId(), source == null ? null : source.configurationVersion());
        if (!doc.has("schemaVersion")) throw invalid("本工程尚未发布测点绑定配置");
        if (doc.path("capabilities").path("iot").isBoolean() && !doc.path("capabilities").path("iot").booleanValue())
            throw invalid("当前配置未启用测点绑定");
        if (source == null) {
            if (doc.path("schemaVersion").asInt() >= 2) throw invalid("本配置需要记录布点来源");
            return;
        }
        if (source.configurationVersion() == null || !"m".equals(source.unit())) throw invalid("布点来源缺少有效修订或单位");
        if (!Double.isFinite(east) || !Double.isFinite(north) || !Double.isFinite(height)) throw invalid("布点坐标无效");
        boolean gis = source.method() == PointPlacementSource.MethodEnum.GIS_SURFACE;
        AssetRef model = gis ? source.modelReference() : source.asset();
        if (!gis || element != null || model != null) {
            if (model == null || element == null)
                throw invalid("所选模型或图层未在该工程修订中登记");
            checkRegisteredModel(identity, doc, pointId, model, gis ? null : source.layerId());
            checkElement(identity, doc, pointId, element, model);
        }
        if (gis) checkMap(identity, doc, source, crs, east, north, height);
        else if (!crs.equals(model.assetId()+":v"+model.version()+"/XYZ") || !"model-local".equals(source.verticalDatum()))
            throw invalid("模型布点的坐标系或高程基准与所选版本不符");
    }

    private void checkElement(SessionIdentity identity, JsonNode doc, String pointId, String id, AssetRef model) {
        var names = elements.get(assets.requireAsset(identity, model.assetId(), model.version()));
        var alias = doc.path("iot").path("points").path(pointId);
        if (id.equals(alias.path("componentId").asText()) && !alias.path("objectId").asText().isBlank())
            id = alias.path("objectId").asText();
        String prefix = model.assetId() + "@" + model.version() + "/";
        String key = id.startsWith(prefix) ? id.substring(prefix.length()) : id;
        if (!names.contains(key)) throw invalid("该构件在指定模型版本中不存在");
    }

    private void checkRegisteredModel(SessionIdentity identity, JsonNode doc, String pointId, AssetRef ref, String layerId) {
        var profile = doc.path("profile");
        var facility = profile.path("surveyedFacility");
        var facilityId = facility.path("id").asText();
        var facilityModels = new HashMap<String, JsonNode>();
        if (!facilityId.isBlank() && facility.path("model").hasNonNull("version")) {
            facilityModels.put(facilityId, facility.path("model"));
        }
        for (var link : profile.path("facilityPlacementModels")) {
            facilityModels.put(link.path("facilityId").asText(), link.path("model"));
        }
        if (!facilityModels.isEmpty()) {
            var facilityAncestor = pointFacility(identity.projectId(), pointId, facilityModels.keySet());
            var facilityModel = facilityAncestor == null ? null : facilityModels.get(facilityAncestor);
            if (facilityModel != null) {
                if (!matches(facilityModel, ref) || layerId != null && !layerId.equals("facility:" + facilityAncestor))
                    throw invalid("请选择测点所属设施的已登记模型");
                return;
            }
            if (layerId != null && layerId.startsWith("facility:"))
                throw invalid("该测点不属于所选模型的设施");
        }
        for (JsonNode layer : profile.path("modelLayers")) {
            if (matches(layer, ref) && (layerId == null || layer.path("id").asText().equals(layerId))) return;
        }
        throw invalid("所选模型或图层未在该工程修订中登记");
    }

    private String pointFacility(String project, String pointId, Set<String> registeredFacilities) {
        var now = clock.instant().atOffset(ZoneOffset.UTC);
        var ancestors = jdbc.query("""
            WITH RECURSIVE lineage(current_id, depth, path) AS (
              SELECT CAST(? AS text), 0, ARRAY[CAST(? AS text)]
              UNION ALL
              SELECT r.parent_id, l.depth + 1, l.path || r.parent_id
              FROM lineage l
              JOIN object_relation r ON r.project_id = ? AND r.child_id = l.current_id
                AND r.valid_from::timestamptz <= ? AND (r.valid_to IS NULL OR r.valid_to::timestamptz > ?)
              WHERE NOT (r.parent_id = ANY(l.path)) AND l.depth < 16
            )
            SELECT current_id FROM lineage WHERE depth > 0 ORDER BY depth ASC
            """, (rs, idx) -> rs.getString(1), pointId, pointId, project, now, now);
        for (String ancestor : ancestors) {
            if (registeredFacilities.contains(ancestor)) return ancestor;
        }
        return null;
    }

    private void checkMap(SessionIdentity identity, JsonNode doc, PointPlacementSource source, String crs,
                          double x, double y, double elevation) {
        AssetRef ref = source.asset();
        boolean isSceneMap = matches(doc.path("geography").path("scene"), ref);
        boolean isRegionTerrain = matches(doc.path("geography").path("region").path("terrain").path("asset"), ref);
        if ((!isSceneMap && !isRegionTerrain) || !ref.assetId().equals(source.layerId()))
            throw invalid("地图未在当前工程修订中登记（也未登记为区域地形）");
        var map = maps.get(assets.requireAsset(identity, ref.assetId(), ref.version()));
        var bounds = map.path("bounds");
        if (isRegionTerrain && "dem_terrain_grid".equals(map.path("kind").asText())) {
            if (!identity.projectId().equals(map.path("projectId").asText()) || !crs.equals(map.path("crs").asText())
                || !source.verticalDatum().equals(map.path("verticalDatum").asText()) || bounds.size() != 4)
                throw invalid("自有地形的作用域、坐标系或高程基准不符");
            double west = bounds.get(0).asDouble(), south = bounds.get(1).asDouble();
            double east = bounds.get(2).asDouble(), north = bounds.get(3).asDouble();
            if (east <= west || north <= south || x < west || x > east || y < south || y > north)
                throw invalid("布点位于自有地形范围之外");
            int rows = map.path("rows").asInt(), cols = map.path("columns").asInt();
            byte[] raw = java.util.Base64.getDecoder().decode(map.path("heightsCm").asText(""));
            if (rows < 2 || cols < 2 || raw.length != rows * cols * 2) throw invalid("自有地形高程网格无效");
            int row = Math.min(rows - 1, Math.max(0, (int) ((north - y) / (north - south) * rows)));
            int col = Math.min(cols - 1, Math.max(0, (int) ((x - west) / (east - west) * cols)));
            int idx = (row * cols + col) * 2;
            short cm = (short) ((raw[idx] & 0xff) | ((raw[idx + 1] & 0xff) << 8));
            if (cm == Short.MIN_VALUE) throw invalid("该位置地形高程为缺测");
            double expectedEllipsoid = cm * 0.01;
            double expectedNative = expectedEllipsoid - map.path("geoidOffsetM").asDouble(0.0);
            if (Math.abs(expectedEllipsoid - elevation) > 0.05 && Math.abs(expectedNative - elevation) > 0.05)
                throw invalid("该格网的自有地形高程与布点不符");
            return;
        }
        if (!identity.projectId().equals(map.path("projectId").asText()) || !crs.equals(map.path("crs").asText())
            || !source.verticalDatum().equals(map.path("sources").path("verticalDatum").asText()) || bounds.size() != 4)
            throw invalid("地图作用域、坐标系或高程基准不符");
        double west=bounds.get(0).asDouble(), south=bounds.get(1).asDouble(), east=bounds.get(2).asDouble(), north=bounds.get(3).asDouble();
        if (east<=west || north<=south || x<west || x>east || y<south || y>north) throw invalid("布点位于地图范围之外");
        var grid=map.path("grid");
        int rows=grid.path("rows").asInt(), cols=grid.path("cols").asInt();
        if (rows<2 || cols<2 || (long)rows*cols!=grid.path("heights").size()) throw invalid("地图地形格网无效");
        int row=Math.min(rows-1,(int)((north-y)/(north-south)*rows)), col=Math.min(cols-1,(int)((x-west)/(east-west)*cols));
        JsonNode height=grid.path("heights").get(row*cols+col);
        if (!height.isNumber() || Math.abs(height.asDouble()-elevation)>.001) throw invalid("该格网的地形高程与布点不符");
    }

    private static boolean matches(JsonNode entry, AssetRef ref) {
        return ref.assetId().equals(entry.path("assetId").asText()) && ref.version().equals(entry.path("version").asText());
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(422, "MISSING_INPUT", message, List.of("markerCoord"));
    }
}
