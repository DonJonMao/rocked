"""Host-only API and phone-client integration. No deployment or endpoint arguments."""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import secrets
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time

import httpx
import psycopg
import uvicorn

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))

from server.app import Settings, create_app
from server.tests.conftest import make_report


def compile_phone(tmp, env):
    # Use the same cached compiler and dependencies as android/jvm-client-test.sh.
    android = ROOT / "android"
    jars = list((android / ".client-test-cache").glob("*.jar"))
    if not any(p.name.startswith("kotlin-compiler-embeddable-") for p in jars):
        raise RuntimeError("请先准备 android/jvm-client-test.sh 的本地依赖缓存")
    cp = os.pathsep.join(map(str, jars))
    protocol = android / "protocol/src/main/java/com/inspection/demo/protocol"
    phone = android / "phone-app/src/main/java/com/inspection/demo/phone"
    sources = [p for p in protocol.glob("*.kt") if p.name != "EvidenceArchive.kt"]
    sources += [phone / name for name in ("TaskDispatchFileParser.kt", "InspectionServerClient.kt", "ReportUploadHttpClient.kt")]
    sources.append(android / "phone-app/src/test/java/com/inspection/demo/phone/InspectionServerLiveTest.kt")
    sources.append(ROOT / "server/tests/PhoneRoundtrip.kt")
    subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
                    "-jvm-target", "1.8", "-classpath", cp, "-d", "classes", *sources],
                   env=env, cwd=tmp, timeout=180, check=True)
    return str(tmp / "classes") + os.pathsep + cp


@contextmanager
def disposable_database(tmp, env):
    # Explicit Unix socket and empty Docker config. No remote contexts or image pulls.
    paths = [Path("/var/run/docker.sock"), Path.home() / ".docker/run/docker.sock"]
    daemon = next((p for p in paths if p.is_socket()), None)
    if daemon is None:
        raise RuntimeError("需要本机 Docker Unix socket")
    password = secrets.token_hex(32)

    def docker(*args, start=False):
        child_env = dict(env, DOCKER_CONFIG=str(tmp / "docker"))
        if start:
            child_env["POSTGRES_PASSWORD"] = password
        return subprocess.check_output(["docker", "--host", "unix://" + str(daemon), *args],
                                       cwd=tmp, env=child_env, text=True).strip()

    cid = docker("run", "--rm", "--pull=never", "-d", "--tmpfs", "/var/lib/postgresql/data:rw",
                 "-p", "127.0.0.1::5432", "-e", "POSTGRES_USER=tempuser", "-e", "POSTGRES_DB=disposable",
                 "-e", "POSTGRES_PASSWORD", "postgres:16-alpine", start=True)
    if not re.fullmatch("[a-f0-9]{64}", cid):
        raise RuntimeError("无法确定临时数据库容器")
    try:
        address = docker("port", cid, "5432/tcp")
        if not re.fullmatch(r"127\.0\.0\.1:\d+", address) or address.endswith((":15432", ":8443")):
            raise RuntimeError("临时数据库端口无效")
        url = f"postgresql://tempuser:{password}@{address}/disposable"
        for _ in range(60):
            try:
                with psycopg.connect(url, connect_timeout=2) as conn:
                    assert conn.execute("SELECT current_database(), current_user").fetchone() == ("disposable", "tempuser")
                    print("Temporary PostgreSQL", conn.execute("SHOW server_version").fetchone()[0], flush=True)
                break
            except psycopg.OperationalError:
                time.sleep(.5)
        else:
            raise RuntimeError("临时数据库未启动")
        yield url
    finally:
        docker("rm", "-f", "-v", cid)
        if docker("ps", "-aq", "--filter", "id=" + cid):
            raise RuntimeError("临时数据库容器仍在运行")
        print("Temporary PostgreSQL removed")


@contextmanager
def loopback_api(tmp, env, settings):
    subprocess.run(["openssl", "req", "-newkey", "rsa:2048", "-nodes", "-x509", "-days", "1",
                    "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1",
                    "-keyout", "test.key", "-out", "test.crt"], env=env, cwd=tmp, check=True, capture_output=True)
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
        if port in (8443, 15432):
            raise RuntimeError("临时端口不可用")
        api = uvicorn.Server(uvicorn.Config(create_app(settings), host="127.0.0.1", port=port, log_level="error",
                                           ssl_keyfile=str(tmp / "test.key"), ssl_certfile=str(tmp / "test.crt")))
        thread = threading.Thread(target=api.run, kwargs={"sockets": [sock]}, daemon=True)
        thread.start()
        try:
            for _ in range(100):
                if api.started:
                    break
                time.sleep(.1)
            else:
                raise RuntimeError("临时服务未启动")
            yield port
        finally:
            api.should_exit = True
            thread.join(timeout=10)
            assert not thread.is_alive()


def verify(client, phone, evidence, mode):
    device = {"direct": "lab-glasses", "relay": "lab-phone", "isolated": None}[mode]
    catalog = client.get("catalog").raise_for_status().json()
    tasks = steps = images = 0
    for template in catalog["templates"]:
        previous = tasks
        for asset in template["assetIds"]:
            for slot in template.get("timeSlots") or ["21:30"]:
                task_id = f"{mode}-{tasks}"
                body = {"taskId": task_id, "templateId": template["id"], "assetId": asset,
                        "assignee": {"id": "temp-worker", "name": "模拟联调巡检员"},
                        "schedule": {"date": "2026-12-18", "timeSlot": slot, "shift": "白班" if tasks % 2 else "夜班"}}
                if device:
                    body["deviceId"] = device
                response = client.post("tasks", json=body)
                assert response.status_code == 201
                fixture, photos = make_report(response.json())
                fixture["generatedAt"] = "2026-12-18T21:30:00+08:00"
                for photo_id, data in photos.items():
                    (evidence / (photo_id + ".png")).write_bytes(data)
                # Provide only synthetic user input. The Kotlin client fetches its own task over HTTPS.
                phone.stdin.write(json.dumps(fixture) + "\n")
                phone.stdin.flush()
                assert phone.stdout.readline().strip() == task_id, (template["id"], asset, slot)
                url = "reports/" + task_id
                receipt = client.get(url).raise_for_status().json()
                assert receipt["state"] == "complete" and not receipt["missingPhotoIds"]
                assert [e["action"] for e in receipt["events"]].count("report.finalized") == 1
                if device:
                    assert receipt["report"]["assignee"]["id"] == "temp-worker"
                    finalized = next(e for e in receipt["events"] if e["action"] == "report.finalized")
                    assert finalized["actor"] == "temp-worker@" + device
                for row in receipt["report"]["steps"]:
                    assert row["completion"].pop("completedAt") == fixture["generatedAt"]
                assert receipt["report"] == fixture
                for photo_id, data in photos.items():
                    assert client.get(url + "/photos/" + photo_id).raise_for_status().content == data
                tasks += 1
                images += len(photos)
                steps += len(fixture["steps"])
        print(template["id"], tasks - previous, "verified", flush=True)
    assert (tasks, steps, images) == (123, 1703, 9)
    print({"direct": "Glass direct", "relay": "Employee phone relay", "isolated": "Legacy phone"}[mode], end=" ")
    print(f"HTTPS loopback: {tasks} assignments, {steps} steps, {images} photos. Photo bundles replayed, one finalization per task.")


def main():
    if not __debug__ or len(sys.argv) != 1:
        raise SystemExit("不接受参数或 Python -O")
    # libpq can use PGHOSTADDR or PGSERVICE even when a URL names an explicit host.
    for name in tuple(os.environ):
        if name.startswith("PG"):
            del os.environ[name]
    with tempfile.TemporaryDirectory(prefix="inspection-loopback-") as directory:
        tmp = Path(directory)
        env = {"PATH": os.environ["PATH"], "HOME": directory, "LANG": "C.UTF-8", "NO_PROXY": "127.0.0.1"}
        cp = compile_phone(tmp, env)
        (tmp / "seed").mkdir()
        (tmp / "seed/building4-catalog.json").write_bytes((ROOT / "seed/building4-catalog.json").read_bytes())
        evidence = tmp / "simulated-evidence"
        evidence.mkdir()
        with disposable_database(tmp, env) as url:
            # Force an explicit disposable database. Never invoke deploy or online smoke scripts.
            subprocess.run([sys.executable, "-B", "-m", "pytest", "-p", "no:cacheprovider", "-q",
                            "--tb=no", "server/tests/test_api.py", "server/tests/test_report_parity.py", "server/tests/test_employee_access.py"],
                           cwd=ROOT, env=dict(env, TEST_DATABASE_URL=url), check=True, timeout=180)
            settings = Settings(url, tmp / "photos", secrets.token_hex(32), secrets.token_hex(32))
            with loopback_api(tmp, env, settings) as port:
                context = ssl.create_default_context(cafile=str(tmp / "test.crt"))
                with httpx.Client(base_url=f"https://127.0.0.1:{port}/api/inspection/", verify=context, trust_env=False,
                                  headers={"Authorization": "Bearer " + settings.admin_token}) as client:
                    # Run the otherwise opt-in Kotlin uploader test on this throwaway
                    # origin, with this process's private CA and no deployment tokens.
                    smoke_id = "commissioning-kotlin-" + secrets.token_hex(6)
                    smoke = client.post("tasks", json={"taskId": smoke_id, "assetId": "asset-a03",
                        "templateId": "template-cabinet-inspection", "assignee": {"id": "test", "name": "模拟联调"}})
                    reference, originals = make_report(smoke.raise_for_status().json())
                    live = tmp / ".client-test-cache/live"
                    live.mkdir(parents=True)
                    (live / "reference-report.json").write_text(json.dumps(reference))
                    for photo_id, data in originals.items():
                        (live / (photo_id + ".png")).write_bytes(data)
                    with subprocess.Popen(["java", "-Dfile.encoding=UTF-8", "-cp", cp, "PhoneRoundtripKt"], cwd=tmp,
                                          env=dict(env, DEVICE_TOKEN=settings.device_token, ROCKED_LIVE_TEST="true",
                                                   GLASS_TEST_ORIGIN=f"https://127.0.0.1:{port}", GLASS_TEST_DISPOSABLE="yes"),
                                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8") as phone:
                        guard = threading.Timer(600, phone.kill)
                        guard.start()
                        try:
                            phone.stdin.write(f"{port}\n")
                            phone.stdin.flush()
                            assert phone.stdout.readline().strip() == "uploader-ok"
                            receipt = client.get("reports/" + smoke_id).raise_for_status().json()
                            assert receipt["state"] == "complete" and not receipt["missingPhotoIds"]
                            assert sum(e["action"] == "report.finalized" for e in receipt["events"]) == 1
                            print("Optional InspectionServerLiveTest passed with synthetic report and repeated upload")
                            client.post("access/employees", json={"id": "temp-worker", "name": "模拟联调巡检员"}).raise_for_status()
                            for terminal in ("lab-glasses", "lab-phone"):
                                client.post("access/terminals", json={"id": terminal, "name": "合成终端"}).raise_for_status()
                                code = client.post("pairings", json={"employeeId": "temp-worker", "deviceId": terminal})
                                phone.stdin.write(code.raise_for_status().json()["code"] + "\n")
                            for mode in ("isolated", "relay", "direct"):
                                verify(client, phone, evidence, mode)
                            phone.stdin.close()
                            assert phone.wait(timeout=10) == 0
                        finally:
                            guard.cancel()
                            if phone.poll() is None:
                                phone.kill()


if __name__ == "__main__":
    main()
