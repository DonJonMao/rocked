"""Local-only operator console for private inspection servers behind SSH.

The SSH password is read by OpenSSH from the controlling terminal. Only a
short-lived local capability reaches the isolated browser origin. The actual
administrator token stays in this process and is forwarded over verified TLS.
"""
import argparse
import contextlib
import hmac
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import re
import secrets
import shlex
import ssl
import subprocess
import time


@contextlib.contextmanager
def tunnel(target, port, local_port, gateway, container, control=None):
    if not re.fullmatch(r"[\w.-]+@[a-zA-Z0-9][a-zA-Z0-9.-]*", target) or target.startswith("-"):
        raise ValueError("请使用 用户名@主机 的 SSH 地址")
    if not re.fullmatch("[a-zA-Z0-9][a-zA-Z0-9._-]*", container):
        raise ValueError("容器名称有误")
    if not (1 <= port <= 65535 and 1024 <= local_port <= 65535 and 1 <= gateway <= 65535):
        raise ValueError("端口无效")
    # Keep the SSH transport open only until the launcher closes its pipe.
    cmd = ["ssh", "-F", "/dev/null", "-T", "-o", "StrictHostKeyChecking=yes",
           "-o", "ExitOnForwardFailure=yes", "-o", "ConnectTimeout=15",
           "-o", "ServerAliveInterval=30", "-o", "ServerAliveCountMax=3", "-p", str(port)]
    if control:
        cmd.extend(["-S", control, "-o", "BatchMode=yes"])
    cmd.extend(["-L", f"127.0.0.1:{local_port}:127.0.0.1:{gateway}", target,
                shlex.join(["docker", "exec", container, "python", "-c",
                            'import os; print(os.environ["ADMIN_TOKEN"])']) + " && cat >/dev/null"])
    with subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        try:
            value = proc.stdout.readline(512).strip()
            if not re.fullmatch(rb"[!-~]{32,500}", value):
                raise RuntimeError("无法获取管理会话，请检查 SSH 连接和服务状态")
            yield proc, value.decode("ascii")
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=4)
            except subprocess.TimeoutExpired:
                proc.terminate()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def reply(self, code, payload=b"", mime="text/plain; charset=utf-8", csp="default-src 'none'"):
        self.send_response(code)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Content-Type", mime)
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Content-Security-Policy", csp)
        # Reloading or signing out cancels in-flight table and image requests.
        with contextlib.suppress(BrokenPipeError, ConnectionResetError, TimeoutError):
            self.end_headers()
            self.wfile.write(payload)

    def do_GET(self):
        site = self.server
        if (self.headers.get_all("Host") != [site.authority] or self.headers.get("Transfer-Encoding") or
                self.headers.get("Origin", site.origin) != site.origin or
                self.headers.get("Sec-Fetch-Site") not in (None, "none", "same-origin")):
            return self.reply(403)
        if self.path == "/start" and self.command == "GET":
            # Fragments stay client-side and are erased before loading the app.
            nonce = secrets.token_hex(16)
            html = f"""<!doctype html><meta charset="utf-8"><script nonce="{nonce}">
const key = location.hash.slice(1);
history.replaceState(null, '', '/start');
if (key) sessionStorage.setItem('rocked-admin', key);
location.replace('/');
</script>"""
            return self.reply(200, html.encode(), "text/html; charset=utf-8",
                              f"default-src 'none'; script-src 'nonce-{nonce}'; frame-ancestors 'none'")
        headers = {}
        data = None
        if self.path.startswith("/api/inspection/"):
            value = self.headers.get("Authorization", "")
            if time.monotonic() >= site.deadline or not hmac.compare_digest(value.encode(), site.expected):
                return self.reply(401, b'{"detail":"Session closed"}', "application/json")
            if not re.fullmatch(r"/api/inspection/[a-zA-Z0-9._/-]+", self.path) or ".." in self.path.split("/"):
                return self.reply(400)
            headers["Authorization"] = "Bearer " + site.admin
            if self.command == "POST":
                if self.headers.get("Origin") != site.origin or self.headers.get_content_type() != "application/json":
                    return self.reply(403)
                lengths = self.headers.get_all("Content-Length", [])
                if len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,7}", lengths[0]) or int(lengths[0]) > 2097152:
                    return self.reply(413)
                data = self.rfile.read(int(lengths[0]))
                if len(data) != int(lengths[0]):
                    return self.reply(400)
                headers["Content-Type"] = "application/json"
        elif self.command != "GET" or self.path not in ("/", "/console.js", "/roster.js", "/console.css"):
            return self.reply(404)
        conn = http.client.HTTPSConnection("127.0.0.1", site.forwarded, context=site.tls, timeout=20)
        try:
            conn.request(self.command, self.path, data, headers)
            response = conn.getresponse()
            content = response.read(16 * 1024 * 1024 + 1)
            if len(content) > 16 * 1024 * 1024 or 300 <= response.status < 400:
                return self.reply(502)
            self.reply(response.status, content, response.getheader("Content-Type", "application/octet-stream"),
                       response.getheader("Content-Security-Policy", "default-src 'none'"))
        except (OSError, http.client.HTTPException):
            self.reply(502, "无法连接巡检网关，请检查 SSH 通道和证书。".encode())
        finally:
            conn.close()

    do_POST = do_GET


class Console(ThreadingHTTPServer):
    def __init__(self, ca, forwarded, admin):
        self.tls = ssl.create_default_context(cafile=ca)
        self.admin = admin
        self.forwarded = forwarded
        self.deadline = time.monotonic() + 8 * 3600
        self.key = secrets.token_urlsafe(32)
        self.expected = ("Bearer " + self.key).encode()
        super().__init__(("127.0.0.1", 0), Handler)
        self.authority = "127.0.0.1:" + str(self.server_port)
        self.origin = "http://" + self.authority
        self.timeout = 1

    def get_request(self):
        sock, addr = super().get_request()
        sock.settimeout(25)
        return sock, addr

    def check(self):
        connection = http.client.HTTPSConnection("127.0.0.1", self.forwarded, context=self.tls, timeout=8)
        try:
            connection.request("GET", "/api/inspection/access", headers={"Authorization": "Bearer " + self.admin})
            if connection.getresponse().status != 200:
                raise RuntimeError("管理端未授权或服务不可用")
        finally:
            connection.close()


def main():
    parser = argparse.ArgumentParser(description="通过受信任的 SSH 主机打开本机巡检管理台")
    parser.add_argument("target")
    parser.add_argument("--ca", required=True)
    parser.add_argument("--port", type=int, default=22)
    parser.add_argument("--forward", type=int, default=28443)
    parser.add_argument("--gateway", type=int, default=8443)
    parser.add_argument("--container", default="rocked-api-1")
    args = parser.parse_args()
    with tunnel(args.target, args.port, args.forward, args.gateway, args.container) as (proc, admin):
        with Console(args.ca, args.forward, admin) as site:
            site.check()
            url = site.origin + "/start#" + site.key
            # Use stdin so the capability is absent from process arguments and the terminal.
            subprocess.run(["/usr/bin/osascript", "-"], input=f'open location "{url}"\n', text=True, check=True)
            print("已在默认浏览器打开巡检管理台。请保留此窗口。按 Control+C 结束本地访问。", flush=True)
            while proc.poll() is None and time.monotonic() < site.deadline:
                site.handle_request()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("已关闭本地管理通道。")
    except (OSError, RuntimeError, ValueError) as error:
        raise SystemExit(f"启动失败。{error}") from None
