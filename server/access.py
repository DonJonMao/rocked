"""Administrative enrollment, single-use shift codes and scoped employee sessions."""
from dataclasses import dataclass
import hashlib
import hmac
import re
import secrets
from typing import Literal

from fastapi import Depends, Header, HTTPException
from pydantic import Field, field_validator

from .models import Id, Model


@dataclass(frozen=True)
class Actor:
    device: str | None = None
    employee: str | None = None
    session: str | None = None

    @property
    def administrator(self):
        return self.device is None

    @property
    def label(self):
        if self.administrator:
            return "admin"
        return f"{self.employee}@{self.device}" if self.employee else self.device


class Registration(Model):
    id: Id
    name: str = Field(min_length=1, max_length=80)

    @field_validator("name")
    @classmethod
    def checked(cls, value):
        if not value.strip() or not value.isprintable():
            raise ValueError("请输入名称")
        return value.strip()


class Pairing(Model):
    deviceId: Id
    employeeId: Id


class SignIn(Model):
    deviceId: Id
    code: str = Field(pattern=r"^[0-9]{8}$")


class Enable(Model):
    enabled: bool = Field(strict=True)


class Progress(Model):
    completedSteps: int = Field(ge=0, strict=True)
    lastStepId: Id | None = None


def denied():
    return HTTPException(401, "登录已失效，请重新登录", headers={"WWW-Authenticate": "Bearer"})


def validate_session(conn, actor, *, lock=True):
    """Recheck under the data transaction, including after streaming an image."""
    if actor.employee:
        row = conn.execute(
            """SELECT 1 FROM employee_sessions s JOIN employees e ON e.id=s.employee_id
               JOIN terminals t ON t.id=s.device_id WHERE s.token_digest=%s
               AND s.employee_id=%s AND s.device_id=%s AND t.enabled AND e.enabled
               AND s.expires_at>clock_timestamp()""" + (" FOR SHARE OF s" if lock else ""),
            (actor.session, actor.employee, actor.device)).fetchone()
        if not row:
            raise denied()


def visible(actor, row):
    return actor.administrator or (row["device_id"] == actor.device and row["employee_id"] == actor.employee)


def require_active(conn, employee, terminal):
    emp = conn.execute("SELECT name FROM employees WHERE id=%s AND enabled FOR SHARE", (employee,)).fetchone()
    dev = conn.execute("SELECT name FROM terminals WHERE id=%s AND enabled FOR SHARE", (terminal,)).fetchone()
    if not emp or not dev:
        raise HTTPException(422, "请先登记并启用员工和终端")
    return emp["name"]


class Access:
    def __init__(self, settings, db):
        self.settings = settings
        self.db = db

    def code_digest(self, device, code):
        return hmac.digest(self.settings.admin_token.encode(), f"pair-v1:{device}:{code}".encode(), "sha256").hex()

    def identify(self, authorization: str = Header(default="")):
        candidate = authorization.removeprefix("Bearer ") if authorization.startswith("Bearer ") else ""
        if hmac.compare_digest(candidate.encode(), self.settings.admin_token.encode()):
            return Actor()
        if not self.settings.managed_only and hmac.compare_digest(candidate.encode(), self.settings.device_token.encode()):
            return Actor(self.settings.device_id)
        if re.fullmatch(r"emp_[A-Za-z0-9_-]{43}", candidate):
            digest = hashlib.sha256(candidate.encode()).hexdigest()
            with self.db() as conn:
                row = conn.execute(
                    """SELECT s.employee_id,s.device_id FROM employee_sessions s
                       JOIN employees e ON e.id=s.employee_id JOIN terminals t ON t.id=s.device_id
                       WHERE s.token_digest=%s AND t.enabled AND e.enabled AND s.expires_at>now()""",
                    (digest,)).fetchone()
                if row:
                    return Actor(row["device_id"], row["employee_id"], digest)
        raise denied()

    def routes(self, app, admin, audit):
        @app.get("/api/inspection/access")
        def directory(_actor=Depends(admin)):
            with self.db() as conn:
                employees = conn.execute("SELECT id,name,enabled FROM employees ORDER BY id").fetchall()
                terminals = conn.execute(
                    """SELECT t.id,t.name,t.enabled,s.employee_id,s.expires_at
                       FROM terminals t LEFT JOIN employee_sessions s ON s.device_id=t.id
                       AND s.expires_at>now() ORDER BY t.id""").fetchall()
            return {"employees": employees, "terminals": terminals, "managedOnly": self.settings.managed_only}

        @app.post("/api/inspection/access/{kind}", status_code=201)
        def register(kind: Literal["employees", "terminals"], body: Registration, actor=Depends(admin)):
            if body.id == "admin" or (kind == "terminals" and body.id == self.settings.device_id):
                raise HTTPException(422, "该编号为系统保留编号")
            with self.db() as conn:
                statement = ("INSERT INTO employees(id,name) VALUES(%s,%s) ON CONFLICT DO NOTHING" if kind == "employees"
                             else "INSERT INTO terminals(id,name) VALUES(%s,%s) ON CONFLICT DO NOTHING")
                if not conn.execute(statement, (body.id, body.name)).rowcount:
                    raise HTTPException(409, "编号已登记，请使用独立编号")
                audit(conn, actor, f"{kind}:{body.id}", "access.registered")
            return body

        @app.post("/api/inspection/access/{kind}/{object_id}/state")
        def enable(kind: Literal["employees", "terminals"], object_id: Id, body: Enable, actor=Depends(admin)):
            employee = kind == "employees"
            with self.db() as conn:
                statement = ("UPDATE employees SET enabled=%s WHERE id=%s" if employee
                             else "UPDATE terminals SET enabled=%s WHERE id=%s")
                if not conn.execute(statement, (body.enabled, object_id)).rowcount:
                    raise HTTPException(404, "未登记")
                if not body.enabled:
                    for table in ("pairing_codes", "employee_sessions"):
                        field = "employee_id" if employee else "device_id"
                        conn.execute(f"DELETE FROM {table} WHERE {field}=%s", (object_id,))
                audit(conn, actor, f"{kind}:{object_id}", "access.enabled" if body.enabled else "access.disabled")
            return body

        @app.post("/api/inspection/pairings")
        def issue(body: Pairing, actor=Depends(admin)):
            code = f"{secrets.randbelow(100_000_000):08d}"
            with self.db() as conn:
                conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,3))", (body.deviceId,))
                require_active(conn, body.employeeId, body.deviceId)
                conn.execute(
                    """INSERT INTO pairing_codes(device_id,employee_id,digest,expires_at)
                       VALUES(%s,%s,%s,now()+interval '5 minutes')
                       ON CONFLICT (device_id) DO UPDATE SET employee_id=EXCLUDED.employee_id,
                       digest=EXCLUDED.digest,expires_at=EXCLUDED.expires_at,attempts=0""",
                    (body.deviceId, body.employeeId, self.code_digest(body.deviceId, code)))
                audit(conn, actor, f"terminals:{body.deviceId}", "pairing.issued:" + body.employeeId)
            return {"code": code, "validSeconds": 300}

        @app.post("/api/inspection/sessions")
        def sign_in(body: SignIn):
            with self.db() as conn:
                # Serialize attempts. Record failed attempts in a committed transaction,
                # even when the public response is a 401.
                conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,3))", (body.deviceId,))
                candidate = conn.execute(
                    """SELECT employee_id,digest FROM pairing_codes WHERE device_id=%s
                       AND expires_at>clock_timestamp() AND attempts<5""", (body.deviceId,)).fetchone()
                if candidate:
                    employee = candidate["employee_id"]
                    name = require_active(conn, employee, body.deviceId)
                    if hmac.compare_digest(self.code_digest(body.deviceId, body.code), candidate["digest"]):
                        token = "emp_" + secrets.token_urlsafe(32)
                        digest = hashlib.sha256(token.encode()).hexdigest()
                        # Disable/re-enable may have withdrawn this code while we were
                        # waiting for shared locks on the employee and terminal.
                        consumed = conn.execute(
                            """DELETE FROM pairing_codes WHERE device_id=%s AND employee_id=%s
                               AND digest=%s AND expires_at>clock_timestamp() AND attempts<5""",
                            (body.deviceId, employee, candidate["digest"]))
                        if consumed.rowcount != 1:
                            raise denied()
                        expiry = conn.execute(
                            """INSERT INTO employee_sessions(device_id,employee_id,token_digest,expires_at)
                               VALUES(%s,%s,%s,clock_timestamp()+interval '8 hours')
                               ON CONFLICT (device_id) DO UPDATE SET employee_id=EXCLUDED.employee_id,
                               token_digest=EXCLUDED.token_digest,expires_at=EXCLUDED.expires_at
                               RETURNING expires_at""", (body.deviceId, employee, digest)).fetchone()["expires_at"]
                        audit(conn, Actor(body.deviceId, employee), f"terminals:{body.deviceId}", "session.created")
                        return {"employeeId": employee, "deviceId": body.deviceId, "employeeName": name,
                                "token": token, "expiresAt": expiry, "validSeconds": 28800}
                    conn.execute("UPDATE pairing_codes SET attempts=attempts+1 WHERE device_id=%s", (body.deviceId,))
            raise HTTPException(401, "登录码无效或过期，请核对终端编号或重新签发")

        @app.get("/api/inspection/sessions/me")
        def current(actor=Depends(self.identify)):
            if not actor.employee:
                raise HTTPException(403, "需要员工会话")
            return {"deviceId": actor.device, "employeeId": actor.employee}

        @app.post("/api/inspection/sessions/logout")
        def logout(actor=Depends(self.identify)):
            if not actor.employee:
                raise HTTPException(403, "需要员工会话")
            with self.db() as conn:
                conn.execute("DELETE FROM employee_sessions WHERE token_digest=%s", (actor.session,))
                audit(conn, actor, f"terminals:{actor.device}", "session.closed")
            return {"closed": True}

        @app.get("/api/inspection/audit")
        def history(_actor=Depends(admin)):
            with self.db() as conn:
                return conn.execute(
                    "SELECT actor,task_id,action,occurred_at FROM audit_events ORDER BY id DESC LIMIT 200").fetchall()
