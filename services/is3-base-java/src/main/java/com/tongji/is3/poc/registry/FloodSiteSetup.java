package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.FloodFacilitySources;
import com.tongji.is3.poc.generated.model.FloodSceneSources;
import com.tongji.is3.poc.generated.model.FloodSceneSourcesCheck;
import com.tongji.is3.poc.generated.model.FloodSurveySources;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.List;

@Component
final class FloodSiteSetup {
    private static final String DEM_CREDIT = "Copernicus DEM GLO-30 (ESA / AWS Open Data)";
    private static final String IMAGERY_CREDIT = "Contains modified Copernicus Sentinel data (ESA CDSE)";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter assets;

    FloodSiteSetup(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter assets) {
        this.jdbc = jdbc;
        this.json = json;
        this.assets = assets;
    }

    record Online(AssetRef terrain, AssetRef image, JsonNode bounds, String datum) {}
    record Survey(FloodSurveySources inputs, JsonNode grid) {}
    record Facility(FloodFacilitySources inputs, String name, FacilityReplayTable.Replay replay) {}
    record Prepared(Online online, Survey survey, Facility facility) {
        FloodSceneSourcesCheck report() {
            return new FloodSceneSourcesCheck(online != null,
                survey == null ? null : survey.grid().path("columns").asInt(),
                survey == null ? null : survey.grid().path("rows").asInt(),
                survey == null ? null : survey.inputs().buildingCount(),
                facility == null ? null : facility.replay().zoneCount(),
                facility == null ? null : facility.replay().frameCount());
        }
    }

    Prepared prepare(SessionIdentity identity, FloodSceneSources sources) {
        if (sources == null) return null;
        var online = prepareOnline(identity, sources.onlineTerrain(), sources.onlineImagery());
        var survey = prepareSurvey(identity, sources.survey());
        var facility = prepareFacility(identity, sources.facility(), survey);
        return new Prepared(online, survey, facility);
    }

    private Online prepareOnline(SessionIdentity identity, AssetRef terrain, AssetRef image) {
        if (terrain == null && image == null) return null;
        if (terrain == null || image == null)
            throw invalid("请选择同一范围已成功拉取的在线地形和在线影像", "site.onlineTerrain");
        var grid = terrainGrid(identity, terrain, "site.onlineTerrain");
        var range = grid.path("ellipsoidRangeM");
        if (range.size() != 2 || !range.get(0).isNumber() || !range.get(1).isNumber()
            || range.get(0).asDouble() < -327.67 || range.get(1).asDouble() > 327.67
            || range.get(0).asDouble() > range.get(1).asDouble())
            throw invalid("在线地形超出可用范围，请重新获取完整地形", "site.onlineTerrain");
        requireMedia(identity, image, "site.onlineImagery", "image/png");
        JsonNode terrainExtent = jobExtent(identity, terrain, "dem", "site.onlineTerrain");
        JsonNode imageExtent = jobExtent(identity, image, "sentinel2", "site.onlineImagery");
        for (int i = 0; i < 4; i++) {
            if (Math.abs(terrainExtent.get(i).asDouble() - imageExtent.get(i).asDouble()) > 1e-8)
                throw invalid("在线地形和影像的拉取范围不一致", "site.onlineImagery");
        }
        return new Online(terrain, image, imageExtent, grid.path("verticalDatum").asText());
    }

    private JsonNode jobExtent(SessionIdentity identity, AssetRef asset, String type, String field) {
        String bounds = jdbc.query("""
            SELECT bbox_json::text FROM online_gis_job
            WHERE project_id=? AND layer_kind=? AND state='succeeded' AND output_asset_id=? AND output_asset_version=?
            ORDER BY completed_at DESC NULLS LAST LIMIT 1
            """, (row, index) -> row.getString(1), identity.projectId(), type, asset.assetId(), asset.version())
            .stream().findFirst().orElse(null);
        try {
            JsonNode value = bounds == null ? null : json.readTree(bounds);
            if (value != null && SetupValidation.geographicBounds(value)) return value;
        } catch (IOException failure) {
            throw new IllegalStateException("在线资料范围无法读取", failure);
        }
        throw invalid("请选择从当前工程在线拉取的资料版本", field);
    }

    private Survey prepareSurvey(SessionIdentity identity, FloodSurveySources input) {
        if (input == null) return null;
        var grid = surveyDatum(terrainGrid(identity, input.terrain(), "site.survey.terrain"));
        requireMedia(identity, input.image(), "site.survey.image", "image/webp", "image/png", "image/jpeg");
        requireMedia(identity, input.buildings(), "site.survey.buildings", "model/gltf-binary");
        return new Survey(input, grid);
    }

    private JsonNode surveyDatum(JsonNode processed) {
        var offset = processed.path("geoidOffsetM");
        var convertedRange = processed.path("ellipsoidRangeM");
        if (!processed.path("sourceAsset").isObject() || !offset.isNumber() || !convertedRange.isArray()
            || convertedRange.size() != 2 || convertedRange.get(0).asDouble() < -327.67
            || convertedRange.get(1).asDouble() > 327.67) {
            throw invalid("请选择可还原到源高程基准的测绘地形处理成果", "site.survey.terrain");
        }
        var nativeGrid = ((ObjectNode) processed).deepCopy();
        var samples = heights(processed);
        double correction = offset.doubleValue() * 100;
        for (int index = 0; index < samples.limit(); index += 2) {
            short converted = samples.getShort(index);
            if (converted == Short.MIN_VALUE) continue;
            long nativeCm = Math.round(converted - correction);
            if (nativeCm <= Short.MIN_VALUE || nativeCm > Short.MAX_VALUE)
                throw invalid("源测绘高程超出三维格网可显示范围", "site.survey.terrain");
            samples.putShort(index, (short) nativeCm);
        }
        nativeGrid.put("heightsCm", Base64.getEncoder().encodeToString(samples.array()));
        return nativeGrid;
    }

    private Facility prepareFacility(SessionIdentity identity, FloodFacilitySources input, Survey survey) {
        if (input == null) return null;
        if (survey == null)
            throw invalid("设施锚点需要本地测绘地形", "site.facility");
        var bounds = survey.grid().path("bounds");
        double longitude = input.longitude().doubleValue(), latitude = input.latitude().doubleValue();
        if (longitude <= bounds.get(0).asDouble() || longitude >= bounds.get(2).asDouble()
            || latitude <= bounds.get(1).asDouble() || latitude >= bounds.get(3).asDouble())
            throw invalid("设施锚点须位于测绘地形范围内", "site.facility.longitude");
        requireMedia(identity, input.model(), "site.facility.model", "model/gltf-binary");
        String name = jdbc.query("""
            SELECT label FROM facility
            WHERE project_id=? AND object_id=? AND kind='facility' AND archived_at IS NULL
            """, (row, index) -> row.getString(1), identity.projectId(), input.facilityId()).stream()
            .findFirst().orElseThrow(() -> invalid("请选择已登记的工程设施", "site.facility.facilityId"));
        return new Facility(input, name, FacilityReplayTable.prepare(json, input, survey.grid().path("verticalDatum").asText()));
    }

    void apply(SessionIdentity identity, ObjectNode doc, Prepared sources, String version,
               BigDecimal originLon, BigDecimal originLat, String crs) {
        if (sources == null) return;
        var geography = doc.withObjectProperty("geography");
        geography.remove(List.of("scene", "image", "globe", "region", "attribution", "sources"));
        doc.withObjectProperty("profile").remove("surveyedFacility");
        var online = sources.online();
        var survey = sources.survey();
        if (online == null && survey == null) {
            if (!geography.has("extent")) doc.remove("geography");
            return;
        }
        var refs = geography.putArray("sources");
        if (online != null) {
            var region = geography.putObject("region");
            var image = region.putArray("imagery").addObject().put("minimumLevel", 8).put("credit", IMAGERY_CREDIT);
            image.set("asset", json.valueToTree(online.image()));
            image.set("bounds", online.bounds());
            refs.add(json.valueToTree(online.terrain()));
            // HKPD 等本地测绘基准与区域在线 DEM 分开使用。
            if (survey == null) {
                region.putObject("terrain").put("verticalDatum", online.datum()).put("credit", DEM_CREDIT)
                    .set("asset", json.valueToTree(online.terrain()));
            }
        }
        if (survey == null) return;
        var entry = survey.inputs();
        var globe = ((ObjectNode) survey.grid()).deepCopy();
        globe.set("imagery", json.valueToTree(entry.image()));
        globe.putObject("buildings").put("assetId", entry.buildings().assetId()).put("version", entry.buildings().version())
            .put("count", entry.buildingCount()).putArray("origin").add(originLon).add(originLat).add(entry.modelOriginHeightM());
        geography.set("globe", save(identity, "FLOOD-SURVEY", version, globe));
        geography.set("scene", save(identity, "FLOOD-MAP", version, planarScene(identity.projectId(), survey, originLon, originLat, crs)));
        geography.set("image", json.valueToTree(entry.image()));
        refs.add(json.valueToTree(entry.terrain())).add(survey.grid().path("sourceAsset"));
        geography.putObject("attribution").put("labelZh", entry.credit()).put("labelEn", entry.credit());

        var facility = sources.facility();
        if (facility == null) return;
        var input = facility.inputs();
        var profile = doc.withObjectProperty("profile").putObject("surveyedFacility")
            .put("id", input.facilityId()).put("buttonZh", input.facilityId() + " · " + facility.name())
            .put("buttonEn", input.facilityId() + " · " + input.nameEn()).put("nameZh", facility.name())
            .put("nameEn", input.nameEn()).put("sourceZh", entry.credit()).put("sourceEn", entry.credit());
        profile.set("model", json.valueToTree(input.model()));
        profile.set("replay", save(identity, "FLOOD-FACILITY-REPLAY", version, facility.replay().document()));
        profile.putObject("anchor").put("longitude", input.longitude()).put("latitude", input.latitude())
            .put("heightM", input.heightM()).put("verticalDatum", survey.grid().path("verticalDatum").asText());
    }

    private ObjectNode planarScene(String projectId, Survey survey, BigDecimal lon, BigDecimal lat, String crs) {
        var grid = survey.grid();
        var bounds = localBounds(grid.path("bounds"), lon.doubleValue(), lat.doubleValue());
        var scene = json.createObjectNode().put("projectId", projectId).put("crs", crs)
            .put("widthM", bounds[2] - bounds[0]).put("heightM", bounds[3] - bounds[1]);
        scene.set("bounds", json.valueToTree(bounds));
        scene.putArray("origin").add(0).add(0);
        scene.putArray("originLonLat").add(lon).add(lat);
        scene.putArray("footprints");
        var planar = scene.putObject("grid").put("cols", grid.path("columns").asInt()).put("rows", grid.path("rows").asInt());
        planar.set("nativeRangeM", grid.path("nativeRangeM"));
        var heights = planar.putArray("heights");
        var buffer = heights(grid);
        while (buffer.hasRemaining()) {
            short sample = buffer.getShort();
            if (sample == Short.MIN_VALUE) heights.addNull();
            else heights.add(sample / 100.0);
        }
        scene.putObject("sources").put("image", survey.inputs().credit()).put("elevation", survey.inputs().credit())
            .put("footprints", survey.inputs().credit()).put("verticalDatum", grid.path("verticalDatum").asText());
        return scene;
    }

    static double[] localBounds(JsonNode bounds, double longitude, double latitude) {
        // 以工程中心处的 WGS84 椭球曲率将局部场景的经纬南北边转换为东、北方向米数。
        double sinLatitude = Math.sin(Math.toRadians(latitude));
        double secondPower = .00669437999014;
        double latitudeTerm = Math.sqrt(1 - secondPower * sinLatitude * sinLatitude);
        double primeVerticalRadius = 6378137 / latitudeTerm;
        double eastPerDegree = Math.toRadians(1) * primeVerticalRadius * Math.cos(Math.toRadians(latitude));
        double northPerDegree = Math.toRadians(1) * primeVerticalRadius * (1 - secondPower) / (latitudeTerm * latitudeTerm);
        return new double[]{
            (bounds.get(0).asDouble() - longitude) * eastPerDegree,
            (bounds.get(1).asDouble() - latitude) * northPerDegree,
            (bounds.get(2).asDouble() - longitude) * eastPerDegree,
            (bounds.get(3).asDouble() - latitude) * northPerDegree
        };
    }

    private JsonNode terrainGrid(SessionIdentity identity, AssetRef ref, String field) {
        var asset = requireMedia(identity, ref, field, "application/json");
        if (asset.bytes() > 2500000) throw invalid("地形格网超过读取上限", field);
        try (var verified = assets.verify(asset)) {
            var doc = json.readTree(verified.path().toFile());
            int columns = doc.path("columns").asInt(), rows = doc.path("rows").asInt();
            if (!identity.projectId().equals(doc.path("projectId").asText()) || !"EPSG:4326".equals(doc.path("crs").asText())
                || doc.path("verticalDatum").asText().isBlank() || !SetupValidation.geographicBounds(doc.path("bounds"))
                || columns < 2 || rows < 2 || columns > 512 || rows > 512 || heights(doc).remaining() != 2 * columns * rows)
                throw invalid("所选地形的范围、高程基准或工程归属无效", field);
            return doc;
        } catch (IOException | IllegalArgumentException failure) {
            throw invalid("无法读取所选地形的 WGS84 格网", field);
        }
    }

    private static ByteBuffer heights(JsonNode grid) {
        return ByteBuffer.wrap(Base64.getDecoder().decode(grid.path("heightsCm").asText())).order(ByteOrder.LITTLE_ENDIAN);
    }

    private DataServiceAdapter.Asset requireMedia(SessionIdentity identity, AssetRef ref, String field, String... types) {
        var asset = assets.requireAsset(identity, ref.assetId(), ref.version());
        if (!List.of(types).contains(asset.mediaType()))
            throw invalid("所选文件的格式与配置项不符", field);
        return asset;
    }

    private JsonNode save(SessionIdentity identity, String id, String version, JsonNode doc) {
        try {
            assets.uploadBytes(identity, id, version, json.writeValueAsBytes(doc), "application/json", "project", id + ".json");
            return json.valueToTree(new AssetRef(id, version));
        } catch (IOException failure) {
            throw new IllegalStateException("无法生成工程空间资料", failure);
        }
    }

    private static PlatformException invalid(String message, String field) {
        return new PlatformException(422, "INVALID_FLOOD_SCENE_SOURCE", message, List.of(field));
    }
}
