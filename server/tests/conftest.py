from dataclasses import replace
import hashlib
import io
import os
import uuid

from fastapi.testclient import TestClient
from PIL import Image
import psycopg
from psycopg import sql
import pytest

from server.app import Settings, create_app

ADMIN = {"Authorization": "Bearer " + "a" * 40}
DEVICE = {"Authorization": "Bearer " + "d" * 40}


@pytest.fixture
def context(tmp_path):
    url = os.environ.get("TEST_DATABASE_URL", "postgresql://rocked_test:test-only-local@127.0.0.1:15432/rocked_test")
    schema = "test_" + uuid.uuid4().hex
    with psycopg.connect(url, autocommit=True) as conn:
        conn.execute(sql.SQL("CREATE SCHEMA {}").format(sql.Identifier(schema)))
    settings = Settings(url + ("&" if "?" in url else "?") + "options=-csearch_path%3D" + schema, tmp_path, "a" * 40, "d" * 40)
    try:
        with TestClient(create_app(settings)) as client:
            yield client, settings
    finally:
        with psycopg.connect(url, autocommit=True) as conn:
            conn.execute(sql.SQL("DROP SCHEMA {} CASCADE").format(sql.Identifier(schema)))


@pytest.fixture
def client(context):
    return context[0]


def dispatch(client, task_id="task-test", template="template-cabinet-inspection", asset="asset-a03", schedule=None):
    body = {"taskId": task_id, "templateId": template, "assetId": asset,
            "assignee": {"id": "worker-test", "name": "联调测试员"}, "schedule": schedule}
    result = client.post("/api/inspection/tasks", json=body, headers=ADMIN)
    assert result.status_code == 201, result.text
    return result.json(), body


def make_report(envelope):
    payload = envelope["payload"]
    report = {k: payload[k] for k in ["template", "asset", "assignee", "schedule"] if k in payload}
    report.update(schemaVersion=1, taskId=envelope["taskId"], generatedAt="2026-11-17T00:00:00+08:00", status="completed",
                  completedStepCount=len(payload["steps"]), totalStepCount=len(payload["steps"]), flaggedStepCount=0, steps=[])
    images = {}
    for index, step in enumerate(payload["steps"]):
        done = {"expectedStepId": step["id"], "revision": index + 1, "confirmed": True, "photoIds": [], "readings": {}}
        if step["type"] == "asset_check":
            done["assetCode"] = payload["asset"]["code"]
        if step["requirements"]["resultRequired"]:
            done["result"] = "normal"
        for field in step.get("fields", []):
            if field["kind"] == "number":
                lower = field.get("min", field.get("max", 100) - 20)
                upper = field.get("max", lower + 20)
                done["readings"][field["id"]] = str((lower + upper) / 2)
            else:
                done["readings"][field["id"]] = field.get("expected") or (field.get("options") or ["现场记录"])[0]
        photos = []
        for n in range(step["requirements"]["minPhotos"]):
            photo_id = f"photo-{index}-{n}"
            stream = io.BytesIO()
            Image.new("RGB", (64, 48), (index * 30, 80, 120)).save(stream, format="PNG")
            data = stream.getvalue()
            images[photo_id] = data
            done["photoIds"].append(photo_id)
            photos.append({"photoId": photo_id, "stepId": step["id"], "fileName": photo_id + ".png", "mimeType": "image/png",
                           "width": 64, "height": 48, "sha256": hashlib.sha256(data).hexdigest(), "sizeBytes": len(data)})
        report["steps"].append({"step": step, "completion": done, "photos": photos})
    return report, images


def submit(client, report):
    return client.post("/api/inspection/reports", json=report, headers={**DEVICE, "Idempotency-Key": report["taskId"]})


def upload(client, task_id, photo_id, data, mime="image/png"):
    return client.put(f"/api/inspection/reports/{task_id}/photos/{photo_id}", content=data, headers={**DEVICE, "Content-Type": mime})
