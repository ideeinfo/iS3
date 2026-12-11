package com.tongji.is3.poc.adapter.data;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

@Service
class AssetStorageMigration {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private final DataServiceAdapter storage;
    private final ObjectMapper json;
    private final AuditEventStore audit;

    AssetStorageMigration(JdbcTemplate jdbc, org.springframework.transaction.PlatformTransactionManager manager,
                          DataServiceAdapter storage, ObjectMapper json, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.write = new TransactionTemplate(manager);
        this.storage = storage;
        this.json = json;
        this.audit = audit;
    }

    Report migrate(SessionIdentity actor, boolean dryRun) {
        var pending = jdbc.query("""
            SELECT a.project_id,a.asset_id,a.version,a.media_type,a.byte_size,a.sha256,a.storage_key,a.scope,
                NULL::text AS file_key FROM asset_version a WHERE a.storage_key LIKE 'upload:%'
            UNION ALL
            SELECT b.project_id,b.asset_id,b.version,b.media_type,b.byte_size,b.sha256,b.storage_key,a.scope,
                b.file_key FROM asset_bundle_entry b JOIN asset_version a USING(project_id,asset_id,version)
                WHERE b.storage_key LIKE 'upload:%'
            ORDER BY project_id,asset_id,version,file_key
            """, (rs, row) -> new Pending(rs.getString(1), new DataServiceAdapter.Asset(rs.getString(2), rs.getString(3),
            rs.getString(4), rs.getLong(5), rs.getString(6), rs.getString(7), rs.getString(8)), rs.getString(9)));
        if (dryRun) return new Report(true, pending.size(), 0, List.of());
        storage.requireS3Storage();
        int migrated = 0;
        var failed = new ArrayList<Failure>();
        for (Pending row : pending) {
            var asset = row.asset();
            try {
                String newKey = storage.migrateLocalAsset(row.project(), asset);
                boolean changed = Boolean.TRUE.equals(write.execute(status -> replace(actor, row, newKey)));
                if (changed) migrated++;
            } catch (PlatformException problem) {
                failed.add(new Failure(row.project(), asset.id(), asset.version(), row.fileKey(), problem.code()));
            }
        }
        return new Report(false, pending.size(), migrated, failed);
    }

    private boolean replace(SessionIdentity actor, Pending row, String key) {
        var asset = row.asset();
        int updated = row.fileKey() == null ? jdbc.update("""
            UPDATE asset_version SET storage_key=? WHERE project_id=? AND asset_id=? AND version=? AND storage_key=? AND sha256=?
            """, key, row.project(), asset.id(), asset.version(), asset.storageKey(), asset.sha256())
            : jdbc.update("""
            UPDATE asset_bundle_entry SET storage_key=? WHERE project_id=? AND asset_id=? AND version=?
                AND file_key=? AND storage_key=? AND sha256=?
            """, key, row.project(), asset.id(), asset.version(), row.fileKey(), asset.storageKey(), asset.sha256());
        if (updated == 0) return false;
        var detail = json.createObjectNode().put("version", asset.version());
        if (row.fileKey() != null) detail.put("fileKey", row.fileKey());
        audit.append(row.project(), asset.id(), actor.principal(), "migrateAssetToS3", detail);
        return true;
    }

    record Report(boolean dryRun, int candidates, int migrated, List<Failure> failures) {}
    record Failure(String projectId, String assetId, String version, String fileKey, String code) {}
    private record Pending(String project, DataServiceAdapter.Asset asset, String fileKey) {}
}
