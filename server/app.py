"""Central inspection service: PostgreSQL metadata + durable, verified photos."""
from contextlib import asynccontextmanager
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import re
import io
import json
import logging
import os
from pathlib import Path
import tempfile
from typing import Annotated
import uuid
import warnings

from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request, Response
from fastapi.concurrency import run_in_threadpool
from fastapi.exception_handlers import request_validation_exception_handler
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.staticfiles import StaticFiles
from PIL import Image, UnidentifiedImageError
import psycopg
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb
from pydantic import ValidationError, WrapValidator

from .access import Access, Progress, require_active, validate_session, visible
from .models import Asset, DispatchRequest, Report, ReportSnapshot, Step, TaskReturn, Template

DispatchBody = Annotated[DispatchRequest, WrapValidator(DispatchRequest.decode_for_lookup)]
ReportBody = Annotated[ReportSnapshot, WrapValidator(ReportSnapshot.decode_for_lookup)]

ROOT = Path(__file__).resolve().parent.parent
Image.MAX_IMAGE_PIXELS = 40_000_000
log = logging.getLogger(__name__)


@dataclass(frozen=True)
class Settings:
    database_url: str
    photo_root: Path
    admin_token: str
    device_token: str
    device_id: str = "phone-01"
    managed_only: bool = False

    @classmethod
    def from_env(cls):
        return cls(os.environ["DATABASE_URL"], Path(os.environ.get("PHOTO_ROOT", "/data/photos")),
                   os.environ["ADMIN_TOKEN"], os.environ["DEVICE_TOKEN"], os.environ.get("DEVICE_ID", "phone-01"),
                   os.environ.get("INSPECTION_MANAGED", "0") != "0")


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()


def create_app(settings: Settings | None = None):
    settings = settings or Settings.from_env()
    if min(len(settings.admin_token), len(settings.device_token)) < 32 or settings.admin_token == settings.device_token:
        raise ValueError("管理员和终端必须使用不同的随机令牌（至少 32 字符）")

    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}", settings.device_id) or settings.device_id == "admin":
        raise ValueError("终端编号无效或与管理员冲突")

    def db():
        return psycopg.connect(settings.database_url, row_factory=dict_row, connect_timeout=5)

    @asynccontextmanager
    async def lifespan(_app):
        settings.photo_root.mkdir(parents=True, exist_ok=True)
        with db() as conn:
            conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(current_schema(),2))")
            conn.execute((ROOT / "server/schema.sql").read_text())
            catalog = json.loads((ROOT / "seed/building4-catalog.json").read_text())
            cabinet = json.loads((ROOT / "seed/inspection-template.json").read_text())
            basics = json.loads((ROOT / "seed/assets.json").read_text())
            cabinet.pop("schemaVersion", None)
            cabinet["assetIds"] = [a["id"] for a in basics["assets"]]
            for kind, entries in [("template", [cabinet] + catalog["templates"]), ("asset", basics["assets"] + catalog["assets"])]:
                for entry in entries:
                    conn.execute("INSERT INTO catalog(kind,id,payload) VALUES(%s,%s,%s) ON CONFLICT DO NOTHING", (kind, entry["id"], Jsonb(entry)))
        yield

    app = FastAPI(title="巡检服务器", version="1.0.0", lifespan=lifespan,
                  docs_url=None, redoc_url=None, openapi_url=None)

    access = Access(settings, db)
    principal = access.identify

    def admin(actor=Depends(principal)):
        if not actor.administrator:
            raise HTTPException(403, "需要管理员权限")
        return actor

    def device(actor=Depends(principal)):
        if actor.administrator:
            raise HTTPException(403, "请使用终端令牌")
        return actor

    @app.middleware("http")
    async def limits(request, call_next):
        # Bound chunked requests as well as Content-Length before JSON decoding.
        if request.method in {"POST", "PUT"}:
            limit = 10 * 1024 * 1024 if request.method == "PUT" and "/photos/" in request.url.path else 2 * 1024 * 1024
            body = bytearray()
            async for chunk in request.stream():
                if len(body) + len(chunk) > limit:
                    return JSONResponse({"detail": "请求超过大小限制"}, status_code=413)
                body.extend(chunk)
            request._body = bytes(body)
        response = await call_next(request)
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["Cache-Control"] = "no-store"
        response.headers["Referrer-Policy"] = "no-referrer"
        response.headers["Content-Security-Policy"] = "default-src 'self'; img-src 'self' blob:; style-src 'self'; script-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
        return response

    @app.exception_handler(RequestValidationError)
    async def invalid_input(request, error):
        # A malformed sign-in body may still contain a working code or credential.
        if request.url.path.rstrip("/") == "/api/inspection/sessions":
            return JSONResponse({"detail": "请核对终端编号和八位登录码"}, status_code=422)
        return await request_validation_exception_handler(request, error)

    @app.exception_handler(psycopg.OperationalError)
    async def unavailable(_request, _error):
        log.error("Database unavailable")
        return JSONResponse({"detail": "数据库暂不可用，请重试"}, status_code=503)

    def audit(conn, actor, task_id, action):
        conn.execute("INSERT INTO audit_events(actor,task_id,action) VALUES(%s,%s,%s)", (actor.label, task_id, action))

    access.routes(app, admin, audit)

    def owned_report(conn, task_id, actor, lock=False):
        validate_session(conn, actor, lock=lock)
        row = conn.execute("""SELECT r.*,t.employee_id FROM reports r LEFT JOIN tasks t ON t.id=r.task_id
                           WHERE r.task_id=%s""" + (" FOR UPDATE OF r" if lock else ""), (task_id,)).fetchone()
        if not row or not visible(actor, row):
            raise HTTPException(404, "报告不存在")
        return row

    def receipt(conn, task_id):
        row = conn.execute("SELECT task_id,state,received_at,finalized_at FROM reports WHERE task_id=%s", (task_id,)).fetchone()
        row["missingPhotoIds"] = [p["photo_id"] for p in conn.execute("SELECT photo_id FROM photos WHERE task_id=%s AND uploaded_at IS NULL ORDER BY photo_id", (task_id,))]
        return row

    @app.get("/healthz")
    def health():
        with db() as conn:
            conn.execute("SELECT 1")
        return {"status": "ok"}

    @app.get("/api/inspection/catalog")
    def catalog(_actor=Depends(admin)):
        with db() as conn:
            rows = conn.execute("SELECT kind,payload FROM catalog ORDER BY id").fetchall()
        return {"templates": [r["payload"] for r in rows if r["kind"] == "template"],
                "assets": [r["payload"] for r in rows if r["kind"] == "asset"], "deviceId": settings.device_id}

    @app.post("/api/inspection/tasks")
    def dispatch(body: DispatchBody, response: Response, actor=Depends(admin)):
        personal = body.deviceId != settings.device_id
        if settings.managed_only and not personal:
            raise HTTPException(422, "请选择已登记的员工终端")
        with db() as conn:
            conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,0))", (body.deviceId,))
            # File imports and server dispatch share an ID namespace, including in races.
            conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,1))", (body.taskId,))
            original = conn.execute("SELECT * FROM tasks WHERE id=%s", (body.taskId,)).fetchone()
            request_data = body.model_dump(mode="json")
            if original and original["status"] == "returned":
                raise HTTPException(409, "该任务已退回，重新下发请使用新的任务编号")
            if original and original["request"] == request_data:
                return original["envelope"]
            if body._strict_errors:
                raise HTTPException(422, body._strict_errors)
            if original:
                raise HTTPException(409, "同一任务编号的下发内容不一致")
            if conn.execute("SELECT 1 FROM reports WHERE task_id=%s", (body.taskId,)).fetchone():
                raise HTTPException(409, "任务编号已被离线报告占用")
            if personal and require_active(conn, body.assignee.id, body.deviceId) != body.assignee.name:
                raise HTTPException(422, "员工姓名与登记编号不匹配")
            if conn.execute("SELECT 1 FROM tasks WHERE device_id=%s AND status IN ('queued','received')", (body.deviceId,)).fetchone():
                raise HTTPException(409, "终端已有未完成任务")
            template_row = conn.execute("SELECT payload FROM catalog WHERE kind='template' AND id=%s", (body.templateId,)).fetchone()
            asset_row = conn.execute("SELECT payload FROM catalog WHERE kind='asset' AND id=%s", (body.assetId,)).fetchone()
            if not template_row or not asset_row:
                raise HTTPException(422, "模板或设备不存在")
            template_data = template_row["payload"].copy()
            steps = [Step.model_validate(s).model_dump(mode="json", exclude_none=True) for s in template_data.pop("steps")]
            template = Template.model_validate(template_data)
            asset_data = asset_row["payload"].copy()
            asset_data.pop("type", None)
            asset = Asset.model_validate(asset_data)
            if template.assetIds and asset.id not in template.assetIds:
                raise HTTPException(422, "设备不属于所选模板")
            if template.timeSlots and (body.schedule is None or body.schedule.timeSlot not in template.timeSlots):
                raise HTTPException(422, "请选择模板规定的巡检时段")
            # Validate new assignments only. Retries and old snapshots retain the original payload.
            if not body.assignee.name.strip():
                raise HTTPException(422, "请填写执行人姓名")
            if body.schedule and not body.schedule.valid_slot_and_shift():
                raise HTTPException(422, "请选择白班或夜班并填写 HH:mm 巡检时段")
            payload = {"template": template.model_dump(mode="json", exclude_none=True), "asset": asset.model_dump(),
                       "assignee": body.assignee.model_dump(), "steps": steps}
            if body.schedule:
                payload["schedule"] = body.schedule.model_dump(mode="json", exclude_none=True)
            envelope = {"type": "task.dispatch", "version": 1, "messageId": str(uuid.uuid4()),
                        "commandId": f"cmd-dispatch-{body.taskId}", "taskId": body.taskId,
                        "sentAt": datetime.now(timezone.utc).isoformat(), "deviceId": body.deviceId, "payload": payload}
            conn.execute("INSERT INTO tasks(id,device_id,employee_id,request,envelope) VALUES(%s,%s,%s,%s,%s)",
                         (body.taskId, body.deviceId, body.assignee.id if personal else None, Jsonb(request_data), Jsonb(envelope)))
            audit(conn, actor, body.taskId, "task.dispatched")
            response.status_code = 201
            return envelope

    @app.get("/api/inspection/tasks")
    def tasks(_actor=Depends(admin), limit: int = Query(100, ge=1, le=200), offset: int = Query(0, ge=0)):
        with db() as conn:
            return conn.execute("""SELECT id,device_id,employee_id,status,created_at,received_at,completed_at,
                 completed_steps,progress_at,return_requested_at,return_requested_by,requested_reason,
                 return_rejected_at,rejection_reason,returned_at,returned_by,return_reason,envelope
                 FROM tasks ORDER BY created_at DESC LIMIT %s OFFSET %s""", (limit, offset)).fetchall()

    @app.get("/api/inspection/tasks/next")
    def next_task(actor=Depends(device)):
        # Keep returning the same task until its full report is archived.
        # A lost response or phone restart must not consume a queued task.
        with db() as conn:
            validate_session(conn, actor)
            task = conn.execute("""SELECT envelope FROM tasks WHERE device_id=%s
                AND employee_id IS NOT DISTINCT FROM %s AND status IN ('queued','received')
                ORDER BY created_at LIMIT 1""", (actor.device, actor.employee)).fetchone()
        return task["envelope"] if task else Response(status_code=204)

    @app.post("/api/inspection/tasks/{task_id}/ack")
    def ack(task_id: str, actor=Depends(device)):
        with db() as conn:
            task = task_receipt(conn, task_id, actor, lock=True)
            if task["status"] == "returned":
                raise HTTPException(409, "任务已退回")
            if task["status"] == "queued":
                conn.execute("UPDATE tasks SET status='received',received_at=now() WHERE id=%s", (task_id,))
                audit(conn, actor, task_id, "task.received")
        return {"accepted": True}

    def task_receipt(conn, task_id, actor, *, lock=False):
        validate_session(conn, actor)
        task = conn.execute("""SELECT id,device_id,employee_id,status,returned_at,returned_by,return_reason,
                               return_requested_at,return_requested_by,requested_reason,return_rejected_at,
                               rejection_reason,completed_steps,progress_at FROM tasks WHERE id=%s"""
                            + (" FOR UPDATE" if lock else ""), (task_id,)).fetchone()
        if not task or not visible(actor, task):
            raise HTTPException(404, "任务不存在")
        return task

    @app.get("/api/inspection/tasks/{task_id}/status")
    def task_status(task_id: str, actor=Depends(principal)):
        with db() as conn:
            return task_receipt(conn, task_id, actor)

    @app.post("/api/inspection/tasks/{task_id}/progress")
    def progress(task_id: str, body: Progress, actor=Depends(device)):
        with db() as conn:
            task = task_receipt(conn, task_id, actor, lock=True)
            if task["status"] != "received":
                raise HTTPException(409, "请先领取仍在执行的任务")
            steps = conn.execute("SELECT envelope->'payload'->'steps' AS steps FROM tasks WHERE id=%s",
                                 (task_id,)).fetchone()["steps"]
            n = body.completedSteps
            if n > len(steps) or (steps[n-1]["id"] if n else None) != body.lastStepId:
                raise HTTPException(422, "进度与任务步骤不符")
            # Delayed retries never roll back progress. No terminal decision here.
            if n > task["completed_steps"]:
                conn.execute("UPDATE tasks SET completed_steps=%s,progress_at=now() WHERE id=%s", (n, task_id))
                audit(conn, actor, task_id, f"progress:{n}")
            return task_receipt(conn, task_id, actor)

    @app.post("/api/inspection/tasks/{task_id}/return-request")
    def request_return(task_id: str, body: TaskReturn, actor=Depends(device)):
        with db() as conn:
            task = task_receipt(conn, task_id, actor, lock=True)
            if task["status"] not in ("queued", "received"):
                raise HTTPException(409, "任务已结束")
            if not task["return_requested_at"] or task["return_rejected_at"]:
                conn.execute("""UPDATE tasks SET return_requested_at=now(),return_requested_by=%s,
                                requested_reason=%s,return_rejected_at=NULL,rejection_reason=NULL WHERE id=%s""",
                             (actor.label, body.reason, task_id))
                audit(conn, actor, task_id, "task.return_requested")
            return task_receipt(conn, task_id, actor)

    @app.post("/api/inspection/tasks/{task_id}/reject-return")
    def reject_return(task_id: str, body: TaskReturn, actor=Depends(admin)):
        with db() as conn:
            task = task_receipt(conn, task_id, actor, lock=True)
            if task["status"] not in ("queued", "received") or not task["return_requested_at"]:
                raise HTTPException(409, "没有待处理的申请")
            if not task["return_rejected_at"]:
                conn.execute("UPDATE tasks SET return_rejected_at=now(),rejection_reason=%s WHERE id=%s",
                             (body.reason, task_id))
                audit(conn, actor, task_id, "task.return_rejected")
            return task_receipt(conn, task_id, actor)

    @app.post("/api/inspection/tasks/{task_id}/return")
    def return_task(task_id: str, body: TaskReturn, actor=Depends(principal)):
        with db() as conn:
            if actor.employee:
                raise HTTPException(403, "员工只能申请退回，需管理员确认")
            # Use the same lock order as dispatch. Serialize against the first
            # report, each photo and finalization, also before a report exists.
            conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,0))", (task_receipt(conn, task_id, actor)["device_id"],))
            conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,1))", (task_id,))
            task = task_receipt(conn, task_id, actor, lock=True)
            if task["status"] == "returned":
                return task  # A lost response must not change attribution or release a different task.
            report = conn.execute("SELECT device_id,state FROM reports WHERE task_id=%s FOR UPDATE", (task_id,)).fetchone()
            if task["status"] == "completed" or (report and report["state"] == "complete"):
                raise HTTPException(409, "任务已归档，不能退回")
            if report and report["device_id"] != task["device_id"]:
                raise HTTPException(409, "任务和报告的终端不匹配")
            conn.execute("""UPDATE tasks SET status='returned',returned_at=now(),returned_by=%s,return_reason=%s
                            WHERE id=%s""", (actor.label, body.reason, task_id))
            if report:
                conn.execute("UPDATE reports SET state='returned' WHERE task_id=%s", (task_id,))
            audit(conn, actor, task_id, "task.returned")
            return task_receipt(conn, task_id, actor)

    def check_import_catalog(conn, data):
        # No server assignment: protect registered rules on first import, without
        # binding historical retries or independent v1 templates to today's catalog.
        template, asset = data["template"], data["asset"]
        registered = conn.execute("""SELECT t.payload AS template, a.payload AS asset FROM catalog t
            LEFT JOIN catalog a ON a.kind='asset' AND a.id=%s
            WHERE t.kind='template' AND t.id=%s""", (asset["id"], template["id"])).fetchone()
        if not registered:
            if template.get("source"):
                raise HTTPException(422, "未登记的源表模板")
            return
        source = registered["template"]
        if template.get("category") != source.get("category") or template.get("source") != source.get("source"):
            raise HTTPException(422, "源表或巡检类别与目录不符")
        if (asset["id"] not in source["assetIds"] or not registered["asset"]
                or any(registered["asset"].get(k) != v for k, v in asset.items())):
            raise HTTPException(422, "设备名称、位置或资产码与模板目录不符")
        # An offline report can be scoped to the one asset it documents. Older
        # cabinet exports had no asset list. Neither format can broaden the catalog.
        scope = template["assetIds"]
        unscoped_cabinet = not scope and template["id"] == "template-cabinet-inspection"
        if not unscoped_cabinet and scope not in (source["assetIds"], [asset["id"]]):
            raise HTTPException(422, "设备范围与模板目录不符")
        if template["timeSlots"] != source.get("timeSlots", []):
            raise HTTPException(422, "巡检时段与模板目录不符")
        original = {step["id"]: Step.model_validate(step) for step in source["steps"]}
        issued = [Step.model_validate(s["step"]) for s in data["steps"]]
        revised = template["version"] > source["version"]
        if template["version"] < source["version"] or (not revised and [s.id for s in issued] != list(original)):
            raise HTTPException(422, "模板版本或步骤顺序与目录不符")
        for step in issued:
            ref = original.get(step.id)
            if ref is None:
                if not revised or step.type != "photo_check" or step.fields:
                    raise HTTPException(422, "新增步骤不能更改源表读数")
                continue
            # v1 can represent an absent unit as the empty string.
            for field in step.fields + ref.fields:
                field.unit = field.unit or ""
            if (step.type != ref.type or step.fields != ref.fields
                    or step.requirements.minPhotos < ref.requirements.minPhotos
                    or (not revised and ref.requirements.resultRequired and not step.requirements.resultRequired)):
                raise HTTPException(422, "检查项、阈值或证据要求与目录不符")

    def check_dispatch_snapshot(conn, data, actor, *, first_receipt=False):
        task = conn.execute("SELECT device_id,employee_id,envelope FROM tasks WHERE id=%s", (data["taskId"],)).fetchone()
        if not task:
            if first_receipt:
                check_import_catalog(conn, data)
            return
        if not visible(actor, task):
            raise HTTPException(403, "任务不属于该终端")
        snapshot = task["envelope"]["payload"]
        if (any(data.get(k) != snapshot.get(k) for k in ("template", "asset", "assignee", "schedule"))
                or [s["step"] for s in data["steps"]] != snapshot["steps"]):
            raise HTTPException(409, "报告与服务器下发的任务快照不一致")

    @app.post("/api/inspection/reports")
    def receive_report(body: ReportBody, response: Response, idempotency_key: str = Header(default=""), actor=Depends(device)):
        if idempotency_key != body.taskId:
            raise HTTPException(422, "Idempotency-Key 必须等于 taskId")
        data = body.model_dump(mode="json", exclude_none=True)
        digest = hashlib.sha256(canonical(data)).hexdigest()
        with db() as conn:
            conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,1))", (body.taskId,))
            if actor.employee:
                assignment = task_receipt(conn, body.taskId, actor, lock=True)
                if assignment["status"] == "queued":
                    raise HTTPException(409, "任务尚未确认领取")
            else:
                assignment = conn.execute("SELECT status,employee_id,device_id FROM tasks WHERE id=%s",
                                          (body.taskId,)).fetchone()
                if assignment and assignment["employee_id"] is not None:
                    raise HTTPException(403, "任务不属于该终端")
            if assignment and assignment["status"] == "returned":
                raise HTTPException(409, "任务已退回，不再接收报告")
            previous = conn.execute("SELECT * FROM reports WHERE task_id=%s", (body.taskId,)).fetchone()
            if previous and previous["device_id"] == actor.device and previous["digest"] == digest:
                return receipt(conn, body.taskId)
            if body._strict_errors:
                raise HTTPException(422, body._strict_errors)
            if previous:
                raise HTTPException(409, "同一任务编号已收到不同报告")
            # A matching receipt was already validated on its original server version.
            # Enforce current evidence rules on every new insertion, including file imports.
            check_dispatch_snapshot(conn, data, actor, first_receipt=True)
            try:
                Report.model_validate(data)
            except ValidationError as exc:
                raise HTTPException(422, exc.errors(include_input=False, include_context=False, include_url=False)) from None
            conn.execute("INSERT INTO reports(task_id,device_id,payload,digest) VALUES(%s,%s,%s,%s)", (body.taskId, actor.device, Jsonb(data), digest))
            for item in body.steps:
                for photo in item.photos:
                    conn.execute("INSERT INTO photos(task_id,photo_id,step_id,metadata) VALUES(%s,%s,%s,%s)", (body.taskId, photo.photoId, photo.stepId, Jsonb(photo.model_dump())))
            audit(conn, actor, body.taskId, "report.received")
            response.status_code = 201
            return receipt(conn, body.taskId)

    def save_photo(task_id, photo_id, actor, data, content_type):
        with db() as conn:
            report = owned_report(conn, task_id, actor, lock=True)
            if report["state"] == "returned":
                raise HTTPException(409, "任务已退回，不再接收照片")
            row = conn.execute("SELECT * FROM photos WHERE task_id=%s AND photo_id=%s", (task_id, photo_id)).fetchone()
            if not row:
                raise HTTPException(404, "报告未声明该照片")
            meta = row["metadata"]
            digest = hashlib.sha256(data).hexdigest()
            if len(data) != meta["sizeBytes"] or digest != meta["sha256"].lower():
                raise HTTPException(422, "照片大小或 SHA-256 校验失败")
            if content_type != meta["mimeType"]:
                raise HTTPException(422, "照片 Content-Type 不匹配")
            try:
                with warnings.catch_warnings():
                    warnings.simplefilter("error", Image.DecompressionBombWarning)
                    with Image.open(io.BytesIO(data)) as picture:
                        if Image.MIME.get(picture.format) != meta["mimeType"] or picture.size != (meta["width"], meta["height"]):
                            raise HTTPException(422, "实际图片格式或尺寸不匹配")
                        picture.verify()
                    with Image.open(io.BytesIO(data)) as picture:
                        picture.load()
            except (UnidentifiedImageError, OSError, ValueError, Image.DecompressionBombError, Image.DecompressionBombWarning):
                raise HTTPException(422, "图片无法安全解码") from None
            # Immutable, content-addressed path; client filenames are never filesystem paths.
            key = f"{digest[:2]}/{digest}"
            destination = settings.photo_root / key
            destination.parent.mkdir(parents=True, exist_ok=True)
            with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as tmp:
                temp_path = Path(tmp.name)
                try:
                    tmp.write(data)
                    tmp.flush()
                    os.fsync(tmp.fileno())
                    os.replace(temp_path, destination)
                    directory_fd = os.open(destination.parent, os.O_DIRECTORY)
                    try:
                        os.fsync(directory_fd)
                    finally:
                        os.close(directory_fd)
                finally:
                    temp_path.unlink(missing_ok=True)
            if row["uploaded_at"] is None:
                conn.execute("UPDATE photos SET storage_key=%s,uploaded_at=now() WHERE task_id=%s AND photo_id=%s", (key, task_id, photo_id))
                audit(conn, actor, task_id, "photo.stored:" + photo_id)
            return {"photoId": photo_id, "sha256": digest, "stored": True}

    @app.put("/api/inspection/reports/{task_id}/photos/{photo_id}")
    async def upload_photo(task_id: str, photo_id: str, request: Request, actor=Depends(device)):
        data = await request.body()
        return await run_in_threadpool(save_photo, task_id, photo_id, actor, data, request.headers.get("content-type", "").split(";")[0])

    def verified_photo(row):
        meta = row["metadata"]
        digest = meta["sha256"].lower()
        if row["storage_key"] != f"{digest[:2]}/{digest}":
            raise HTTPException(503, "照片存储记录不匹配，需重新上传")
        try:
            with (settings.photo_root / row["storage_key"]).open("rb") as file:
                data = file.read(meta["sizeBytes"] + 1)
        except OSError:
            raise HTTPException(503, "照片文件不可用，需重新上传") from None
        if len(data) != meta["sizeBytes"] or hashlib.sha256(data).hexdigest() != digest:
            raise HTTPException(503, "照片文件校验失败，需重新上传")
        return data

    @app.post("/api/inspection/reports/{task_id}/finalize")
    def finalize(task_id: str, actor=Depends(device)):
        with db() as conn:
            conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,1))", (task_id,))
            if actor.employee:
                task = task_receipt(conn, task_id, actor, lock=True)
                if task["return_requested_at"] and not task["return_rejected_at"] and task["status"] == "received":
                    raise HTTPException(409, "退单申请待管理员审批")
            row = owned_report(conn, task_id, actor, lock=True)
            if row["state"] == "returned":
                raise HTTPException(409, "任务已退回，无法归档")
            missing = receipt(conn, task_id)["missingPhotoIds"]
            if missing:
                raise HTTPException(409, {"message": "照片尚未全部上传", "missingPhotoIds": missing})
            for photo in conn.execute("SELECT storage_key,metadata FROM photos WHERE task_id=%s", (task_id,)):
                verified_photo(photo)
            if row["state"] != "complete":
                # Detect ID collisions that predate the shared dispatch/import lock.
                check_dispatch_snapshot(conn, row["payload"], actor)
                conn.execute("UPDATE reports SET state='complete',finalized_at=now() WHERE task_id=%s", (task_id,))
                conn.execute("UPDATE tasks SET status='completed',completed_at=now(),completed_steps=jsonb_array_length(envelope->'payload'->'steps') WHERE id=%s", (task_id,))
                audit(conn, actor, task_id, "report.finalized")
            return receipt(conn, task_id)

    @app.get("/api/inspection/reports")
    def reports(_actor=Depends(admin), limit: int = Query(100, ge=1, le=200), offset: int = Query(0, ge=0)):
        with db() as conn:
            return conn.execute("""SELECT task_id,device_id,state,received_at,finalized_at,
                payload->'template' AS template,payload->'asset' AS asset,payload->'assignee' AS assignee,
                payload->'flaggedStepCount' AS flagged_step_count,
                (SELECT count(*) FROM photos p WHERE p.task_id=r.task_id) AS photo_count,
                (SELECT count(*) FROM photos p WHERE p.task_id=r.task_id AND uploaded_at IS NOT NULL) AS uploaded_photo_count
                FROM reports r ORDER BY received_at DESC LIMIT %s OFFSET %s""", (limit, offset)).fetchall()

    @app.get("/api/inspection/reports/{task_id}")
    def report_detail(task_id: str, actor=Depends(principal)):
        with db() as conn:
            # Bind state, missing photos and audit history to one committed snapshot.
            conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            row = owned_report(conn, task_id, actor)
            return {**receipt(conn, task_id), "report": row["payload"], "events": conn.execute("SELECT actor,action,occurred_at FROM audit_events WHERE task_id=%s ORDER BY id", (task_id,)).fetchall()}

    @app.get("/api/inspection/reports/{task_id}/photos/{photo_id}")
    def download_photo(task_id: str, photo_id: str, actor=Depends(principal)):
        with db() as conn:
            owned_report(conn, task_id, actor)
            row = conn.execute("SELECT * FROM photos WHERE task_id=%s AND photo_id=%s AND uploaded_at IS NOT NULL", (task_id, photo_id)).fetchone()
        if not row:
            raise HTTPException(404, "照片尚未上传")
        return Response(verified_photo(row), media_type=row["metadata"]["mimeType"])

    @app.get("/api/openapi.json")
    def schema(_actor=Depends(admin)):
        return app.openapi()

    app.mount("/", StaticFiles(directory=ROOT / "server/static", html=True), name="console")
    return app
