package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.FacilityChannelOption;
import com.tongji.is3.poc.generated.model.FacilityZoneBinding;
import com.tongji.is3.poc.generated.model.FacilityZoneBindingChoice;
import com.tongji.is3.poc.generated.model.FacilityZoneBindingState;
import com.tongji.is3.poc.generated.model.SaveFacilityZoneBindings;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
class IotFacilityZoneBindings {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectSetupRegistry setups;

    IotFacilityZoneBindings(JdbcTemplate jdbc, ObjectMapper json, ProjectSetupRegistry setups) {
        this.jdbc = jdbc;
        this.json = json;
        this.setups = setups;
    }

    private record Source(String facility, AssetRef model, AssetRef replay, Set<String> zones, JsonNode legacy) {}
    private record Saved(long revision, List<FacilityZoneBindingChoice> links) {}
    private record ZoneMeta(String objectId, String name, FacilityZoneBinding.BoundarySourceEnum boundarySource) {}

    @Transactional(readOnly = true)
    public FacilityZoneBindingState read(SessionIdentity who) {
        Source source = source(who, setups.effectiveDocument(who.projectId()));
        var saved = stored(who.projectId(), source);
        var choices = choices(who, source);
        var zoneMeta = resolveZoneMetadata(who.projectId(), source);
        var links = saved.revision() == 0 ? legacy(source, choices, zoneMeta) : resolved(saved.links(), choices, zoneMeta);
        return state(who, source, saved.revision(), choices, links);
    }

    @Transactional
    public FacilityZoneBindingState save(SessionIdentity who, SaveFacilityZoneBindings input) {
        IotDefinitions.requireProjectWrite(who);
        if (!who.roles().contains("iot_engineer"))
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "分区关联需要物联接入工程师岗位");
        String project = who.projectId();
        Source source = source(who, setups.lockEffectiveRevision(project).document());
        if (!source.facility().equals(input.facilityId()) || !source.replay().equals(input.source())
            || stored(project, source).revision() != input.expectedRevision()) throw conflict();

        var channelIds = input.links().stream().map(FacilityZoneBindingChoice::channelId).distinct().sorted()
            .map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
        jdbc.queryForList("""
            SELECT channel_id FROM iot_device_channel
            WHERE project_id=? AND channel_id=ANY(?::uuid[])
            ORDER BY channel_id FOR SHARE
            """, UUID.class, project, channelIds);
        var choices = choices(who, source);
        var facilityZones = facilityZoneObjects(project, source.facility());
        var zoneMeta = resolveZoneMetadata(project, source);
        var usedZoneObjects = new HashSet<String>();
        for (var link : input.links()) {
            if (link.zoneObjectId() != null && !link.zoneObjectId().isBlank()) {
                if (!facilityZones.containsKey(link.zoneObjectId()) || !usedZoneObjects.add(link.zoneObjectId())) {
                    throw new PlatformException(422, "INVALID_FACILITY_BINDING", "所选台账分区对象不属于该设施或存在重复");
                }
            }
        }
        var links = resolved(input.links(), choices, zoneMeta, facilityZones);
        var usedZones = new HashSet<String>();
        var usedPoints = new HashSet<String>();
        for (var link : links) {
            if (!source.zones().contains(link.zoneId()) || !usedZones.add(link.zoneId())
                || link.channel() == null || !usedPoints.add(link.channel().pointId()))
                throw new PlatformException(422, "INVALID_FACILITY_BINDING", "请选择设施下已启用的米制通道，分区与测点不得重复");
        }

        long revision = input.expectedRevision() + 1;
        int changed = jdbc.update("""
            INSERT INTO iot_facility_zone_binding_set AS s(project_id,facility_id,asset_id,asset_version,revision,links)
            VALUES (?,?,?,?,?,?::jsonb)
            ON CONFLICT (project_id,facility_id,asset_id,asset_version)
            DO UPDATE SET revision=EXCLUDED.revision,links=EXCLUDED.links
            WHERE s.revision=?
            """, project, source.facility(), source.replay().assetId(), source.replay().version(), revision,
            json.valueToTree(input.links()).toString(), input.expectedRevision());
        if (changed != 1) throw conflict();
        return state(who, source, revision, choices, links);
    }

    private Source source(SessionIdentity who, JsonNode document) {
        var facility = document.path("profile").path("surveyedFacility");
        var replay = setups.requireFacilityReplay(who, facility);
        var zones = new HashSet<String>();
        for (var zone : replay.path("zones")) {
            if (zone.path("ring").isArray() && zone.path("ring").size() >= 3 && zone.path("id").isTextual())
                zones.add(zone.path("id").textValue());
        }
        return new Source(facility.path("id").asText(), asset(facility.path("model")), asset(facility.path("replay")),
            zones, facility.path("replayBindings"));
    }

    private static AssetRef asset(JsonNode node) {
        return new AssetRef(node.path("assetId").asText(), node.path("version").asText());
    }

    private Saved stored(String project, Source source) {
        return jdbc.query("""
            SELECT revision,links FROM iot_facility_zone_binding_set
            WHERE project_id=? AND facility_id=? AND asset_id=? AND asset_version=?
            """, (row, index) -> new Saved(row.getLong("revision"), parse(row.getString("links"))),
            project, source.facility(), source.replay().assetId(), source.replay().version())
            .stream().findFirst().orElse(new Saved(0, List.of()));
    }

    private List<FacilityZoneBindingChoice> parse(String value) {
        try {
            return json.readerForListOf(FacilityZoneBindingChoice.class).readValue(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid persisted facility links", failure);
        }
    }

    private List<FacilityChannelOption> choices(SessionIdentity who, Source source) {
        return jdbc.query("""
            WITH RECURSIVE descendants(object_id, parent_id, path) AS (
              SELECT CAST(? AS text), CAST(NULL AS text), ARRAY[CAST(? AS text)]
              UNION ALL
              SELECT r.child_id, r.parent_id, d.path || r.child_id
              FROM descendants d
              JOIN object_relation r ON r.project_id=? AND r.parent_id=d.object_id AND r.valid_to IS NULL
              WHERE NOT (r.child_id = ANY(d.path))
            )
            SELECT DISTINCT ON (b.point_id, b.device_id, b.channel)
                   b.channel_id, b.point_id, b.device_id, b.channel, d.parent_id
            FROM channel_binding b
            JOIN iot_device_channel c ON (c.project_id,c.channel_id)=(b.project_id,b.channel_id)
            JOIN descendants d ON d.object_id=b.point_id AND d.parent_id IS NOT NULL
            JOIN config_version t ON (t.project_id,t.config_id,t.version)=(b.project_id,b.template_id,b.template_ver)
            WHERE b.project_id=? AND b.valid_to IS NULL AND c.retired_at IS NULL
                AND t.config_json::jsonb->>'targetUnit'='m'
            ORDER BY b.point_id,b.device_id,b.channel
            """, (row, index) -> new FacilityChannelOption(row.getObject(1, UUID.class), row.getString(2),
            row.getString(3), row.getString(4), row.getString(5)),
            source.facility(), source.facility(), who.projectId(), who.projectId())
            .stream().filter(option -> who.allObjects() || who.objectIds().contains(option.pointId())).toList();
    }

    private Map<String, ZoneMeta> facilityZoneObjects(String project, String facilityId) {
        var result = new HashMap<String, ZoneMeta>();
        jdbc.query("""
            WITH RECURSIVE descendants(object_id, path) AS (
              SELECT CAST(? AS text), ARRAY[CAST(? AS text)]
              UNION ALL
              SELECT r.child_id, d.path || r.child_id
              FROM descendants d
              JOIN object_relation r ON r.project_id=? AND r.parent_id=d.object_id AND r.valid_to IS NULL
              WHERE NOT (r.child_id = ANY(d.path))
            )
            SELECT f.object_id, f.label, p.boundary_source
            FROM facility f
            JOIN descendants d ON d.object_id = f.object_id
            LEFT JOIN facility_zone_profile p ON p.project_id = f.project_id AND p.object_id = f.object_id
            WHERE f.project_id=? AND f.kind='zone'
            """, rs -> {
            String bs = rs.getString(3);
            result.put(rs.getString(1), new ZoneMeta(rs.getString(1), rs.getString(2),
                bs == null ? null : FacilityZoneBinding.BoundarySourceEnum.fromValue(bs)));
        }, facilityId, facilityId, project, project);
        return result;
    }

    private Map<String, ZoneMeta> resolveZoneMetadata(String project, Source source) {
        var byObject = facilityZoneObjects(project, source.facility());
        var bySourceZone = new HashMap<String, ZoneMeta>();
        // 1. Prefer published mapping in facility_zone_result_mapping
        String mappedJson = jdbc.query("""
            SELECT mappings_json::text FROM facility_zone_result_mapping
            WHERE project_id=? AND facility_id=? AND asset_id=? AND asset_version=?
            """, (rs, idx) -> rs.getString(1), project, source.facility(),
            source.replay().assetId(), source.replay().version()).stream().findFirst().orElse(null);
        if (mappedJson != null) {
            try {
                for (var node : json.readTree(mappedJson)) {
                    String srcZone = node.path("sourceZoneId").asText();
                    String objId = node.path("zoneObjectId").asText();
                    ZoneMeta meta = byObject.get(objId);
                    if (meta != null) bySourceZone.put(srcZone, meta);
                }
            } catch (JsonProcessingException ignored) {}
        }
        // 2. Fallback to facility_zone_profile matching the replay asset and source_feature_id
        jdbc.query("""
            SELECT p.source_feature_id, p.object_id
            FROM facility_zone_profile p
            WHERE p.project_id=? AND p.source_asset_id=? AND p.source_asset_version=? AND p.source_feature_id IS NOT NULL
            """, rs -> {
            String srcZone = rs.getString(1);
            ZoneMeta meta = byObject.get(rs.getString(2));
            if (meta != null) bySourceZone.putIfAbsent(srcZone, meta);
        }, project, source.replay().assetId(), source.replay().version());
        return bySourceZone;
    }

    private static List<FacilityZoneBinding> resolved(List<FacilityZoneBindingChoice> links, List<FacilityChannelOption> choices,
                                                      Map<String, ZoneMeta> zoneMeta) {
        return resolved(links, choices, zoneMeta, Map.of());
    }

    private static List<FacilityZoneBinding> resolved(List<FacilityZoneBindingChoice> links, List<FacilityChannelOption> choices,
                                                      Map<String, ZoneMeta> zoneMeta, Map<String, ZoneMeta> byObject) {
        return links.stream().map(link -> {
            var ch = choices.stream()
                .filter(row -> row.channelId().equals(link.channelId()) && row.pointId().equals(link.pointId()))
                .findFirst().orElse(null);
            ZoneMeta meta = link.zoneObjectId() != null && byObject.containsKey(link.zoneObjectId())
                ? byObject.get(link.zoneObjectId())
                : zoneMeta.get(link.zoneId());
            return new FacilityZoneBinding(link.zoneId(), ch,
                meta != null ? meta.objectId() : link.zoneObjectId(),
                meta != null ? meta.name() : null,
                meta != null ? meta.boundarySource() : null);
        }).toList();
    }

    // The existing published links are the initial values until the first save from the binding page.
    private static List<FacilityZoneBinding> legacy(Source source, List<FacilityChannelOption> choices,
                                                    Map<String, ZoneMeta> zoneMeta) {
        var links = new ArrayList<FacilityZoneBinding>();
        for (var row : source.legacy()) {
            String zone = row.path("zoneId").asText();
            if (!source.zones().contains(zone)) continue;
            var channel = choices.stream().filter(ch -> ch.pointId().equals(row.path("pointId").asText())
                && ch.deviceId().equals(row.path("deviceId").asText()) && ch.wireChannel().equals(row.path("channelCode").asText()))
                .findFirst().orElse(null);
            ZoneMeta meta = zoneMeta.get(zone);
            links.add(new FacilityZoneBinding(zone, channel,
                meta != null ? meta.objectId() : null,
                meta != null ? meta.name() : null,
                meta != null ? meta.boundarySource() : null));
        }
        return links;
    }

    private static FacilityZoneBindingState state(SessionIdentity who, Source source, long revision,
                                                  List<FacilityChannelOption> choices, List<FacilityZoneBinding> links) {
        return new FacilityZoneBindingState(source.facility(), source.model(), source.replay(), revision,
            who.allObjects() && who.roles().contains("iot_engineer"), choices, links);
    }

    private static PlatformException conflict() {
        return new PlatformException(409, "FACILITY_BINDING_CONFLICT", "设施来源或分区关联已更新，请刷新后重试");
    }
}
