"""Authenticate a local evaluation process without writing credentials or cookies to disk."""
import atexit
import getpass
import http.cookiejar
import json
import os
import sys
import urllib.error
import urllib.request


class _LocalOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def authenticated_client(port):
    if not 1 <= port <= 65535:
        sys.exit("端口应在 1 到 65535 之间。")
    base = f"http://127.0.0.1:{port}/api/"
    client = urllib.request.build_opener(
        urllib.request.ProxyHandler({}), _LocalOnly(),
        urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    with client.open(base + "auth/me", timeout=10) as response:
        if json.load(response).get("firstRun"):
            sys.exit(f"请先在 http://127.0.0.1:{port}/ 创建本机管理员。")
    name = os.environ.get("TRAVEL_USER", "").strip()
    password = os.environ.get("TRAVEL_PASSWORD", "")
    if sys.stdin.isatty():
        name = name or input("行知账号 ").strip()
        password = password or getpass.getpass("行知密码 ")
    if not name or not password:
        sys.exit("非交互运行请设置 TRAVEL_USER 和 TRAVEL_PASSWORD。")
    req = urllib.request.Request(base + "auth/login", method="POST",
                                 data=json.dumps({"name": name, "password": password}).encode(),
                                 headers={"Content-Type": "application/json"})
    try:
        with client.open(req, timeout=15) as response:
            json.load(response)
    except urllib.error.HTTPError as exc:
        sys.exit(f"本机登录失败（HTTP {exc.code}），请核对账号或稍后重试。")

    def logout():
        try:
            with client.open(urllib.request.Request(base + "auth/logout", method="POST"), timeout=3):
                pass
        except OSError:
            pass

    atexit.register(logout)
    return client
