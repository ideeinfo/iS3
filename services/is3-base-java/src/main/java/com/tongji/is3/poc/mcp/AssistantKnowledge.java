package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.adapter.data.IntegrationConfigService;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

@Service
class AssistantKnowledge {
    private static final int MAX_CHUNKS = 60;
    private static final String VISIBLE = """
        s.project_id=? AND (s.object_id IS NULL AND ? OR s.object_id IS NOT NULL
          AND (? OR s.object_id IN (SELECT jsonb_array_elements_text(?::jsonb))))
        AND (s.kind='plan' AND s.valid_from<=? AND s.valid_until>?
          OR s.kind='pdf' AND EXISTS (SELECT 1 FROM asset_version a
           WHERE (a.project_id,a.asset_id,a.version)=(s.project_id,s.source_id,s.version)
             AND a.deleted_at IS NULL AND a.sha256=s.digest))
        """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Clock clock;
    private final DataServiceAdapter assets;
    private final AuditEventStore audit;
    private final IntegrationConfigService integrations;
    private final AiModelTransport transport;
    private final String provider;
    private final String model;

    AssistantKnowledge(JdbcTemplate jdbc, PlatformTransactionManager tx, ObjectMapper json, Clock clock,
                       DataServiceAdapter assets, AuditEventStore audit, IntegrationConfigService integrations,
                       AiModelTransport transport, @Value("${IS3_AI_EMBEDDING_PROVIDER:cloudflare_ai}") String provider,
                       @Value("${IS3_AI_EMBEDDING_MODEL:@cf/baai/bge-m3}") String model) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.json = json;
        this.clock = clock;
        this.assets = assets;
        this.audit = audit;
        this.integrations = integrations;
        this.transport = transport;
        this.provider = provider;
        this.model = model;
        if (!List.of("cloudflare_ai", "openai").contains(provider) || model.isBlank()) {
            throw new IllegalArgumentException("知识库向量模型配置无效");
        }
    }

    Status status(SessionIdentity actor) {
        int indexed = count(actor);
        return new Status(indexed, model, indexed > 0);
    }

    IndexResult index(SessionIdentity actor, IndexRequest request) {
        if (request == null || request.kind() == null || !List.of("plan", "pdf").contains(request.kind())) {
            throw invalid("请选择预案或 PDF 文件");
        }
        if (request.objectId() != null) actor.requireObject(actor.projectId(), request.objectId());
        List<Document> documents = request.kind().equals("pdf") ? List.of(pdf(actor, request)) : plans(actor, request);
        String modelKey = modelKey();
        var work = documents.stream().filter(doc -> !current(actor, doc, modelKey)).toList();
        if (work.isEmpty()) return new IndexResult(0, count(actor), false);
        int size = work.stream().mapToInt(doc -> doc.chunks().size()).sum();
        if (size > MAX_CHUNKS) throw invalid("本次资料超过 60 个分段，请分批或缩短文档");
        var connection = integrations.assistantConnection(provider);
        List<String> content = work.stream().flatMap(doc -> doc.chunks().stream()).map(Chunk::text).toList();
        var embeddings = new ArrayList<String>();
        for (int cursor = 0; cursor < content.size(); cursor += 12) {
            embeddings.addAll(transport.embed(connection, model, content.subList(cursor, Math.min(cursor + 12, content.size()))));
        }
        Integer written = transaction.execute(status -> {
            String project = actor.projectId();
            var active = jdbc.query("SELECT status FROM project WHERE project_id=? FOR NO KEY UPDATE",
                (row, index) -> row.getString(1), project).stream().findFirst().orElse("");
            if (!"active".equals(active)) throw new PlatformException(409, "PROJECT_INACTIVE", "归档工程不能更新知识索引");
            int cursor = 0;
            int stored = 0;
            for (Document doc : work) {
                var values = embeddings.subList(cursor, cursor + doc.chunks().size());
                cursor += doc.chunks().size();
                if (current(actor, doc, modelKey)) continue;
                if (doc.kind().equals("pdf")) {
                    assets.requireAsset(actor, doc.id(), doc.version());
                } else {
                    requireCurrentPlan(project, doc);
                }
                jdbc.update("""
                    INSERT INTO assistant_knowledge_source
                        (project_id,kind,source_id,version,object_id,title,digest,model_key,valid_from,valid_until,indexed_by)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (project_id,kind,source_id,version)
                    DO UPDATE SET object_id=EXCLUDED.object_id,title=EXCLUDED.title,digest=EXCLUDED.digest,model_key=EXCLUDED.model_key,
                        valid_from=EXCLUDED.valid_from,valid_until=EXCLUDED.valid_until,indexed_by=EXCLUDED.indexed_by,indexed_at=now()
                    """, project, doc.kind(), doc.id(), doc.version(), doc.objectId(), doc.title(), doc.digest(), modelKey,
                    doc.validFrom(), doc.validUntil(), actor.principal());
                jdbc.update("DELETE FROM assistant_knowledge_chunk WHERE project_id=? AND kind=? AND source_id=? AND version=?",
                    project, doc.kind(), doc.id(), doc.version());
                var rows = new ArrayList<Object[]>();
                for (int index = 0; index < doc.chunks().size(); index++) {
                    Chunk chunk = doc.chunks().get(index);
                    rows.add(new Object[] { project, doc.kind(), doc.id(), doc.version(), index, chunk.section(),
                        chunk.page(), chunk.text(), values.get(index) });
                }
                jdbc.batchUpdate("""
                    INSERT INTO assistant_knowledge_chunk (project_id,kind,source_id,version,chunk,section,page,content,embedding)
                    VALUES (?,?,?,?,?,?,?,?,?::vector)
                    """, rows);
                stored++;
            }
            if (stored > 0) audit.append(project, request.kind(), actor.principal(), "assistant.knowledge.index",
                json.createObjectNode().put("documentCount", stored).put("model", model));
            return stored;
        });
        return new IndexResult(written == null ? 0 : written, count(actor), work.size() == 30 && request.sourceId() == null);
    }

    List<Citation> search(SessionIdentity actor, String question, String object) {
        if (object != null) actor.requireObject(actor.projectId(), object);
        if (count(actor) == 0) return List.of();
        String vector = transport.embed(integrations.assistantConnection(provider), model, List.of(question)).getFirst();
        OffsetDateTime now = OffsetDateTime.now(clock);
        return jdbc.query("""
            SELECT s.kind,s.source_id,s.version,s.object_id,s.title,c.section,c.page,c.content,
                   1-(c.embedding <=> ?::vector) AS similarity
            FROM assistant_knowledge_source s JOIN assistant_knowledge_chunk c USING(project_id,kind,source_id,version)
            WHERE s.model_key=? AND (?::text IS NULL OR s.object_id IS NULL OR s.object_id=?) AND
            """ + VISIBLE + """
            ORDER BY c.embedding <=> ?::vector, s.kind, s.source_id, s.version, c.chunk LIMIT 6
            """, (row, index) -> new Citation(row.getString("kind"), row.getString("source_id"), row.getString("version"),
                row.getString("object_id"), row.getString("title"), row.getString("section"),
                row.getObject("page", Integer.class), row.getString("content"), row.getDouble("similarity")),
            vector, modelKey(), object, object, actor.projectId(), actor.allObjects(), actor.allObjects(),
            json.valueToTree(actor.objectIds()).toString(), now, now, vector)
            .stream().filter(citation -> Double.isFinite(citation.relevance()) && citation.relevance() >= 0.23).toList();
    }

    private int count(SessionIdentity actor) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        return jdbc.queryForObject("SELECT count(*) FROM assistant_knowledge_source s WHERE s.model_key=? AND " + VISIBLE,
            Integer.class, modelKey(), actor.projectId(), actor.allObjects(), actor.allObjects(),
            json.valueToTree(actor.objectIds()).toString(), now, now);
    }

    private boolean current(SessionIdentity actor, Document value, String modelKey) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM assistant_knowledge_source WHERE (project_id,kind,source_id,version)=(?,?,?,?)
                AND digest=? AND model_key=? AND object_id IS NOT DISTINCT FROM ?)
            """, Boolean.class, actor.projectId(), value.kind(), value.id(), value.version(), value.digest(), modelKey, value.objectId()));
    }

    private List<Document> plans(SessionIdentity actor, IndexRequest request) {
        if (request.sourceId() != null && (request.sourceId().isBlank() || request.version() == null || request.version().isBlank())) {
            throw invalid("请选择预案及其版本");
        }
        return jdbc.query("""
            SELECT p.plan_id,p.version,nullif(p.object_id,'*'),p.clause,p.source_name,p.condition_text,p.body_text,
                   p.valid_from::timestamptz,p.valid_until::timestamptz
            FROM emergency_plan p LEFT JOIN facility f USING(project_id,object_id)
            WHERE p.project_id=? AND (p.object_id='*' OR f.object_id IS NOT NULL AND f.archived_at IS NULL)
              AND (? OR p.object_id IN (SELECT jsonb_array_elements_text(?::jsonb)))
              AND (?::text IS NULL OR (p.plan_id,p.version)=(?,?))
              AND (?::text IS NULL OR p.object_id IN (?, '*'))
            ORDER BY EXISTS (SELECT 1 FROM assistant_knowledge_source s
              WHERE (s.project_id,s.kind,s.source_id,s.version)=(p.project_id,'plan',p.plan_id,p.version) AND s.model_key=?),
              p.plan_id,p.version
            LIMIT 30
            """, (row, index) -> {
            String title = row.getString("source_name");
            String section = row.getString("clause");
            String content = row.getString("condition_text") + "\n" + row.getString("body_text");
            var from = row.getObject(8, OffsetDateTime.class);
            var to = row.getObject(9, OffsetDateTime.class);
            return new Document("plan", row.getString("plan_id"), row.getString("version"), row.getString(3),
                title, digest(title + "\n" + section + "\n" + from + "\n" + to + "\n" + content), from, to, chunks(section, null, content));
        }, actor.projectId(), actor.allObjects(), json.valueToTree(actor.objectIds()).toString(),
            request.sourceId(), request.sourceId(), request.version(), request.objectId(), request.objectId(), modelKey());
    }

    private void requireCurrentPlan(String project, Document doc) {
        var unchanged = jdbc.query("""
            SELECT source_name,clause,valid_from::timestamptz,valid_until::timestamptz,condition_text,body_text,nullif(object_id,'*')
            FROM emergency_plan WHERE (project_id,plan_id,version)=(?,?,?) FOR SHARE
            """, (row, index) -> java.util.Objects.equals(row.getString(7), doc.objectId())
                && doc.digest().equals(digest(row.getString(1) + "\n" + row.getString(2) + "\n"
                   + row.getObject(3, OffsetDateTime.class) + "\n" + row.getObject(4, OffsetDateTime.class)
                   + "\n" + row.getString(5) + "\n" + row.getString(6))), project, doc.id(), doc.version());
        if (unchanged.isEmpty() || !unchanged.getFirst()) {
            throw new PlatformException(409, "KNOWLEDGE_SOURCE_CHANGED", "预案在索引期间已修改，请重新索引");
        }
    }

    private Document pdf(SessionIdentity actor, IndexRequest request) {
        if (request.sourceId() == null || request.version() == null) throw invalid("请选择 PDF 文件版本");
        var asset = assets.requireAsset(actor, request.sourceId(), request.version());
        if (!asset.mediaType().toLowerCase(Locale.ROOT).startsWith("application/pdf") || asset.bytes() < 5 || asset.bytes() > 10 * 1024 * 1024) {
            throw invalid("PDF 必须小于 10 MiB 并包含可提取文本");
        }
        var chunks = new ArrayList<Chunk>();
        try (var verified = assets.verify(asset);
             var file = Loader.loadPDF(verified.path().toFile(), IOUtils.createTempFileOnlyStreamCache())) {
            if (file.isEncrypted() || file.getNumberOfPages() > 80) throw invalid("只能索引不超过 80 页的非加密 PDF");
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            for (int page = 1; page <= file.getNumberOfPages(); page++) {
                stripper.setStartPage(page); stripper.setEndPage(page);
                BoundedText output = new BoundedText();
                stripper.writeText(file, output);
                chunks.addAll(chunks("PDF", page, output.text.toString()));
                if (chunks.size() > MAX_CHUNKS) throw invalid("PDF 文本超过分段上限，请选择较小的文件");
            }
        } catch (IOException unreadable) {
            throw invalid("PDF 内容不可读取或单页文字过长");
        }
        if (chunks.isEmpty()) throw invalid("PDF 没有可提取的文本");
        String title = assets.readableFilename(actor, asset.id(), asset.version()).orElse(asset.id());
        return new Document("pdf", asset.id(), asset.version(), request.objectId(), title, asset.sha256(), null, null, List.copyOf(chunks));
    }

    private static List<Chunk> chunks(String section, Integer page, String source) {
        String clean = source.replaceAll("\\s+", " ").strip();
        List<Chunk> output = new ArrayList<>();
        int[] points = clean.codePoints().limit(100_000L).toArray();
        for (int start = 0; start < points.length; start += 680) {
            int end = Math.min(start + 760, points.length);
            output.add(new Chunk(section, page, new String(points, start, end - start)));
            if (end == points.length) break;
        }
        return output;
    }

    private String modelKey() {
        return provider + ":" + model;
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static PlatformException invalid(String detail) {
        return new PlatformException(422, "INVALID_KNOWLEDGE_SOURCE", detail);
    }

    private static final class BoundedText extends Writer {
        private final StringBuilder text = new StringBuilder();
        @Override public void write(char[] buffer, int offset, int length) throws IOException {
            if (text.length() + length > 24_000) throw new IOException("PDF 单页文字过长");
            text.append(buffer, offset, length);
        }
        @Override public void flush() {}
        @Override public void close() {}
    }

    record IndexRequest(String kind, String sourceId, String version, String objectId) {}
    record Status(int indexedSources, String embeddingModel, boolean ready) {}
    record IndexResult(int written, int indexedSources, boolean more) {}
    record Citation(String kind, String sourceId, String version, String objectId, String title, String section,
                    Integer page, String excerpt, double relevance) {}
    private record Chunk(String section, Integer page, String text) {}
    private record Document(String kind, String id, String version, String objectId, String title, String digest,
                            OffsetDateTime validFrom, OffsetDateTime validUntil, List<Chunk> chunks) {}
}
