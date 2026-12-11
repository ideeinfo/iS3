package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Optional;

final class ProjectConfigurationRows {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    ProjectConfigurationRows(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Optional<JsonNode> find(String projectId, String version) {
        return jdbc.query("""
            SELECT configuration_json::text FROM project_configuration_view
            WHERE project_id=? AND version=?
            """, (row, index) -> decode(row.getString(1)), projectId, version).stream().findFirst();
    }

    int importRevision(String projectId, String version, JsonNode document) {
        var root = (ObjectNode) document.deepCopy();
        JsonNode runs = root.path("runs");
        JsonNode workflows = root.path("workflows");
        int inserted = jdbc.update("""
            INSERT INTO project_configuration_revision(project_id,version,has_runs,has_workflows)
            VALUES (?,?,?,?) ON CONFLICT DO NOTHING
            """, projectId, version, runs.isArray(), workflows.isObject());
        if (inserted == 0) return 0;
        if (runs.isArray()) {
            root.remove("runs");
            insertArray("""
                INSERT INTO project_run_configuration(project_id,version,sort_order,definition_json)
                """, projectId, version, runs);
        }
        if (workflows.isObject()) {
            root.remove("workflows");
            jdbc.update("""
                INSERT INTO project_workflow_configuration(project_id,version,workflow_key,definition_json)
                SELECT ?, ?, key, value FROM jsonb_each(?::jsonb)
                """, projectId, version, workflows.toString());
        }
        if (root.get("profile") instanceof ObjectNode profile) {
            root.remove("profile");
            saveScene(projectId, version, profile);
        }
        jdbc.update("""
            INSERT INTO project_configuration_section(project_id,version,section_key,definition_json)
            SELECT ?, ?, key, value FROM jsonb_each(?::jsonb)
            """, projectId, version, root.toString());
        return 1;
    }

    private void saveScene(String projectId, String version, ObjectNode profile) {
        JsonNode layers = profile.path("modelLayers");
        JsonNode rules = profile.path("colorRules");
        if (layers.isArray()) profile.remove("modelLayers");
        if (rules.isArray()) profile.remove("colorRules");
        jdbc.update("""
            INSERT INTO project_scene_configuration(project_id,version,settings_json,has_model_layers,has_color_rules)
            VALUES (?,?,?::jsonb,?,?)
            """, projectId, version, profile.toString(), layers.isArray(), rules.isArray());
        if (layers.isArray()) insertArray("""
            INSERT INTO project_scene_model_layer(project_id,version,sort_order,definition_json)
            """, projectId, version, layers);
        if (rules.isArray()) insertArray("""
            INSERT INTO project_scene_color_rule(project_id,version,sort_order,definition_json)
            """, projectId, version, rules);
    }

    private void insertArray(String statement, String projectId, String version, JsonNode data) {
        jdbc.update(statement + """
            SELECT ?, ?, ordinality - 1, value FROM jsonb_array_elements(?::jsonb) WITH ORDINALITY
            """, projectId, version, data.toString());
    }

    private JsonNode decode(String payload) {
        try {
            return json.readTree(payload);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法读取已登记的工程配置", error);
        }
    }
}
