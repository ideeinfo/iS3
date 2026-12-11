"""Internal professional adapter for the approved iS3 demonstration datasets."""

import hashlib
import hmac
import json
import os
import operator
import re
import sqlite3
import sys
from contextlib import closing
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Annotated, Literal

from fastapi import Depends, FastAPI, Header
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, StringConstraints


class ProfessionalError(Exception):
    def __init__(self, status, code, message, fields=()):
        self.status = status
        self.payload = {"code": code, "message": message, "fields": list(fields), "retryable": status == 503}


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


Identifier = Annotated[str, StringConstraints(min_length=1)]


class AssetRef(StrictModel):
    asset_id: Identifier
    version: Identifier


class FileMeta(AssetRef):
    byte_size: Annotated[int, Field(ge=0, strict=True)]
    sha256: Annotated[str, StringConstraints(pattern=r"^[0-9a-f]{64}$")]
    media_type: Identifier


class RunInput(StrictModel):
    run_id: Identifier
    event_id: Identifier
    service_id: Identifier
    service_version: Identifier
    object_id: Identifier
    scenario_start: datetime
    snapshot_id: Identifier
    inputs: list[AssetRef]
    parent_run_id: Identifier | None = None
    relation: Literal["secondary", "recompute"] | None = None
    trigger_time: datetime | None = None


class AssetRole(AssetRef):
    role: Identifier
    simulation_time: AwareDatetime | None = None


class ExecutionContext(StrictModel):
    project_id: Identifier
    configuration_version: Identifier
    service_id: Identifier
    service_version: Identifier
    object_id: Identifier
    result_id: Identifier | None = None
    output_files: list[FileMeta]
    source_schema: Annotated[int, Field(ge=1, le=2)]
    input_roles: list[AssetRole] = Field(default_factory=list)
    output_roles: list[AssetRole] = Field(default_factory=list)


class SubmitRequest(StrictModel):
    request_key: Identifier
    run: RunInput
    input_files: list[FileMeta]
    execution_context: ExecutionContext | None = None


class PlanQuery(StrictModel):
    event_id: Identifier
    object_id: Identifier
    hazard: Identifier
    as_of: AwareDatetime
    result_id: Identifier | None = None


class TabularResultMetadata(StrictModel):
    model_version: Identifier
    grid_version: Identifier
    spatial_ref: Identifier
    vertical_datum: Identifier
    unit: Identifier


class ThresholdOutput(StrictModel):
    quantity: Identifier
    comparison: Literal["gt", "gte", "lt", "lte"]
    alert_color: Annotated[str, StringConstraints(pattern=r"^#[0-9a-fA-F]{6}$")]
    normal_color: Annotated[str, StringConstraints(pattern=r"^#[0-9a-fA-F]{6}$")]


class AlgorithmRegistration(StrictModel):
    service_id: Identifier
    service_version: Identifier
    provider: Literal["mock_builtin", "python_plugin", "tongyan_adapter"]
    input_mode: Literal["file_manifest", "tabular_json"]
    output_kind: Literal["raster", "node", "curve", "twin_metric"]
    case_style: Literal["snake_case", "camelCase"]
    param_mapping: dict[str, str]
    supported_cases: list[Identifier]
    implementation: Literal["crack_width_threshold", "numeric_threshold"] | None = None
    threshold_output: ThresholdOutput | None = None
    object_ids: list[Identifier] | None = None
    result_metadata: TabularResultMetadata | None = None


class TabularRequest(StrictModel):
    request_key: Identifier
    object_scope: Identifier
    plugin_data_config: dict
    pre_data: list[dict]
    service_version: Identifier | None = None


@dataclass(frozen=True)
class Fixture:
    service_id: str
    version: str
    kind: str
    required: tuple[str, ...]
    manifest: str
    objects: tuple[str, ...]
    task_aliases: dict[str, tuple[str, str]] | None = None
    tabular_template: str | None = None

    def summary(self):
        return {"serviceId": self.service_id, "serviceVersion": self.version, "mode": "fixture", "kind": self.kind,
                "requiredInputs": list(self.required), "offline": True}


DESCRIPTORS = json.loads(Path(__file__).with_name("fixture-adapters.json").read_text(encoding="utf-8"))
FIXTURES = tuple(Fixture(**row) for row in DESCRIPTORS["fixtures"])
BY_SERVICE = {(item.service_id, item.version): item for item in FIXTURES}
LEGACY_PROJECT = DESCRIPTORS["archive_namespace"]
ProjectId = Annotated[str, Header(alias="X-IS3-Project", min_length=1, max_length=128)]



class ProfessionalState:
    def __init__(self, path, sample_dir, clock):
        self.path = path
        self.sample_dir = sample_dir
        self.clock = clock

    def db(self):
        db = sqlite3.connect(self.path, timeout=8)
        db.row_factory = sqlite3.Row
        return db

    def initialize(self):
        with closing(self.db()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            has_project_tasks = db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='project_task'").fetchone()
            db.execute("""
                CREATE TABLE IF NOT EXISTS project_task (
                    project_id TEXT NOT NULL, request_key TEXT NOT NULL, fingerprint TEXT NOT NULL, task_id TEXT NOT NULL,
                    service_version TEXT NOT NULL, submitted_at REAL NOT NULL, manifest_json TEXT NOT NULL,
                    PRIMARY KEY (project_id, request_key), UNIQUE (project_id, task_id)
                )
                """)
            if not has_project_tasks and db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='task'").fetchone():
                db.execute("""
                    INSERT INTO project_task (project_id, request_key, fingerprint, task_id, service_version, submitted_at, manifest_json)
                    SELECT ?, request_key, fingerprint, task_id, service_version, submitted_at, manifest_json FROM task
                    """, (LEGACY_PROJECT,))
            db.execute("""
                CREATE TABLE IF NOT EXISTS project_algorithm (
                    project_id TEXT NOT NULL, service_id TEXT NOT NULL, version TEXT NOT NULL, descriptor TEXT NOT NULL,
                    PRIMARY KEY (project_id, service_id, version))
                """)
            db.execute("""
                CREATE TABLE IF NOT EXISTS project_tabular (
                    project_id TEXT NOT NULL, service_id TEXT NOT NULL, version TEXT NOT NULL, request_key TEXT NOT NULL,
                    fingerprint TEXT NOT NULL, response TEXT NOT NULL, artifact BLOB NOT NULL,
                    PRIMARY KEY (project_id, service_id, version, request_key))
                    """)

    def read_sample(self, name):
        try:
            return json.loads((self.sample_dir / name).read_text(encoding="utf-8"))
        except (OSError, ValueError) as error:
            raise ProfessionalError(503, "DEPENDENCY_UNAVAILABLE", "受控案例文件不可读") from error

    def sample_setup(self, project, archived=False):
        scope = self.read_sample("project-assets.json").get(project, {})
        revisions = {asset["version"]: asset["file"] for asset in scope.get("scopedAssets", ())
                     if asset["assetId"] == "PROJECT-SETUP"}
        upgrades = scope.get("setupUpgrades") or ([scope["setupUpgrade"]] if "setupUpgrade" in scope else [])
        if upgrades:
            version = upgrades[0]["from"] if archived else upgrades[-1]["to"]
        else:
            version = next(iter(revisions)) if len(revisions) == 1 else None
        return self.read_sample("files/" + revisions[version]) if version in revisions else {}

    def legacy_grant(self, project, selected):
        if project == LEGACY_PROJECT:
            return True
        doc = self.sample_setup(project, archived=True)
        return any((row["body"]["serviceId"], row["body"]["serviceVersion"]) == selected for row in doc.get("runs", ()))

    def tabular_fixture(self, project, selected):
        fixture = BY_SERVICE.get(selected)
        if fixture and fixture.tabular_template and project in DESCRIPTORS["legacy_tabular_projects"]:
            if self.legacy_grant(project, selected):
                return fixture
        return None

    def approved_files(self, project):
        assets = self.read_sample("assets.json")
        if project != LEGACY_PROJECT:
            scope = self.read_sample("project-assets.json")[project]
            sources = set(scope["sampleAssetIds"])
            assets = [item for item in assets if item["assetId"] in sources] + scope["scopedAssets"]
        return {(item["assetId"], item["version"]): item for item in assets}

    def lookup(self, project, column, value):
        query = {"request_key": "SELECT * FROM project_task WHERE project_id = ? AND request_key = ?",
                 "task_id": "SELECT * FROM project_task WHERE project_id = ? AND task_id = ?"}
        with closing(self.db()) as db:
            row = db.execute(query[column], (project, value)).fetchone()
        if row is None:
            raise ProfessionalError(404, "NOT_FOUND", "找不到专业任务")
        return row

    def view(self, row, acceptance=False):
        now = self.clock().timestamp()
        elapsed = now - row["submitted_at"]
        phase = "accepted" if acceptance or elapsed < 0.25 else "running" if elapsed < 0.75 else "succeeded"
        stage_offset = {"accepted": 0, "running": 0.25, "succeeded": 0.75}[phase]
        return {"request_key": row["request_key"], "task_id": row["task_id"], "status": phase,
                "updated_at": datetime.fromtimestamp(row["submitted_at"] + stage_offset, timezone.utc).isoformat(),
                "service_version": row["service_version"]}


def compact(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False)


def fingerprint(value):
    return hashlib.sha256(compact(value).encode()).hexdigest()


def convert_keys(value, rename):
    if isinstance(value, dict):
        return {rename(key): convert_keys(child, rename) for key, child in value.items()}
    if isinstance(value, list):
        return [convert_keys(child, rename) for child in value]
    return value


def snake_case(value):
    return convert_keys(value, lambda key: re.sub(r"(?<!^)(?=[A-Z])", "_", key).lower())


def camel_case(value):
    return convert_keys(value, lambda key: re.sub(r"_([a-z])", lambda match: match[1].upper(), key))


def normalize_hazard(value, workflow):
    name = value.strip().casefold()
    terms = workflow.get("hazards")
    if terms is None:
        return DESCRIPTORS["hazard_aliases"].get(name, name)
    for term in terms:
        labels = [term["code"], term["labelZh"], term["labelEn"], *term.get("aliases", [])]
        if any(label.strip().casefold() == name for label in labels):
            return term["code"].strip().casefold()
    return name


def valid_tabular_registration(descriptor):
    if (descriptor.provider, descriptor.input_mode, descriptor.output_kind, descriptor.case_style) != (
        "mock_builtin", "tabular_json", "twin_metric", "snake_case"
    ):
        return False
    mapping = descriptor.param_mapping
    if descriptor.implementation == "numeric_threshold":
        if not descriptor.threshold_output:
            return False
        fields = [mapping.get(key) for key in ("objectId", "value", "threshold", "time")]
        if "deviceCode" in mapping:
            fields.append(mapping["deviceCode"])
    else:
        if descriptor.threshold_output:
            return False
        fields = [mapping.get(key) for key in ("objectId", "maxValue", "crackWidth")]
        if {"device_code", "time", "field"}.intersection(fields):
            return False
    return all(fields) and len(set(fields)) == len(fields)


def table_exists(db, table):
    return db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (table,)).fetchone() is not None


def legacy_registration(db, selected):
    if table_exists(db, "algorithm"):
        return db.execute("SELECT descriptor FROM algorithm WHERE service_id=? AND version=?", selected).fetchone()
    return None


def create_app(sample_dir=None, state_db=None, token=None, clock=None):
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    parents = Path(__file__).resolve().parents
    default_samples = next((parent / "samples" for parent in parents if (parent / "samples").is_dir()), Path("/samples"))
    samples = Path(sample_dir or os.getenv("IS3_PRO_SAMPLES_DIR") or (Path("/samples") if Path("/samples").exists() else default_samples))
    state = ProfessionalState(state_db or os.getenv("IS3_PRO_STATE_DB", "/tmp/is3-pro-state.sqlite3"), samples,
                              clock or (lambda: datetime.now(timezone.utc)))
    bearer = HTTPBearer(auto_error=False)

    def require_worker(credentials: Annotated[HTTPAuthorizationCredentials | None, Depends(bearer)]):
        worker_token = token or os.getenv("IS3_PRO_WORKER_TOKEN")
        if not worker_token:
            raise ProfessionalError(503, "DEPENDENCY_UNAVAILABLE", "专业侧车未配置内部鉴权")
        if credentials is None:
            raise ProfessionalError(401, "UNAUTHENTICATED", "需要内部工作会话")
        if not hmac.compare_digest(credentials.credentials.encode(), worker_token.encode()):
            raise ProfessionalError(403, "FORBIDDEN_SCOPE", "当前工作会话无专业服务权限")
        state.initialize()

    @app.exception_handler(ProfessionalError)
    def problem(_request, failure):
        return JSONResponse(status_code=failure.status, content=failure.payload)

    @app.exception_handler(RequestValidationError)
    def invalid_request(_request, failure):
        fields = [".".join(str(part) for part in error["loc"] if part != "body") for error in failure.errors()]
        error = ProfessionalError(422, "INVALID_REQUEST", "专业请求字段不符合接口要求", fields)
        return JSONResponse(status_code=error.status, content=error.payload)

    @app.exception_handler(sqlite3.OperationalError)
    def unavailable(_request, _failure):
        error = ProfessionalError(503, "DEPENDENCY_UNAVAILABLE", "专业任务存储不可用")
        return JSONResponse(status_code=error.status, content=error.payload)

    prefix = "/mock/pro/v1"
    worker = [Depends(require_worker)]

    @app.get("/health/ready")
    def ready():
        if not (token or os.getenv("IS3_PRO_WORKER_TOKEN")):
            raise ProfessionalError(503, "DEPENDENCY_UNAVAILABLE", "专业侧车未配置内部鉴权")
        state.initialize()
        for fixture in FIXTURES:
            state.read_sample(fixture.manifest)
        return {"status": "ready"}

    @app.get(f"{prefix}/capabilities", dependencies=worker)
    def catalog():
        return snake_case([fixture.summary() for fixture in FIXTURES])

    @app.post(f"{prefix}/tasks", status_code=202, dependencies=worker)
    def submit(request: SubmitRequest, project: ProjectId):
        run = request.run
        fixture = BY_SERVICE.get((run.service_id, run.service_version))
        context = request.execution_context
        if context and (project, run.service_id, run.service_version, run.object_id) != (
            context.project_id, context.service_id, context.service_version, context.object_id
        ):
            raise ProfessionalError(403, "FORBIDDEN_SCOPE", "计算授权与工程、对象或服务不一致")
        if fixture is None or (not context and run.object_id not in fixture.objects):
            raise ProfessionalError(422, "MISSING_INPUT", "未配置此对象的专业受控算子", ["service_id", "object_id"])
        if not context and not state.legacy_grant(project, (fixture.service_id, fixture.version)):
            raise ProfessionalError(403, "FORBIDDEN_SCOPE", "受控算子不属于该工程项目")
        versions = {(item.asset_id, item.version) for item in run.inputs}
        metadata = {(item.asset_id, item.version): item for item in request.input_files}
        input_roles = {row.role: row for row in context.input_roles} if context else {}
        missing = []
        for role in fixture.required:
            ref = input_roles.get(role)
            found = (ref.asset_id, ref.version) in versions if ref else any(asset_id == role for asset_id, _ in versions)
            if not found:
                missing.append(role)
        if missing:
            raise ProfessionalError(422, "MISSING_INPUT", "缺少专业必需资料", missing)
        if len(metadata) != len(request.input_files) or set(metadata) != versions:
            raise ProfessionalError(422, "MISSING_INPUT", "输入资料与摘要清单不一致", ["input_files"])
        # Only the authenticated platform worker can submit a scoped, versioned snapshot.
        approved = {(f.asset_id, f.version): camel_case(f.model_dump())
                    for f in [*request.input_files, *context.output_files]} if context else state.approved_files(project)
        for ref, item in metadata.items():
            source = approved.get(ref)
            if source is None or (source["sha256"], source["byteSize"], source["mediaType"]) != (item.sha256, item.byte_size, item.media_type):
                raise ProfessionalError(422, "MISSING_INPUT", "输入文件不是已登记的受控版本", [item.asset_id])

        manifest = state.read_sample(fixture.manifest)
        output_roles = {row.role: row for row in context.output_roles} if context else {}
        if context and (len(input_roles) != len(context.input_roles) or len(output_roles) != len(context.output_roles)):
            raise ProfessionalError(422, "INVALID_REQUEST", "资料角色重复", ["execution_context"])
        for index, frame in enumerate(manifest["files"], start=1):
            reference = frame["file"]
            slot = reference["assetId"] + "@" + reference["version"]
            role = output_roles.get(f"{slot}#{index}") or output_roles.get(slot) or output_roles.get(reference["assetId"])
            key = (role.asset_id, role.version) if role else (reference["assetId"], reference["version"])
            registered = approved.get(key)
            if role and role.simulation_time:
                frame["simulationTime"] = role.simulation_time.isoformat()
            if not registered:
                raise ProfessionalError(422, "MISSING_INPUT", "本工程未登记算子输出文件", [reference["assetId"]])
            frame["file"] = {name: registered[name] for name in ("assetId", "version", "byteSize", "sha256", "mediaType")}
        # 保留已有项目任务的摘要口径，确保升级后仍可重试受理。
        request_hash = fingerprint(camel_case(request.model_dump(mode="json", exclude_none=True)))
        legacy = {}
        if fixture.task_aliases and run.object_id in fixture.objects and (
            context is None or (context.source_schema == 1 and state.legacy_grant(project, (fixture.service_id, fixture.version)))
        ):
            legacy = fixture.task_aliases
        task_id, result_id = legacy.get(run.run_id, (f"P-{request_hash[:20]}", f"RES-{request_hash[:20]}"))
        manifest.update(taskId=task_id, resultId=context.result_id if context and context.result_id else result_id,
                        objectId=run.object_id)
        with closing(state.db()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            existing = db.execute("SELECT * FROM project_task WHERE project_id = ? AND request_key = ?",
                                  (project, request.request_key)).fetchone()
            if existing is not None:
                if existing["fingerprint"] != request_hash:
                    raise ProfessionalError(409, "IDEMPOTENCY_CONFLICT", "原请求键已用于不同任务")
                return state.view(existing, acceptance=True)
            if db.execute("SELECT 1 FROM project_task WHERE project_id = ? AND task_id = ?", (project, task_id)).fetchone() is not None:
                raise ProfessionalError(409, "VERSION_CONFLICT", "该业务运行号已受理")
            db.execute("INSERT INTO project_task VALUES (?, ?, ?, ?, ?, ?, ?)",
                       (project, request.request_key, request_hash, task_id, run.service_version, state.clock().timestamp(), compact(manifest)))
            row = db.execute("SELECT * FROM project_task WHERE project_id = ? AND task_id = ?", (project, task_id)).fetchone()
            return state.view(row, acceptance=True)

    @app.get(f"{prefix}/tasks/by-request/{{requestKey}}", dependencies=worker)
    def find(requestKey: str, project: ProjectId):
        return state.view(state.lookup(project, "request_key", requestKey))

    @app.get(f"{prefix}/tasks/{{taskId}}", dependencies=worker)
    def task_status(taskId: str, project: ProjectId):
        return state.view(state.lookup(project, "task_id", taskId))

    @app.get(f"{prefix}/tasks/{{taskId}}/results", dependencies=worker)
    def results(taskId: str, project: ProjectId):
        task = state.lookup(project, "task_id", taskId)
        if state.view(task)["status"] != "succeeded":
            raise ProfessionalError(503, "DEPENDENCY_UNAVAILABLE", "专业成果尚未生成")
        return snake_case([json.loads(task["manifest_json"])])

    @app.post(f"{prefix}/knowledge/matches", dependencies=worker)
    def plans(query: PlanQuery, project: ProjectId):
        setup = state.sample_setup(project)
        rows = setup.get("workflows", {}).get("duty", {}).get("referencePlans", ())
        matches = []
        expired = False
        if setup.get("capabilities", {}).get("duty", True):
            workflow = setup.get("workflows", {}).get("duty", {})
            hazard = normalize_hazard(query.hazard, workflow)
            for plan in rows:
                if plan["objectId"] != query.object_id or normalize_hazard(plan["hazard"], workflow) != hazard:
                    continue
                if query.as_of >= datetime.fromisoformat(plan["validUntil"]):
                    expired = True
                elif query.as_of >= datetime.fromisoformat(plan["validFrom"]):
                    matches.append({name: plan[name] for name in ("planId", "version", "clause", "source", "validUntil", "condition")})
        return snake_case({"status": "matched" if matches else "expired" if expired else "noMatch", "items": matches})

    @app.post(f"{prefix}/algorithms/register", status_code=201, dependencies=worker)
    def register(request: AlgorithmRegistration, project: ProjectId):
        selected = (request.service_id, request.service_version)
        if request.implementation and not (
            valid_tabular_registration(request) and request.object_ids
            and len(request.object_ids) == len(set(request.object_ids)) and request.result_metadata
        ):
            raise ProfessionalError(422, "INVALID_REQUEST", "表格算子需要登记输入映射、适用对象和成果空间信息",
                                    ["implementation", "object_ids", "result_metadata", "param_mapping"])
        descriptor = compact(request.model_dump(mode="json", exclude_none=True))
        with closing(state.db()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            existing = db.execute("SELECT descriptor FROM project_algorithm WHERE project_id=? AND service_id=? AND version=?",
                                  (project, *selected)).fetchone()
            if existing is None and state.tabular_fixture(project, selected) and not request.implementation:
                existing = legacy_registration(db, selected)
            if existing is not None and existing["descriptor"] != descriptor:
                raise ProfessionalError(409, "VERSION_CONFLICT", "已有同版本但配置不同的算法")
            db.execute("INSERT OR IGNORE INTO project_algorithm VALUES (?, ?, ?, ?)", (project, *selected, descriptor))
        return {"service_id": request.service_id, "service_version": request.service_version, "status": "registered"}

    @app.post(f"{prefix}/algorithms/{{serviceId}}/invoke-mock", dependencies=worker)
    def invoke_mock(serviceId: str, request: TabularRequest, project: ProjectId):
        with closing(state.db()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            rows = db.execute("SELECT version, descriptor FROM project_algorithm WHERE project_id=? AND service_id=?",
                              (project, serviceId)).fetchall()
            versions = {row["version"]: row for row in rows}
            for selected in BY_SERVICE:
                version = selected[1]
                if selected[0] == serviceId and version not in versions and state.tabular_fixture(project, selected):
                    legacy = legacy_registration(db, selected)
                    if legacy is not None:
                        versions[version] = legacy
            version = request.service_version or (next(iter(versions)) if len(versions) == 1 else None)
            if version not in versions:
                raise ProfessionalError(422, "MISSING_INPUT", "请选择本工程已登记的服务版本", ["service_version"])
            names = (project, serviceId, version)
            descriptor = AlgorithmRegistration.model_validate_json(versions[version]["descriptor"])
            fixture = None if descriptor.implementation else state.tabular_fixture(project, (serviceId, version))
            if not valid_tabular_registration(descriptor) or not (descriptor.implementation or fixture):
                raise ProfessionalError(422, "INVALID_REQUEST", "服务版本未登记表格算子", ["service_version"])
            if request.object_scope not in (fixture.objects if fixture else descriptor.object_ids):
                raise ProfessionalError(422, "MISSING_INPUT", "服务版本未登记该对象", ["object_scope"])
            existing = db.execute("""SELECT * FROM project_tabular WHERE project_id=? AND service_id=?
                                   AND version=? AND request_key=?""", (*names, request.request_key)).fetchone()
            try:
                request_hash = fingerprint(request.model_dump(mode="json", exclude={"service_version"}))
            except ValueError as error:
                raise ProfessionalError(422, "INVALID_REQUEST", "表格输入不能包含非有限数值", ["pre_data", "plugin_data_config"]) from error
            if existing is None and fixture and table_exists(db, "tabular"):
                existing = db.execute("SELECT * FROM tabular WHERE service_id=? AND request_key=?",
                                      (serviceId, request.request_key)).fetchone()
            if existing is not None:
                if existing["fingerprint"] != request_hash:
                    raise ProfessionalError(422, "IDEMPOTENCY_CONFLICT", "原请求键已用于不同表格计算", ["request_key"])
                return snake_case(json.loads(existing["response"]))
            artifact_id = fingerprint([*names, request_hash])[:20]
            answer, artifact = threshold_table(state, descriptor, request, fixture, artifact_id)
            db.execute("INSERT INTO project_tabular VALUES (?, ?, ?, ?, ?, ?, ?)",
                       (*names, request.request_key, request_hash, compact(answer), artifact))
            return snake_case(answer)

    return app


def finite_measurement(value, signed):
    minimum = -sys.float_info.max if signed else 0
    return type(value) in (int, float) and minimum <= value <= sys.float_info.max


def threshold_table(state, descriptor, request, fixture, suffix):
    mapping = descriptor.param_mapping
    output = descriptor.threshold_output
    generic = descriptor.implementation == "numeric_threshold"
    value_field = mapping["value" if generic else "crackWidth"]
    threshold = request.plugin_data_config.get(mapping["threshold" if generic else "maxValue"])
    if (request.plugin_data_config.get("field", value_field if generic else None) != value_field
            or not finite_measurement(threshold, generic) or not request.pre_data):
        raise ProfessionalError(422, "INVALID_REQUEST", "需要已登记的数值字段、有效阈值和输入行", ["plugin_data_config"])
    sample_key = "value" if generic else "crackWidth"
    compare = {"gt": operator.gt, "gte": operator.ge, "lt": operator.lt, "lte": operator.le}
    result = []
    times = set()
    for row in request.pre_data:
        value = row.get(value_field)
        object_id = row.get(mapping["objectId"])
        device_key = mapping.get("deviceCode") if generic else "device_code"
        device = row.get(device_key) if device_key else None
        sampled_at = row.get(mapping["time"] if generic else "time")
        if (not isinstance(object_id, str) or not object_id or (device_key and (not isinstance(device, str) or not device))
                or not finite_measurement(value, generic) or not isinstance(sampled_at, str)):
            raise ProfessionalError(422, "INVALID_REQUEST", "输入行的字段或数值无效", ["pre_data"])
        try:
            instant = datetime.fromisoformat(sampled_at)
            if instant.utcoffset() is None:
                raise ValueError("missing offset")
        except ValueError as error:
            raise ProfessionalError(422, "INVALID_REQUEST", "记录时间缺少有效时区", ["pre_data.time"]) from error
        times.add(instant)
        alert = compare[output.comparison if generic else "gt"](value, threshold)
        if generic:
            item = {"objectId": object_id, "value": value, "alarmStatus": "Alert" if alert else "Normal",
                    "color": output.alert_color if alert else output.normal_color}
            if device_key:
                item["deviceCode"] = device
        else:
            item = {"objectId": object_id, "deviceCode": device, "crackWidth": value, "alarmStatus": "High" if alert else "Normal",
                    "color": "#D93026" if alert else "#1E8E3E",
                    "alarmReason": f"Value {value:.2f} exceeds maxValue {threshold:.2f}" if alert else ""}
        result.append(item)
    if len(times) != 1 or len({row["objectId"] for row in result}) != len(result):
        raise ProfessionalError(422, "INVALID_REQUEST", "表格须为同一时刻且测点编号不得重复", ["pre_data"])

    sampled_at = times.pop()
    alarm_count = sum(row["alarmStatus"] != "Normal" for row in result)
    if fixture:
        manifest = state.read_sample(fixture.manifest)
        template = state.read_sample(fixture.tabular_template)
        if (threshold == template["rule"]["maxValue"] and sampled_at == datetime.fromisoformat(template["sampledAt"])
                and result == template["items"]):
            artifact = (state.sample_dir / fixture.tabular_template).read_bytes()
            return {"task_id": manifest["taskId"], "alarm_count": alarm_count, "manifest": manifest}, artifact
        metadata = {name: manifest[name] for name in ("modelVersion", "gridVersion", "spatialRef", "verticalDatum", "unit")}
    else:
        metadata = camel_case(descriptor.result_metadata.model_dump())
    rule = ({"field": sample_key, "threshold": threshold, "comparison": output.comparison, "unit": metadata["unit"]}
            if generic else {"field": sample_key, "maxValue": threshold, "unit": metadata["unit"]})
    artifact = compact({"serviceId": descriptor.service_id, "serviceVersion": descriptor.service_version,
                        "items": result, "rule": rule,
                        "sampledAt": sampled_at.isoformat()}).encode()
    manifest = {**metadata, "resultId": f"RES-{suffix}", "taskId": f"MK-{suffix}", "objectId": request.object_scope,
                "quantity": output.quantity if generic else "crackWidthAlarm", "indexKind": "twin_metric",
                "index": {"objectKey": "objectId", "valueKey": sample_key} if generic else {"objectKey": "objectId"},
                "files": [{"simulationTime": sampled_at.isoformat(),
                           "file": {"assetId": f"METRIC-{suffix}" if generic else f"CRACK-{suffix}", "version": "1", "byteSize": len(artifact),
                                    "sha256": hashlib.sha256(artifact).hexdigest(), "mediaType": "application/json"}}]}
    return {"task_id": manifest["taskId"], "alarm_count": alarm_count, "manifest": manifest}, artifact


app = create_app()
