package com.tongji.is3.poc.offline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.analysis.RunOrchestrator;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.FileMeta;
import com.tongji.is3.poc.generated.model.ModelPackage;
import com.tongji.is3.poc.generated.model.PrepareOfflineRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

@Service
public class OfflinePackageService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter assets;
    private final RunOrchestrator runs;

    public OfflinePackageService(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter assets, RunOrchestrator runs) {
        this.jdbc = jdbc;
        this.json = json;
        this.assets = assets;
        this.runs = runs;
    }

    @Transactional
    public ModelPackage prepare(SessionIdentity session, PrepareOfflineRequest input, Instant now) {
        String project = session.projectId();
        requireScope(session, input.scope());
        if (!input.validUntil().toInstant().isAfter(now)) {
            throw expired();
        }
        requireDistinct(input.scope(), "可携出对象");
        requireDistinct(input.allowedServices(), "可携出服务版本");
        requireDistinct(input.assetRefs(), "可携出资产版本");
        if (input.originNode().isBlank()) {
            throw invalid("请指定来源车载节点");
        }
        for (String object : input.scope()) {
            boolean exists = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM facility WHERE project_id=? AND object_id=?)
                """, Boolean.class, project, object));
            if (!exists) {
                throw invalid("找不到离线包中的对象");
            }
        }
        for (String key : input.allowedServices()) {
            registerService(project, key);
        }
        List<FileMeta> files = input.assetRefs().stream().map(ref -> {
            var asset = assets.requireAsset(session, ref.assetId(), ref.version());
            if (asset.bytes() > Integer.MAX_VALUE) {
                throw invalid("离线包资产超出清单支持的大小");
            }
            try (var verified = assets.verify(asset)) {
                if (!java.nio.file.Files.isRegularFile(verified.path())) {
                    throw invalid("离线材料未通过校验");
                }
            }
            return new FileMeta(asset.id(), asset.version(), (int) asset.bytes(), asset.sha256(), asset.mediaType());
        }).toList();
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", result -> null, "is3:offline-package:" + project);
        Long next = jdbc.queryForObject("SELECT count(*) + 1 FROM offline_package WHERE project_id=?", Long.class, project);
        String packageId = String.format(Locale.ROOT, "OFF-%02d", next);
        var prepared = new ModelPackage(packageId, input.originNode(), input.validUntil(), files, input.allowedServices(), input.scope());
        jdbc.update("""
            INSERT INTO offline_package (project_id,package_id,origin_node,issued_by,valid_until,package_json)
            VALUES (?,?,?,?,?,?)
            """, project, packageId, input.originNode(), session.principal(), input.validUntil(), encode(prepared));
        return prepared;
    }

    ModelPackage permit(SessionIdentity session, String origin, String objectId, String service, Instant now) {
        session.requireObject(session.projectId(), objectId);
        List<ModelPackage> matching = jdbc.query("""
            SELECT package_json FROM offline_package WHERE project_id=? AND origin_node=?
            ORDER BY valid_until DESC,package_id DESC
            """, (result, index) -> decode(result.getString(1)), session.projectId(), origin).stream()
            .filter(item -> item.scope().contains(objectId) && item.allowedServices().contains(service)).toList();
        if (matching.isEmpty()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "车载节点没有获准回传该对象和服务版本");
        }
        return matching.stream().filter(item -> item.validUntil().toInstant().isAfter(now)).findFirst().orElseThrow(OfflinePackageService::expired);
    }

    ModelPackage frozenPermit(SessionIdentity session, String packageId, String origin, String objectId, String service, Instant now) {
        session.requireObject(session.projectId(), objectId);
        var permit = jdbc.query("SELECT package_json FROM offline_package WHERE project_id=? AND package_id=? AND origin_node=?",
            (result, index) -> decode(result.getString(1)), session.projectId(), packageId, origin).stream().findFirst()
            .filter(item -> item.scope().contains(objectId) && item.allowedServices().contains(service))
            .orElseThrow(() -> new PlatformException(403, "FORBIDDEN_SCOPE", "未找到签发此批次的离线许可"));
        if (!permit.validUntil().toInstant().isAfter(now)) {
            throw expired();
        }
        return permit;
    }

    void requireScope(SessionIdentity session, List<String> scope) {
        scope.forEach(object -> session.requireObject(session.projectId(), object));
        if (!session.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "签发离线资产需要项目级访问许可");
        }
    }

    private void registerService(String project, String key) {
        var known = runs.listServices(project).stream().filter(service -> key.equals(service.serviceId() + "@" + service.serviceVersion()))
            .findFirst().orElseThrow(() -> invalid("离线包中的服务版本没有登记"));
        jdbc.update("""
            INSERT INTO service_version (project_id,service_id,version,mode,descriptor_json)
            VALUES (?,?,?,?,?) ON CONFLICT (project_id,service_id,version) DO NOTHING
            """, project, known.serviceId(), known.serviceVersion(), known.mode().getValue(), encode(known));
    }

    private static void requireDistinct(List<?> entries, String type) {
        if (entries.isEmpty() || entries.stream().anyMatch(java.util.Objects::isNull)
            || new HashSet<>(entries).size() != entries.size()) {
            throw invalid(type + "须填写且不能重复");
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot persist offline package", error);
        }
    }

    private ModelPackage decode(String databaseValue) {
        try {
            return json.readValue(databaseValue, ModelPackage.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid persisted offline package", error);
        }
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_OFFLINE_PACKAGE", message);
    }

    private static PlatformException expired() {
        return new PlatformException(422, "EXPIRED", "离线许可已超过有效期");
    }
}
