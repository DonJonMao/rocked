"""Positive and negative authorization cases, all against temporary schemas."""
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace

from fastapi.testclient import TestClient
import psycopg
import pytest

from server.app import create_app
from .conftest import ADMIN, DEVICE, dispatch, make_report

API = "/api/inspection"
TASKS = API + "/tasks"
REPORTS = API + "/reports"
ACCESS = API + "/access"


def enroll(client, kind, id_, name):
    response = client.post(f"{ACCESS}/{kind}", headers=ADMIN, json={"id": id_, "name": name})
    assert response.status_code == 201, response.text


def code(client, who="a", terminal="g1"):
    response = client.post(API + "/pairings", headers=ADMIN, json={"employeeId": who, "deviceId": terminal})
    assert response.status_code == 200, response.text
    return {"code": response.json()["code"], "deviceId": terminal}


def login(client, who="a", terminal="g1"):
    data = code(client, who, terminal)
    response = client.post(API + "/sessions", json=data)
    assert response.status_code == 200
    assert response.json()["employeeId"] == who and response.json()["deviceId"] == terminal
    assert client.post(API + "/sessions", json=data).status_code == 401
    return {"Authorization": "Bearer " + response.json()["token"]}


def assign(client, task="assignment", who="a", terminal="g1"):
    body = {"taskId": task, "templateId": "template-cabinet-inspection", "assetId": "asset-a03",
            "assignee": {"id": who, "name": "重名员工"}, "deviceId": terminal}
    r = client.post(TASKS, headers=ADMIN, json=body)
    assert r.status_code == 201, r.text
    return r.json()


@pytest.fixture
def site(context):
    _, settings = context
    with TestClient(create_app(replace(settings, managed_only=True))) as c:
        for who in ["a", "b"]:
            enroll(c, "employees", who, "重名员工")
        for device in ["g1", "g2"]:
            enroll(c, "terminals", device, "模拟眼镜")
        yield c


def test_managed_scope_and_admin_only(site):
    assert site.get(TASKS + "/next", headers=DEVICE).status_code == 401
    assert site.get(ACCESS, headers=ADMIN).json()["managedOnly"]
    headers = login(site)
    for url in [TASKS, REPORTS, API + "/catalog", "/api/openapi.json", ACCESS, API + "/audit"]:
        assert site.get(url, headers=headers).status_code == 403
    assert site.post(API + "/pairings", headers=headers, json={"deviceId": "g1", "employeeId": "b"}).status_code == 403
    body = {"taskId": "new", "deviceId": "g1", "templateId": "ahu", "assetId": "ahu", "assignee": {"id": "a", "name": "冒名"}}
    assert site.post(TASKS, headers=headers, json=body).status_code == 403
    assert site.post(TASKS, headers=ADMIN, json=body).status_code == 422
    assert site.post(TASKS, headers=ADMIN, json={**body, "deviceId": "phone-01"}).status_code == 422
    assert site.post(ACCESS + "/terminals", headers=ADMIN, json={"id": "admin", "name": "终端"}).status_code == 422
    assert site.post(ACCESS + "/terminals", headers=ADMIN, json={"id": "g1", "name": "终端"}).status_code == 409


def test_two_devices_and_shift_change(site):
    first = assign(site)
    second = assign(site, "assignment2", "b", "g2")
    a = login(site)
    b = login(site, "b", "g2")
    assert site.get(API + "/sessions/me", headers=a).json() == {"employeeId": "a", "deviceId": "g1"}
    assert site.get(API + "/sessions/me", headers=ADMIN).status_code == 403
    assert site.get(TASKS + "/next", headers=a).json() == first
    assert site.get(TASKS + "/next", headers=b).json() == second
    path = TASKS + "/assignment"
    assert site.post(path + "/ack", headers=b).status_code == 404
    assert site.post(path + "/ack", headers=a).status_code == 200
    report, images = make_report(first)
    rpath = REPORTS + "/assignment"
    assert site.post(REPORTS, json=report, headers={**a, "Idempotency-Key": "assignment"}).status_code == 201
    assert site.post(rpath + "/finalize", headers=a).status_code == 409
    for photo, data in images.items():
        url = rpath + "/photos/" + photo
        assert site.put(url, headers={**a, "Content-Type": "image/png"}, content=data).status_code == 200
    # Same hardware and display name, different employee. Previous credentials expire immediately.
    next_user = login(site, "b")
    assert site.get(TASKS + "/next", headers=a).status_code == 401
    assert site.get(API + "/sessions/me", headers=a).status_code == 401
    assert site.get(TASKS + "/next", headers=next_user).status_code == 204
    for denied in (b, next_user):
        for url in [path + "/status", rpath, rpath + "/photos/" + photo]:
            assert site.get(url, headers=denied).status_code == 404
        assert site.post(rpath + "/finalize", headers=denied).status_code == 404
        assert site.put(rpath + "/photos/" + photo, headers=denied, content=data).status_code == 404
        assert site.post(REPORTS, json=report, headers={**denied, "Idempotency-Key": "assignment"}).status_code == 404
        assert site.post(path + "/return-request", headers=denied, json={"reason": "误领"}).status_code == 404
    a = login(site)
    for _ in range(2):
        assert site.post(rpath + "/finalize", headers=a).json()["state"] == "complete"
    assert site.get(rpath, headers=a).json()["report"]["assignee"]["id"] == "a"
    assert site.get(rpath + "/photos/" + photo, headers=ADMIN).content == data
    events = site.get(API + "/audit", headers=ADMIN).json()
    assert sum(e["actor"] == "a@g1" and e["action"] == "report.finalized" for e in events) == 1
    assert site.post(API + "/sessions/logout", headers=a).status_code == 200
    assert site.get(rpath, headers=a).status_code == 401


def test_return_is_a_request_not_a_terminal_decision(site):
    task = assign(site)
    emp = login(site)
    path = TASKS + "/assignment"
    report, images = make_report(task)
    post = lambda suffix, token, data: site.post(path + suffix, json=data, headers=token)
    assert site.post(REPORTS, json=report, headers={**emp, "Idempotency-Key": "assignment"}).status_code == 409
    assert site.post(path + "/ack", headers=emp).status_code == 200
    for n in [2, 2, 1]:
        value = post("/progress", emp, {"completedSteps": n, "lastStepId": task["payload"]["steps"][n-1]["id"]})
        assert value.json()["completed_steps"] == 2
    assert post("/progress", emp, {"completedSteps": 999, "lastStepId": "wrong"}).status_code == 422
    reason = {"reason": "人员调整"}
    assert post("/return", emp, reason).status_code == 403
    assert post("/return-request", emp, reason).json()["status"] == "received"
    assert post("/reject-return", emp, reason).status_code == 403
    assert site.post(REPORTS, json=report, headers={**emp, "Idempotency-Key": "assignment"}).status_code == 201
    for photo, data in images.items():
        assert site.put(f"{REPORTS}/assignment/photos/{photo}", headers={**emp, "Content-Type": "image/png"},
                        content=data).status_code == 200
    assert site.post(REPORTS + "/assignment/finalize", headers=emp).status_code == 409
    assert post("/reject-return", ADMIN, {"reason": "继续巡检"}).json()["rejection_reason"] == "继续巡检"
    assert post("/return-request", emp, reason).json()["return_rejected_at"] is None
    approved = post("/return", ADMIN, {"reason": "管理员批准"}).json()
    assert approved["status"] == "returned" and approved["return_requested_by"] == "a@g1"
    assert approved["requested_reason"] == reason["reason"] and approved["returned_by"] == "admin"
    assert site.post(REPORTS + "/assignment/finalize", headers=emp).status_code == 409
    assert site.get(REPORTS + "/assignment", headers=ADMIN).json()["state"] == "returned"
    assign(site, "next")


def test_unassigned_report_is_forbidden(site):
    task = assign(site)
    emp = login(site)
    task["taskId"] = "local-file"
    report, _ = make_report(task)
    assert site.post(REPORTS, json=report, headers={**emp, "Idempotency-Key": "local-file"}).status_code == 404


@pytest.mark.parametrize("kind,entry", [("employees", "a"), ("terminals", "g1")])
def test_disabled_identity_forgets_all_codes_and_sessions(site, kind, entry):
    emp = login(site)
    pending = code(site)
    for enabled in (False, True):
        res = site.post(f"{ACCESS}/{kind}/{entry}/state", json={"enabled": enabled}, headers=ADMIN)
        assert res.status_code == 200
        assert site.get(TASKS + "/next", headers=emp).status_code == 401
        assert site.post(API + "/sessions", json=pending).status_code == 401
    assert site.get(TASKS + "/next", headers=login(site)).status_code == 204


def test_one_use_code_race_attempt_budget_and_expiry(site, context):
    url = API + "/sessions"
    first = code(site)
    bad = {**first, "code": f"{(int(first['code']) + 1) % 100000000:08d}"}
    for _ in range(5):
        assert site.post(url, json=bad).status_code == 401
    assert site.post(url, json=first).status_code == 401
    second = code(site)
    with ThreadPoolExecutor(max_workers=3) as pool:
        assert sorted(pool.map(lambda _: site.post(url, json=second).status_code, range(3))) == [200, 401, 401]
    emp = login(site)
    expiring = code(site)
    with psycopg.connect(context[1].database_url) as conn:
        conn.execute("UPDATE pairing_codes SET expires_at=now()")
        conn.execute("UPDATE employee_sessions SET expires_at=now()")
    assert site.get(TASKS + "/next", headers=emp).status_code == 401
    assert site.post(url, json=expiring).status_code == 401


def test_compatibility_has_no_implicit_access_to_managed_tasks(client):
    legacy, _ = dispatch(client)
    report, _ = make_report(legacy)
    assert client.post(REPORTS, json=report, headers={**DEVICE, "Idempotency-Key": report["taskId"]}).status_code == 201
    enroll(client, "employees", "a", "重名员工")
    enroll(client, "terminals", "g1", "眼镜")
    assign(client)
    user = login(client)
    assert client.get(TASKS + "/next", headers=DEVICE).json()["taskId"] == legacy["taskId"]
    assert client.get(REPORTS + "/" + legacy["taskId"], headers=user).status_code == 404
    assert client.get(TASKS + "/assignment/status", headers=DEVICE).status_code == 404
    assert client.get(TASKS + "/next", headers=user).json()["taskId"] == "assignment"

def test_sign_in_validation_does_not_echo_secrets(site):
    secret = "someone-pasted-a-secret"
    response = site.post(API + "/sessions", json={"deviceId": "g1", "code": secret})
    assert response.status_code == 422
    assert secret not in response.text
    assert response.headers["cache-control"] == "no-store"


def test_legacy_id_change_cannot_grant_access_to_an_employee_report(site, context):
    task = assign(site)
    emp = login(site)
    report, _ = make_report(task)
    assert site.post(TASKS + "/assignment/ack", headers=emp).status_code == 200
    key = {"Idempotency-Key": "assignment"}
    with TestClient(create_app(replace(context[1], device_id="g1"))) as legacy:
        # Both a new upload and an exact replay must be rejected.
        assert legacy.post(REPORTS, headers={**DEVICE, **key}, json=report).status_code == 403
        assert site.post(REPORTS, headers={**emp, **key}, json=report).status_code == 201
        assert legacy.post(REPORTS, headers={**DEVICE, **key}, json=report).status_code == 403
        assert legacy.get(REPORTS + "/assignment", headers=DEVICE).status_code == 404
