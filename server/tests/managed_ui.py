"""Issue fresh synthetic worker codes for the opt-in Android UI tests, or verify their results."""
from datetime import date
import json
import os
from pathlib import Path
import re
import secrets
import ssl
import sys
import urllib.request

origin = os.environ["GLASS_TEST_ORIGIN"]
if (os.getenv("GLASS_TEST_DISPOSABLE") != "yes" or not re.fullmatch(r"https://127\.0\.0\.1:[0-9]{4,5}", origin)
        or origin.endswith(":8443")):
    raise SystemExit("Use a disposable loopback test site")
admin = Path(os.environ["GLASS_TEST_ADMIN_FILE"]).read_text().strip()
fixture = Path(os.environ["GLASS_TEST_UI_FILE"])
tls = ssl.create_default_context(cafile=os.environ["GLASS_TEST_CA"])


def call(route, body=None):
    req = urllib.request.Request(origin + "/api/inspection/" + route, headers={
        "Authorization": "Bearer " + admin, "Content-Type": "application/json",
    }, data=json.dumps(body).encode() if body else None)
    with urllib.request.urlopen(req, context=tls, timeout=15) as answer:
        return json.load(answer)


def prepare():
    values = {}
    for role in ["glass", "phone"]:
        person = {"id": "test-" + secrets.token_hex(4), "name": "模拟巡检员"}
        device = role[0] + "-" + secrets.token_hex(6)
        task = "test-" + secrets.token_hex(6)
        call("access/employees", person)
        call("access/terminals", {"id": device, "name": "模拟终端"})
        call("tasks", {"taskId": task, "templateId": "template-cabinet-inspection", "assetId": "asset-a03",
                       "assignee": person, "deviceId": device,
                       "schedule": {"date": date.today().isoformat(), "timeSlot": "21:30", "shift": "夜班"}})
        code = call("pairings", {"deviceId": device, "employeeId": person["id"]})["code"]
        values.update({role + ".terminal": device, role + ".task": task, role + ".code": code})
    with fixture.open("x") as output:
        output.writelines(f"{key}={value}\n" for key, value in values.items())


def verify():
    values = dict(line.split("=", 1) for line in fixture.read_text().splitlines())
    for role in ["glass", "phone"]:
        status = call("tasks/" + values[role + ".task"] + "/status")
        assert status["status"] == "received" and status["device_id"] == values[role + ".terminal"]
        if role == "glass":
            assert status["requested_reason"] == "派单对象有误" and status["return_requested_by"].endswith("@" + status["device_id"])
        print(role, "PASS", "acknowledgement and employee attribution")
    fixture.unlink()


if __name__ == "__main__":
    os.umask(0o077)
    assert call("access")["managedOnly"]
    {"prepare": prepare, "verify": verify}[sys.argv[1]]()
