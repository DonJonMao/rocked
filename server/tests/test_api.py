from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
from dataclasses import replace
import hashlib

from fastapi.testclient import TestClient
import pytest

from server.app import create_app
from .conftest import ADMIN, DEVICE, dispatch, make_report, submit, upload


def test_catalog_and_scope(client):
    assert client.get("/healthz").json() == {"status": "ok"}
    assert client.get("/api/inspection/catalog").status_code == 401
    catalog = client.get("/api/inspection/catalog", headers=ADMIN).json()
    assert len(catalog["templates"]) == 13
    assert len(catalog["assets"]) == 33
    assert client.get("/api/inspection/reports", headers=DEVICE).status_code == 403
    assert client.get("/api/inspection/tasks/next", headers=ADMIN).status_code == 403
    assert client.get("/api/inspection/tasks/next", headers=DEVICE).status_code == 204


def test_full_dispatch_report_photo_archive_and_restart(context):
    client, settings = context
    envelope, _ = dispatch(client)
    next_task = client.get("/api/inspection/tasks/next", headers=DEVICE).json()
    assert next_task == envelope
    for _ in range(2):
        assert client.post("/api/inspection/tasks/task-test/ack", headers=DEVICE).status_code == 200
    report, photos = make_report(envelope)
    assert submit(client, report).status_code == 201
    assert submit(client, report).status_code == 200
    assert client.post("/api/inspection/reports/task-test/finalize", headers=DEVICE).status_code == 409
    for photo_id, data in photos.items():
        assert upload(client, "task-test", photo_id, data).status_code == 200
        assert upload(client, "task-test", photo_id, data).status_code == 200
    for _ in range(2):
        receipt = client.post("/api/inspection/reports/task-test/finalize", headers=DEVICE)
        assert receipt.status_code == 200
        assert receipt.json()["state"] == "complete"
    assert client.get("/api/inspection/tasks/next", headers=DEVICE).status_code == 204
    with TestClient(create_app(settings)) as restarted:
        records = restarted.get("/api/inspection/reports", headers=ADMIN).json()
        assert len(records) == 1
        assert records[0]["uploaded_photo_count"] == 3
        for photo_id, data in photos.items():
            assert restarted.get(f"/api/inspection/reports/task-test/photos/{photo_id}", headers=ADMIN).content == data
        detail = restarted.get("/api/inspection/reports/task-test", headers=ADMIN).json()
        actions = [e["action"] for e in detail["events"]]
        assert actions.count("report.finalized") == 1
        assert actions.count("task.received") == 1
        assert actions.count("report.received") == 1


def test_dispatch_snapshot_and_one_active_task(client):
    envelope, body = dispatch(client)
    assert client.post("/api/inspection/tasks", json=body, headers=ADMIN).json() == envelope
    body["assignee"]["name"] = "另一个人"
    assert client.post("/api/inspection/tasks", json=body, headers=ADMIN).status_code == 409
    body["taskId"] = "task-other"
    assert client.post("/api/inspection/tasks", json=body, headers=ADMIN).status_code == 409
    report, _ = make_report(envelope)
    report["steps"][1]["step"]["requirements"]["minPhotos"] = 0
    assert submit(client, report).status_code == 409


def test_concurrent_idempotent_upload(client):
    report, _ = make_report(dispatch(client)[0])
    with ThreadPoolExecutor(max_workers=6) as pool:
        statuses = list(pool.map(lambda _: submit(client, report).status_code, range(6)))
    assert statuses.count(201) == 1
    assert statuses.count(200) == 5
    modified = deepcopy(report)
    modified["steps"][1]["completion"]["note"] = "冲突重试"
    assert submit(client, modified).status_code == 409


@pytest.mark.parametrize("mutation", ["counts", "step", "revision", "photo_binding", "duplicate_photo", "missing_photo", "asset", "confirm", "hash", "abnormal_note", "id", "generated_at", "unknown_reading"])
def test_invalid_reports_do_not_commit(client, mutation):
    report, _ = make_report(dispatch(client)[0])
    item = report["steps"][1]
    if mutation == "counts": report["flaggedStepCount"] = 100
    if mutation == "step": item["completion"]["expectedStepId"] = "wrong"
    if mutation == "revision": item["completion"]["revision"] = 99
    if mutation == "photo_binding": item["photos"][0]["stepId"] = "submit-report"
    if mutation == "duplicate_photo": item["completion"]["photoIds"] *= 2
    if mutation == "missing_photo": item["photos"] = []
    if mutation == "asset": report["steps"][0]["completion"]["assetCode"] = "WRONG"
    if mutation == "confirm": report["steps"][-1]["completion"]["confirmed"] = False
    if mutation == "hash": item["photos"][0]["sha256"] = "invalid"
    if mutation == "abnormal_note":
        item["completion"]["result"] = "abnormal"
        report["flaggedStepCount"] = 1
    if mutation == "id": report["taskId"] = "../escape"
    if mutation == "generated_at": report["generatedAt"] = "2026-11-17T00:00:00"
    if mutation == "unknown_reading": item["completion"]["readings"] = {"fake": "1"}
    assert submit(client, report).status_code == 422
    assert client.get("/api/inspection/reports", headers=ADMIN).json() == []


def test_photo_integrity_auth_and_unregistered_photo(client):
    report, photos = make_report(dispatch(client)[0])
    assert submit(client, report).status_code == 201
    photo_id, data = next(iter(photos.items()))
    path = f"/api/inspection/reports/task-test/photos/{photo_id}"
    assert client.put(path, content=data).status_code == 401
    assert upload(client, "task-test", "unregistered", data).status_code == 404
    assert upload(client, "task-test", photo_id, b"bad").status_code == 422
    assert upload(client, "task-test", photo_id, data, "image/jpeg").status_code == 422
    assert client.get(path, headers=ADMIN).status_code == 404
    assert upload(client, "task-test", photo_id, data).status_code == 200
    assert client.get(path).status_code == 401


def test_actual_decoding_not_just_hash(client):
    report, _ = make_report(dispatch(client)[0])
    data = b"this-is-not-a-png"
    photo = report["steps"][1]["photos"][0]
    photo["sizeBytes"] = len(data)
    photo["sha256"] = hashlib.sha256(data).hexdigest()
    assert submit(client, report).status_code == 201
    assert upload(client, "task-test", photo["photoId"], data).status_code == 422


def test_request_size_limits(client):
    assert client.post("/api/inspection/reports", content=b"x" * (2 * 1024 * 1024 + 1), headers=DEVICE).status_code == 413
    assert client.put("/api/inspection/reports/task/photos/photo", content=b"x" * (10 * 1024 * 1024 + 1), headers=DEVICE).status_code == 413


def test_other_device_cannot_read_or_overwrite(context):
    client, settings = context
    report, _ = make_report(dispatch(client)[0])
    submit(client, report)
    with TestClient(create_app(replace(settings, device_id="phone-02"))) as other:
        assert other.get("/api/inspection/reports/task-test", headers=DEVICE).status_code == 404
        assert submit(other, report).status_code == 409
        assert other.post("/api/inspection/tasks/task-test/ack", headers=DEVICE).status_code == 404


def test_missing_file_can_be_reuploaded(context):
    client, settings = context
    report, photos = make_report(dispatch(client)[0])
    submit(client, report)
    for photo_id, data in photos.items(): upload(client, "task-test", photo_id, data)
    next(settings.photo_root.glob("*/*")).unlink()
    assert client.post("/api/inspection/reports/task-test/finalize", headers=DEVICE).status_code == 503
    for photo_id, data in photos.items(): assert upload(client, "task-test", photo_id, data).status_code == 200
    assert client.post("/api/inspection/reports/task-test/finalize", headers=DEVICE).status_code == 200


def test_all_building_templates_match_contract(client):
    catalog = client.get("/api/inspection/catalog", headers=ADMIN).json()
    # Separate offline report IDs exercise every seeded field/range without queuing active tasks.
    for template in catalog["templates"]:
        asset = next(a for a in catalog["assets"] if a["id"] in template["assetIds"])
        from server.models import Step, Template, Asset
        template_copy = template.copy()
        steps = template_copy.pop("steps")
        asset = {k: v for k, v in asset.items() if k != "type"}
        envelope = {"taskId": "offline-" + template["id"], "payload": {
            "template": Template.model_validate(template_copy).model_dump(mode="json", exclude_none=True),
            "asset": Asset.model_validate(asset).model_dump(), "assignee": {"id": "test", "name": "测试"},
            "steps": [Step.model_validate(s).model_dump(mode="json", exclude_none=True) for s in steps]}}
        report, _ = make_report(envelope)
        response = submit(client, report)
        assert response.status_code == 201, response.text


@pytest.mark.parametrize("slot,shift", [
    ("现场巡检", "白班"), ("09:00", "常规班"), ("09:00", None),
    ("24:00", "白班"), ("12:60", "夜班"), ("9:00", "白班"),
])
def test_android_rejects_nonstandard_new_schedules(client, slot, shift):
    body = {"taskId": "test-slot", "templateId": "template-cabinet-inspection", "assetId": "asset-a03",
            "assignee": {"id": "worker", "name": "模拟巡检员"},
            "schedule": {"date": "2026-12-18", "timeSlot": slot, "shift": shift}}
    assert client.post("/api/inspection/tasks", json=body, headers=ADMIN).status_code == 422
    assert client.get("/api/inspection/tasks/next", headers=DEVICE).status_code == 204


def test_android_schedule_for_source_template(client):
    catalog = client.get("/api/inspection/catalog", headers=ADMIN).json()
    source = next(t for t in catalog["templates"] if t.get("timeSlots"))
    body = {"taskId": "test-source", "templateId": source["id"], "assetId": source["assetIds"][0],
            "assignee": {"id": "worker", "name": "模拟巡检员"},
            "schedule": {"date": "2026-12-18", "timeSlot": source["timeSlots"][0], "shift": "常规班"}}
    assert client.post("/api/inspection/tasks", json=body, headers=ADMIN).status_code == 422
    body["schedule"]["shift"] = "夜班"
    body["assignee"]["name"] = "  "
    assert client.post("/api/inspection/tasks", json=body, headers=ADMIN).status_code == 422
    body["assignee"]["name"] = "模拟巡检员"
    res = client.post("/api/inspection/tasks", json=body, headers=ADMIN)
    assert res.status_code == 201
    assert res.json()["payload"]["schedule"] == body["schedule"]


def test_modified_photo_blocked_until_repaired(context):
    client, settings = context
    report, photos = make_report(dispatch(client)[0])
    assert submit(client, report).status_code == 201
    for photo_id, data in photos.items():
        assert upload(client, "task-test", photo_id, data).status_code == 200
    photo_id, data = next(iter(photos.items()))
    digest = hashlib.sha256(data).hexdigest()
    (settings.photo_root / digest[:2] / digest).write_bytes(data[:-1] + bytes([data[-1] ^ 1]))
    url = "/api/inspection/reports/task-test"
    assert client.post(url + "/finalize", headers=DEVICE).status_code == 503
    assert client.get(url + "/photos/" + photo_id, headers=ADMIN).status_code == 503
    assert client.get(url, headers=ADMIN).json()["state"] == "awaiting_photos"
    assert upload(client, "task-test", photo_id, data).status_code == 200
    assert client.post(url + "/finalize", headers=DEVICE).status_code == 200
    assert client.get(url + "/photos/" + photo_id, headers=ADMIN).content == data


@pytest.mark.parametrize('actor', [ADMIN, DEVICE])
@pytest.mark.parametrize('stage', ['queued', 'received', 'partial', 'ready'])
def test_return_releases_only_that_task_and_preserves_evidence(context, actor, stage):
    client, settings = context
    envelope, request = dispatch(client)
    path = "/api/inspection/tasks/task-test"
    base = "/api/inspection/reports/task-test"
    report, images = make_report(envelope)
    if stage != 'queued':
        assert client.post(path + '/ack', headers=DEVICE).status_code == 200
    if stage in ('partial', 'ready'):
        assert submit(client, report).status_code == 201
        for photo, data in images.items():
            assert upload(client, "task-test", photo, data).status_code == 200
            if stage == 'partial':
                break
    outcome = client.post(path + '/return', json={'reason': ' 误领设备 '}, headers=actor)
    assert outcome.status_code == 200, outcome.text
    receipt = outcome.json()
    assert receipt['id'] == 'task-test' and receipt['status'] == 'returned'
    assert receipt['returned_by'] == ('admin' if actor == ADMIN else settings.device_id)
    assert receipt['return_reason'] == '误领设备'
    assert client.get('/api/inspection/tasks/next', headers=DEVICE).status_code == 204
    assert client.post('/api/inspection/tasks', headers=ADMIN, json=request).status_code == 409
    replacement, _ = dispatch(client, task_id="job-b")
    # Replay and resume after loss of the response or a restart.
    with TestClient(create_app(settings)) as restarted:
        assert restarted.get(path + '/status', headers=DEVICE).json() == receipt
        assert restarted.post(path + '/return', headers=DEVICE, json={'reason': '换班'}).json() == receipt
        assert restarted.get('/api/inspection/tasks/next', headers=DEVICE).json() == replacement
        assert restarted.post(path + '/ack', headers=DEVICE).status_code == 409
        assert submit(restarted, report).status_code == 409
        if stage in ('partial', 'ready'):
            assert restarted.post(base + '/finalize', headers=DEVICE).status_code == 409
            detail = restarted.get(base, headers=ADMIN).json()
            assert detail['state'] == 'returned' and detail['finalized_at'] is None
            assert [e['action'] for e in detail['events']].count('task.returned') == 1
            photo, data = next(iter(images.items()))
            assert restarted.get(base + '/photos/' + photo, headers=ADMIN).content == data
            assert upload(restarted, 'task-test', photo, data).status_code == 409


def test_return_scope_and_reason(context):
    client, settings = context
    dispatch(client)
    path = "/api/inspection/tasks/task-test/return"
    for bad in ["", "  ", "x" * 201, "\x00", 3]:
        assert client.post(path, headers=DEVICE, json={"reason": bad}).status_code == 422
    body = {"reason": "误领"}
    assert client.post(path, json=body).status_code == 401
    with TestClient(create_app(replace(settings, device_id='different'))) as other:
        assert other.post(path, json=body, headers=DEVICE).status_code == 404
        assert other.get(path.replace('/return', '/status'), headers=DEVICE).status_code == 404
    assert client.get('/api/inspection/tasks/next', headers=DEVICE).status_code == 200


def test_only_return_or_finalize_can_win(client):
    envelope, _ = dispatch(client)
    report, images = make_report(envelope)
    assert submit(client, report).status_code == 201
    for photo, data in images.items():
        assert upload(client, "task-test", photo, data).status_code == 200
    path = "/api/inspection/tasks/task-test"
    base = "/api/inspection/reports/task-test"
    with ThreadPoolExecutor(max_workers=2) as pool:
        finish = pool.submit(client.post, base + '/finalize', headers=DEVICE)
        cancel = pool.submit(client.post, path + '/return', headers=ADMIN, json={'reason': '误领'})
    assert sorted([finish.result().status_code, cancel.result().status_code]) == [200, 409]
    state = client.get(path + '/status', headers=DEVICE).json()['status']
    assert state == ('completed' if finish.result().status_code == 200 else 'returned')
    assert client.get(base, headers=ADMIN).json()['state'] == ('complete' if state == 'completed' else 'returned')
