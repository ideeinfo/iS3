package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.CommitBlueprint201Response;
import com.tongji.is3.poc.generated.model.CommitBlueprintRequest;
import com.tongji.is3.poc.generated.model.DryRunBlueprint200Response;
import com.tongji.is3.poc.generated.model.DryRunBlueprint200ResponseReviewAction;
import com.tongji.is3.poc.generated.model.DryRunBlueprint200ResponseReviewAction.ReasonEnum;
import com.tongji.is3.poc.generated.model.TwinBlueprint;
import com.tongji.is3.poc.iot.TwinIotUnifyService;
import com.tongji.is3.poc.registry.RegistryService;
import com.tongji.is3.poc.scene.SceneConfigurationStore;
import com.tongji.is3.poc.twin.TwinGroupService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class BlueprintCompiler {
    private static final Set<String> REVIEWERS = Set.of("project_admin", "iot_engineer");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final BlueprintEvidence evidence;
    private final RegistryService registry;
    private final TwinGroupService twins;
    private final TwinIotUnifyService iot;
    private final SceneConfigurationStore scenes;
    private final AuditEventStore audit;

    BlueprintCompiler(JdbcTemplate jdbc, ObjectMapper json, BlueprintEvidence evidence, RegistryService registry,
                      TwinGroupService twins, TwinIotUnifyService iot, SceneConfigurationStore scenes,
                      AuditEventStore audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.evidence = evidence;
        this.registry = registry;
        this.twins = twins;
        this.iot = iot;
        this.scenes = scenes;
        this.audit = audit;
    }

    DryRunBlueprint200Response previewUnsubmitted(SessionIdentity identity, TwinBlueprint draft) {
        var plan = evidence.compile(identity, draft, false);
        return previewResult(draft, plan, identity, identity.principal());
    }

    DryRunBlueprint200Response reviewSubmitted(SessionIdentity identity, String blueprintId, String version) {
        requireHuman(identity);
        StoredBlueprint stored = load(identity.projectId(), blueprintId, version);
        if (stored == null || stored.plan() == null || !"dryRunPassed".equals(stored.state())) {
            throw conflict("蓝图当前版本未通过预检或已提交");
        }
        return previewResult(stored.draft(), stored.plan(), identity, stored.creator());
    }

    @Transactional
    public DryRunBlueprint200Response dryRun(SessionIdentity identity, TwinBlueprint draft) {
        if (!identity.roles().contains("config_assistant") && identity.roles().stream().noneMatch(REVIEWERS::contains)) {
            throw forbidden("本会话不能预检蓝图");
        }
        String project = identity.projectId();
        lockProject(project);
        StoredBlueprint previous = load(project, draft.blueprintId(), draft.version());
        if (previous != null && !identity.principal().equals(previous.creator())) {
            if (!identity.allObjects() || identity.roles().contains("config_assistant")
                || identity.roles().stream().noneMatch(REVIEWERS::contains)
                || !draft.equals(previous.draft()) || previous.plan() == null) {
                throw forbidden("此蓝图版本已由另一位草拟人登记");
            }
            if ("committed".equals(previous.state())) {
                throw conflict("此蓝图版本已提交");
            }
            return previewResult(draft, previous.plan(), identity, previous.creator());
        }
        if (previous != null && (!draft.equals(previous.draft()) || "committed".equals(previous.state()))) {
            throw invalid("内容变更或已提交的蓝图需要新版本");
        }
        var plan = evidence.compile(identity, draft, true);
        boolean passed = plan.blockers().isEmpty();
        String state = passed ? "dryRunPassed" : "draft";
        int written = jdbc.update("""
            INSERT INTO twin_blueprint (project_id, blueprint_id, version, created_by, created_role,
              blueprint_json, dry_run_json, state)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (project_id, blueprint_id, version)
            DO UPDATE SET dry_run_json = EXCLUDED.dry_run_json, state = EXCLUDED.state
            WHERE twin_blueprint.created_by = EXCLUDED.created_by AND twin_blueprint.state <> 'committed'
            """, project, draft.blueprintId(), draft.version(), identity.principal(), creatorRole(identity),
            encode(draft), encode(plan), state);
        if (written != 1) {
            throw invalid("当前蓝图版本无法再预检");
        }
        audit.append(project, draft.blueprintId(), identity.principal(), "blueprintPreviewed",
            json.createObjectNode().put("version", draft.version()).put("state", state)
                .put("blockerCount", plan.blockers().size()).put("matchedModelObjects", plan.matchedObjects()));
        return previewResult(draft, plan, identity, identity.principal());
    }

    private static DryRunBlueprint200Response previewResult(TwinBlueprint draft, BlueprintEvidence.Plan plan,
                                                              SessionIdentity identity, String creator) {
        boolean passed = plan.blockers().isEmpty();
        List<String> confirmations = new ArrayList<>(plan.confirmations());
        plan.blockers().forEach(blocker -> confirmations.add("不能提交：" + blocker));
        return new DryRunBlueprint200Response(draft.blueprintId(), draft.version(),
            passed ? DryRunBlueprint200Response.StateEnum.DRY_RUN_PASSED : DryRunBlueprint200Response.StateEnum.BLOCKED,
            plan.matchedObjects(), confirmations, reviewAction(identity, creator, passed, !draft.iotTasks().isEmpty()), plan.resourceGraph());
    }

    private static DryRunBlueprint200ResponseReviewAction reviewAction(SessionIdentity identity, String creator, boolean passed, boolean changesListeners) {
        ReasonEnum reason = ReasonEnum.ELIGIBLE;
        if (!identity.allObjects()) reason = ReasonEnum.PROJECT_SCOPE_REQUIRED;
        else if (creator.equals(identity.principal())) reason = ReasonEnum.INDEPENDENT_REVIEWER_REQUIRED;
        else if (identity.roles().stream().noneMatch(REVIEWERS::contains)
            || (changesListeners && !identity.roles().contains("iot_engineer"))) {
            reason = ReasonEnum.REVIEWER_ROLE_REQUIRED;
        } else if (!passed) reason = ReasonEnum.BLOCKED;
        return new DryRunBlueprint200ResponseReviewAction(reason == ReasonEnum.ELIGIBLE, reason);
    }

    public void requireCommitScope(SessionIdentity identity, String blueprintId, String version) {
        requireHuman(identity);
        StoredBlueprint stored = load(identity.projectId(), blueprintId, version);
        if (stored != null && stored.creator().equals(identity.principal())) {
            throw forbidden("蓝图必须由草拟人以外的人员确认");
        }
    }

    @Transactional
    public CommitBlueprint201Response commit(SessionIdentity identity, String blueprintId, CommitBlueprintRequest command) {
        requireHuman(identity);
        String project = identity.projectId();
        lockProject(project);
        StoredBlueprint stored = load(project, blueprintId, command.version());
        if (stored == null) {
            throw invalid("请先提交蓝图预检");
        }
        if (stored.creator().equals(identity.principal())) {
            throw forbidden("蓝图必须由草拟人以外的人员确认");
        }
        if (!"dryRunPassed".equals(stored.state()) || stored.plan() == null) {
            throw conflict("蓝图当前版本未通过预检或已提交");
        }
        var confirmed = new HashSet<>(command.resolvedConfirmations());
        if (confirmed.size() != command.resolvedConfirmations().size()
            || !confirmed.equals(new HashSet<>(stored.plan().confirmations()))) {
            throw invalid("必须确认本次预检返回的所有待复核项");
        }
        TwinBlueprint draft = stored.draft();
        BlueprintEvidence.Plan now = evidence.compile(identity, draft, false);
        if (!now.matches(stored.plan())) {
            throw conflict("字典、模型或关联资料版本已变更，请重新预检");
        }
        List<String> branches = applyBranches(identity, draft);
        scenes.save(identity, draft.sceneDraft().sceneId(), draft.sceneDraft());
        int updated = jdbc.update("""
            UPDATE twin_blueprint SET state = 'committed', approved_by = ?
            WHERE project_id = ? AND blueprint_id = ? AND version = ? AND state = 'dryRunPassed'
            """, identity.principal(), project, blueprintId, command.version());
        if (updated != 1) {
            throw conflict("蓝图版本状态已变更");
        }
        var details = json.createObjectNode().put("version", command.version())
            .put("creator", stored.creator()).put("sceneId", draft.sceneDraft().sceneId());
        details.set("confirmed", json.valueToTree(command.resolvedConfirmations()));
        details.set("resourceGraph", json.valueToTree(now.resourceGraph()));
        details.set("branches", json.valueToTree(branches));
        audit.append(project, blueprintId, identity.principal(), "blueprintCommitted", details);
        return new CommitBlueprint201Response(blueprintId, CommitBlueprint201Response.StateEnum.COMMITTED,
            branches, draft.sceneDraft().sceneId(), now.resourceGraph());
    }

    private List<String> applyBranches(SessionIdentity identity, TwinBlueprint draft) {
        String project = identity.projectId();
        // 各分支已完成只读预检。正式配置在同一事务中按依赖顺序写入。
        draft.dictionaries().forEach(dictionary -> {
            if (!evidence.dictionaryExists(project, dictionary.dictCode(), dictionary.version())) {
                registry.publishDictionary(identity, dictionary);
            }
        });
        List<String> models = draft.modelJobs().stream()
            .map(job -> twins.createModelJob(identity, job).state().getValue()).distinct().toList();
        List<String> tasks = draft.iotTasks().stream()
            .map(task -> iot.upsertTask(identity, task).state().getValue()).distinct().toList();
        draft.twinGroups().forEach(group -> twins.createTwinGroup(identity, group));
        return List.of("data:" + (draft.dictionaries().isEmpty() ? "unchanged" : "published"),
            "model:" + (models.isEmpty() ? "unchanged" : String.join("+", models)),
            "iot:" + (tasks.isEmpty() ? "unchanged" : String.join("+", tasks)),
            "twin:" + (draft.twinGroups().isEmpty() ? "unchanged" : "published"));
    }

    private static void requireHuman(SessionIdentity identity) {
        if (identity.roles().contains("config_assistant") || identity.roles().stream().noneMatch(REVIEWERS::contains)
            || !identity.allObjects()) {
            throw forbidden("蓝图提交需要项目范围内的数据或物联人工审核岗");
        }
    }

    private static String creatorRole(SessionIdentity identity) {
        if (identity.roles().contains("config_assistant")) {
            return "config_assistant";
        }
        return identity.roles().contains("project_admin") ? "project_admin" : "iot_engineer";
    }

    private void lockProject(String project) {
        if (jdbc.queryForList("SELECT project_id FROM project WHERE project_id = ? FOR NO KEY UPDATE",
            String.class, project).isEmpty()) {
            throw forbidden("项目不在会话范围内");
        }
    }

    private StoredBlueprint load(String project, String blueprint, String version) {
        return jdbc.query("""
            SELECT created_by, blueprint_json, dry_run_json, state
            FROM twin_blueprint WHERE project_id = ? AND blueprint_id = ? AND version = ?
            """, (row, index) -> new StoredBlueprint(row.getString(1), decode(row.getString(2), TwinBlueprint.class),
            decode(row.getString(3), BlueprintEvidence.Plan.class), row.getString(4)), project, blueprint, version)
            .stream().findFirst().orElse(null);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not serialize blueprint", failure);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        if (value == null) {
            return null;
        }
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not deserialize blueprint", failure);
        }
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_BLUEPRINT", message);
    }

    private static PlatformException forbidden(String message) {
        return new PlatformException(403, "FORBIDDEN_SCOPE", message);
    }

    private static PlatformException conflict(String message) {
        return new PlatformException(409, "VERSION_CONFLICT", message);
    }

    private record StoredBlueprint(String creator, TwinBlueprint draft, BlueprintEvidence.Plan plan, String state) {}
}
