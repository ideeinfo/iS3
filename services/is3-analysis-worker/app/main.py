"""固定端计算服务及官方案例兼容入口。"""

from base64 import b64decode
from collections import deque
import hmac
import json
import os
from pathlib import Path
import shutil
from threading import Lock
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from fastapi import Depends, FastAPI, HTTPException
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, ConfigDict, Field

from .operators import InvalidInput, OPERATORS


DATA_LIMIT = 2 * 1024 * 1024
RESULT_LIMIT = 4 * 1024 * 1024
READ_TIMEOUT = 15
CGROUP = Path("/sys/fs/cgroup")


class Job(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True)
    job_id: str = Field(alias="jobId", min_length=1, max_length=160)
    project_id: str = Field(alias="projectId", min_length=1, max_length=40)
    operator_id: str = Field(alias="operatorId", min_length=1, max_length=80)
    version: str = Field(min_length=1, max_length=64)
    profile_id: str | None = Field(alias="profileId", default=None, max_length=100)
    data: str = Field(max_length=4 * ((DATA_LIMIT + 2)//3))
    parameters: dict


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, message, headers, new_url):
        return None


def profiles(source):
    entries = {}
    for profile in json.loads(source or "[]"):
        key = profile["profileId"]
        endpoint = urlsplit(profile["endpoint"])
        if (not key or key in entries or profile.get("transport") not in ("http", "docker")
            or endpoint.scheme not in ("http", "https") or not endpoint.hostname or endpoint.username is not None
            or endpoint.fragment or endpoint.scheme == "http" and not profile.get("internal")):
            raise ValueError("求解器执行配置无效")
        entries[key] = profile
    return entries


def governed_solver(profile, job):
    payload = json.dumps(job.model_dump(by_alias=True, exclude={"profile_id"}), ensure_ascii=False, separators=(",",":")).encode()
    headers = {"Content-Type":"application/json","Accept":"application/json","Idempotency-Key":job.job_id}
    if profile.get("token"):
        headers["Authorization"] = "Bearer " + profile["token"]
    message = Request(profile["endpoint"],data=payload,headers=headers,method="POST")
    try:
        with build_opener(NoRedirect()).open(message,timeout=READ_TIMEOUT) as connection:
            result = connection.read(RESULT_LIMIT+1)
            if len(result)>RESULT_LIMIT:
                raise InvalidInput("外部求解器结果超过 4 MiB")
            content = json.loads(result)
            if not isinstance(content,dict):
                raise InvalidInput("外部求解器须返回 JSON 对象")
        return content
    except HTTPError as response:
        code = response.code
        response.close()
        if code in (429, 502, 503, 504):
            raise HTTPException(503, "求解器暂时不可用") from None
        raise InvalidInput("求解器拒绝该参数或输入资料") from None
    except (URLError, TimeoutError):
        raise HTTPException(503,"求解器连接暂时不可用") from None
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise InvalidInput("外部求解器未返回有效的 UTF-8 JSON") from None


def read_number(file):
    try:
        return int(file.read_text().strip())
    except (OSError, ValueError):
        return None


def cpu_usage():
    try:
        values = dict(row.split() for row in (CGROUP/"cpu.stat").read_text().splitlines())
        return int(values["usage_usec"])
    except (OSError, KeyError, ValueError):
        return time.process_time_ns()//1000


def cpu_capacity():
    try:
        quota,period = (CGROUP/"cpu.max").read_text().split()
        if quota != "max":
            return int(quota)/int(period)
    except (OSError, ValueError):
        pass
    return os.cpu_count() or 1


class Measurements:
    def __init__(self):
        self.usage = cpu_usage()
        self.touched = time.monotonic()
        self.running = 0
        self.lock = Lock()
        self.recent = deque()

    def start(self):
        with self.lock:
            if self.running >= 2:
                raise HTTPException(503,"计算节点正在处理现有任务")
            self.running += 1

    def finish(self):
        with self.lock:
            self.running -= 1
            self.recent.append(time.monotonic())
            self._trim()

    def _trim(self):
        cutoff = time.monotonic()-3600
        while self.recent and self.recent[0] < cutoff:
            self.recent.popleft()

    def status(self):
        disk = shutil.disk_usage(os.getenv("IS3_PRO_STATE_DIR","/tmp"))
        with self.lock:
            current,used = time.monotonic(),cpu_usage()
            elapsed = max(current-self.touched,0.001)
            capacity = cpu_capacity()
            cpu = min(100, max(0,100*(used-self.usage)/(elapsed*1e6*capacity)))
            self.touched,self.usage = current,used
            self._trim()
            return {"name":"is3-analysis-worker","status":"healthy","cpuPercent":round(cpu,2),"cpuCapacity":capacity,
                    "memoryBytes":read_number(CGROUP/"memory.current"),"memoryLimitBytes":read_number(CGROUP/"memory.max"),
                    "diskFreeBytes":disk.free,"diskTotalBytes":disk.total,"running":self.running,
                    "finishedLastHour":len(self.recent)}


def create_app(token=None, solver_profiles=None, legacy=None):
    service = FastAPI(title="iS3 工程计算节点", docs_url=None, redoc_url=None, openapi_url=None)
    worker_token = token if token is not None else os.getenv("IS3_ANALYSIS_WORKER_TOKEN","")
    routes = profiles(solver_profiles if solver_profiles is not None else os.getenv("IS3_SOLVER_PROFILES","[]"))
    telemetry = Measurements()
    auth = HTTPBearer(auto_error=False)

    def authenticated(auth_header: HTTPAuthorizationCredentials | None = Depends(auth)):
        if not worker_token or auth_header is None or not hmac.compare_digest(auth_header.credentials.encode(), worker_token.encode()):
            raise HTTPException(401,"计算节点需要有效的服务认证")

    @service.get("/health/ready")
    def ready():
        if not worker_token:
            raise HTTPException(503, "尚未设置计算节点服务令牌")
        return {"status": "ready"}

    @service.get("/internal/analysis/v1/status",dependencies=[Depends(authenticated)])
    def status():
        return telemetry.status()

    @service.get("/internal/analysis/v1/profiles",dependencies=[Depends(authenticated)])
    def configured_profiles():
        return [{"profileId":key,"transport":row["transport"],"label":row.get("label",key)}
                for key,row in sorted(routes.items())]

    @service.post("/internal/analysis/v1/run",dependencies=[Depends(authenticated)])
    def run(job:Job):
        try:
            data=b64decode(job.data,validate=True)
        except ValueError:
            raise HTTPException(422,"输入文件的传输编码无效") from None
        if not data or len(data)>DATA_LIMIT:
            raise HTTPException(422,"输入文件为空或超过 2 MiB")
        operator=OPERATORS.get(job.operator_id)
        profile=routes.get(job.profile_id) if job.profile_id else None
        if profile is None and (operator is None or job.version!="1" or job.profile_id):
            raise HTTPException(422,"算子版本或执行配置未登记")
        telemetry.start()
        try:
            result=governed_solver(profile,job) if profile is not None else operator(data,job.parameters)
            if len(json.dumps(result,ensure_ascii=False,allow_nan=False).encode())>RESULT_LIMIT:
                raise InvalidInput("结果超过 4 MiB")
            return result
        except InvalidInput as invalid:
            raise HTTPException(422,str(invalid)) from None
        except (ValueError,TypeError):
            raise HTTPException(422,"算子输入或结果格式无效") from None
        finally:
            telemetry.finish()

    if legacy is not None:
        service.mount("/",legacy)
    return service


def app_instance():
    if os.getenv("IS3_ANALYSIS_COMPATIBILITY","false").lower() == "true":
        from compatibility.main import app as legacy
        return create_app(legacy=legacy)
    return create_app()


app=app_instance()
