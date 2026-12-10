package com.tongji.is3.poc.scene;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.FacilityZoneMappingEntry;
import com.tongji.is3.poc.generated.model.FacilityZoneMappingResolved;
import com.tongji.is3.poc.generated.model.FacilityZoneMappingState;
import com.tongji.is3.poc.generated.model.FacilityZoneProfile;
import com.tongji.is3.poc.generated.model.PublishFacilityZoneMappingsRequest;
import com.tongji.is3.poc.registry.FacilityZoneService;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class FacilityZoneMappingService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectSetupRegistry setups;
    private final FacilityZoneService zoneService;
    private final Clock clock;
    private final AuditEventStore audit;

    public FacilityZoneMappingService(JdbcTemplate jdbc, ObjectMapper json, ProjectSetupRegistry setups,
                                      FacilityZoneService zoneService, Clock clock, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.setups = setups;
        this.zoneService = zoneService;
        this.clock = clock;
        this.audit = audit;
    }

    private record SourceZone(String id, String zh, String en) {}
    private record ReplaySource(String facilityId, AssetRef model, AssetRef replay, String sourceKind, String unit,
                                List<SourceZone> zones, JsonNode legacyBindings) {}
    private record PersistedMapping(long revision, List<FacilityZoneMappingEntry> entries,
                                    String migrationBasis, String publishedBy, OffsetDateTime publishedAt) {}
    private record ChannelLink(String pointId, String deviceId, String wireChannel) {}

    @Transactional(readOnly = true)
    public FacilityZoneMappingState read(SessionIdentity identity) {
        String project = identity.projectId();
        var source = loadSource(identity, setups.effectiveDocument(project));
        var persisted = loadPersisted(project, source);
        var availableZones = zoneService.listZones(identity, source.facilityId());
        var channelLinks = loadZoneChannelLinks(project, source);
        return buildState(identity, source, persisted, availableZones, channelLinks);
    }

    @Transactional
    public FacilityZoneMappingState publish(SessionIdentity identity, PublishFacilityZoneMappingsRequest body) {
        if (!identity.allObjects() || !identity.roles().contains("project_admin")) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "发布设施模拟成果分区映射需要具备工程范围的工程与数据管理员岗位");
        }
        String project = identity.projectId();
        var source = loadSource(identity, setups.lockEffectiveRevision(project).document());
        if (!source.facilityId().equals(body.facilityId()) || !source.replay().equals(body.source())) {
            throw conflict();
        }
        var current = loadPersisted(project, source);
        if (current.revision() != body.expectedRevision()) {
            throw conflict();
        }
        var availableZones = zoneService.listZones(identity, source.facilityId());
        var validZoneIds = new HashSet<String>();
        for (var zone : availableZones) {
            validZoneIds.add(zone.objectId());
        }
        var validSourceZoneIds = new HashSet<String>();
        for (var sz : source.zones()) {
            validSourceZoneIds.add(sz.id());
        }
        var usedSourceZones = new HashSet<String>();
        var usedTargetObjects = new HashSet<String>();
        for (var entry : body.mappings()) {
            if (!validSourceZoneIds.contains(entry.sourceZoneId()) || !usedSourceZones.add(entry.sourceZoneId())) {
                throw new PlatformException(422, "INVALID_ZONE_MAPPING", "源分区编号无效或重复：" + entry.sourceZoneId());
            }
            if (!validZoneIds.contains(entry.zoneObjectId()) || !usedTargetObjects.add(entry.zoneObjectId())) {
                throw new PlatformException(422, "INVALID_ZONE_MAPPING", "目标台账分区对象不属于该设施或重复：" + entry.zoneObjectId());
            }
        }
        long nextRevision = body.expectedRevision() + 1;
        String serialized = serializeMappings(body.mappings());
        String basis = body.migrationBasis() == null || body.migrationBasis().isBlank()
            ? null : body.migrationBasis().strip();
        OffsetDateTime now = clock.instant().atOffset(ZoneOffset.UTC);
        int changed = jdbc.update("""
            INSERT INTO facility_zone_result_mapping AS m(
                project_id, facility_id, asset_id, asset_version, source_kind, unit,
                revision, mappings_json, migration_basis, published_by, published_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
            ON CONFLICT (project_id, facility_id, asset_id, asset_version)
            DO UPDATE SET source_kind = EXCLUDED.source_kind,
                          unit = EXCLUDED.unit,
                          revision = EXCLUDED.revision,
                          mappings_json = EXCLUDED.mappings_json,
                          migration_basis = EXCLUDED.migration_basis,
                          published_by = EXCLUDED.published_by,
                          published_at = EXCLUDED.published_at
            WHERE m.revision = ?
            """, project, source.facilityId(), source.replay().assetId(), source.replay().version(),
            source.sourceKind(), source.unit(), nextRevision, serialized, basis,
            identity.principal(), now, body.expectedRevision());
        if (changed != 1) {
            throw conflict();
        }
        var auditNode = json.createObjectNode()
            .put("facilityId", source.facilityId())
            .put("assetId", source.replay().assetId())
            .put("assetVersion", source.replay().version())
            .put("revision", nextRevision);
        if (basis != null) {
            auditNode.put("migrationBasis", basis);
        }
        auditNode.set("mappings", json.valueToTree(body.mappings()));
        audit.append(project, source.facilityId(), identity.principal(), "facilityZoneMappingPublished", auditNode);

        var updated = new PersistedMapping(nextRevision, body.mappings(), basis, identity.principal(), now);
        var channelLinks = loadZoneChannelLinks(project, source);
        return buildState(identity, source, updated, availableZones, channelLinks);
    }

    private ReplaySource loadSource(SessionIdentity identity, JsonNode document) {
        var facility = document.path("profile").path("surveyedFacility");
        var replay = setups.requireFacilityReplay(identity, facility);
        var zones = new ArrayList<SourceZone>();
        for (var zone : replay.path("zones")) {
            if (zone.path("ring").isArray() && zone.path("ring").size() >= 3 && zone.path("id").isTextual()) {
                zones.add(new SourceZone(zone.path("id").asText(), zone.path("zh").asText(zone.path("id").asText()),
                    zone.path("en").asText(zone.path("id").asText())));
            }
        }
        return new ReplaySource(
            facility.path("id").asText(),
            new AssetRef(facility.path("model").path("assetId").asText(), facility.path("model").path("version").asText()),
            new AssetRef(facility.path("replay").path("assetId").asText(), facility.path("replay").path("version").asText()),
            replay.path("kind").asText("scenario-simulation"),
            replay.path("unit").asText("m"),
            zones,
            facility.path("replayBindings")
        );
    }

    private PersistedMapping loadPersisted(String project, ReplaySource source) {
        return jdbc.query("""
            SELECT revision, mappings_json::text, migration_basis, published_by, published_at
            FROM facility_zone_result_mapping
            WHERE project_id = ? AND facility_id = ? AND asset_id = ? AND asset_version = ?
            """, (rs, idx) -> new PersistedMapping(
            rs.getLong(1),
            parseMappings(rs.getString(2)),
            rs.getString(3),
            rs.getString(4),
            rs.getObject(5, OffsetDateTime.class)
        ), project, source.facilityId(), source.replay().assetId(), source.replay().version())
            .stream().findFirst().orElse(new PersistedMapping(0L, List.of(), null, null, null));
    }

    private Map<String, ChannelLink> loadZoneChannelLinks(String project, ReplaySource source) {
        var result = new HashMap<String, ChannelLink>();
        var activeByChannel = new HashMap<String, ChannelLink>();
        jdbc.query("""
            WITH RECURSIVE descendants(object_id, path) AS (
              SELECT CAST(? AS text), ARRAY[CAST(? AS text)]
              UNION ALL
              SELECT r.child_id, d.path || r.child_id
              FROM descendants d
              JOIN object_relation r ON r.project_id = ? AND r.parent_id = d.object_id AND r.valid_to IS NULL
              WHERE NOT (r.child_id = ANY(d.path))
            )
            SELECT b.channel_id::text, b.point_id, b.device_id, b.channel
            FROM channel_binding b
            JOIN iot_device_channel c ON (c.project_id, c.channel_id) = (b.project_id, b.channel_id)
            JOIN descendants d ON d.object_id = b.point_id
            WHERE b.project_id = ? AND b.valid_to IS NULL AND c.retired_at IS NULL
            """, rs -> {
            activeByChannel.put(rs.getString(1), new ChannelLink(rs.getString(2), rs.getString(3), rs.getString(4)));
        }, source.facilityId(), source.facilityId(), project, project);

        String savedLinksJson = jdbc.query("""
            SELECT links::text FROM iot_facility_zone_binding_set
            WHERE project_id = ? AND facility_id = ? AND asset_id = ? AND asset_version = ?
            """, (rs, idx) -> rs.getString(1), project, source.facilityId(), source.replay().assetId(), source.replay().version())
            .stream().findFirst().orElse(null);

        if (savedLinksJson != null) {
            try {
                for (var item : json.readTree(savedLinksJson)) {
                    String zId = item.path("zoneId").asText();
                    String chId = item.path("channelId").asText();
                    ChannelLink resolved = activeByChannel.get(chId);
                    if (resolved != null) {
                        result.put(zId, resolved);
                    }
                }
                return result;
            } catch (JsonProcessingException ignored) {
                // fallback to legacy
            }
        }
        for (var legacy : source.legacyBindings()) {
            String zId = legacy.path("zoneId").asText();
            String pointId = legacy.path("pointId").asText();
            String deviceId = legacy.path("deviceId").asText();
            String wire = legacy.path("channelCode").asText();
            activeByChannel.values().stream()
                .filter(ch -> ch.pointId().equals(pointId) && ch.deviceId().equals(deviceId) && ch.wireChannel().equals(wire))
                .findFirst().ifPresent(ch -> result.put(zId, ch));
        }
        return result;
    }

    private FacilityZoneMappingState buildState(SessionIdentity identity, ReplaySource source, PersistedMapping persisted,
                                                List<FacilityZoneProfile> availableZones, Map<String, ChannelLink> channelLinks) {
        var zoneById = new HashMap<String, FacilityZoneProfile>();
        var suggestedByFeature = new HashMap<String, FacilityZoneProfile>();
        for (var zone : availableZones) {
            zoneById.put(zone.objectId(), zone);
            if (zone.sourceAsset() != null && zone.sourceAsset().equals(source.replay())
                && zone.sourceFeatureId() != null && !zone.sourceFeatureId().isBlank()) {
                suggestedByFeature.putIfAbsent(zone.sourceFeatureId(), zone);
            }
        }
        var mappedBySource = new LinkedHashMap<String, String>();
        for (var entry : persisted.entries()) {
            mappedBySource.put(entry.sourceZoneId(), entry.zoneObjectId());
        }
        var resolvedList = new ArrayList<FacilityZoneMappingResolved>();
        for (var sz : source.zones()) {
            String targetId = persisted.revision() > 0
                ? mappedBySource.get(sz.id())
                : (suggestedByFeature.containsKey(sz.id()) ? suggestedByFeature.get(sz.id()).objectId() : null);
            FacilityZoneProfile profile = targetId == null ? null : zoneById.get(targetId);
            ChannelLink link = channelLinks.get(sz.id());
            FacilityZoneMappingResolved.BoundarySourceEnum bs = profile != null && profile.boundarySource() != null
                ? FacilityZoneMappingResolved.BoundarySourceEnum.fromValue(profile.boundarySource().getValue()) : null;
            resolvedList.add(new FacilityZoneMappingResolved(
                sz.id(),
                sz.zh(),
                sz.en(),
                profile != null ? profile.objectId() : targetId,
                profile != null ? profile.name() : null,
                bs,
                link != null ? link.pointId() : null,
                link != null ? link.deviceId() : null,
                link != null ? link.wireChannel() : null
            ));
        }
        return new FacilityZoneMappingState(
            source.facilityId(),
            source.model(),
            source.replay(),
            source.sourceKind(),
            source.unit(),
            persisted.revision(),
            identity.allObjects() && identity.roles().contains("project_admin"),
            persisted.migrationBasis(),
            persisted.publishedBy(),
            persisted.publishedAt(),
            availableZones,
            resolvedList
        );
    }

    private List<FacilityZoneMappingEntry> parseMappings(String raw) {
        try {
            return json.readerForListOf(FacilityZoneMappingEntry.class).readValue(raw);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid persisted facility zone mapping JSON", error);
        }
    }

    private String serializeMappings(List<FacilityZoneMappingEntry> entries) {
        try {
            return json.writeValueAsString(entries);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot serialize facility zone mappings", error);
        }
    }

    private static PlatformException conflict() {
        return new PlatformException(409, "ZONE_MAPPING_CONFLICT", "设施模拟来源或分区映射修订已更新，请刷新后重试");
    }
}
