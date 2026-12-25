"""Interactive deployment check, Python 3; optional isolated SDK test via check-border-port.py."""
import base64
import getpass
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import ssl
import sys
import uuid
from urllib.parse import urlsplit


class Stop(Exception):
    pass


def need(condition, reason):
    if not condition:
        raise Stop(reason)


def report(*parts):
    print(*parts, file=sys.stderr, flush=True)


def body(result, error=None):
    data = result.get("structuredContent") or json.loads(result["content"][0]["text"])
    if error:
        need(result.get("isError") and data.get("error") == error, "未收到预期错误")
    else:
        if result.get("isError"):
            raise Stop("权限不足" if data.get("error") == "FORBIDDEN" else "工具调用失败")
    return data


def image(result):
    raw = next(p["data"] for p in result["content"] if p["type"] == "image")
    png = base64.b64decode(raw, validate=True)
    need(png.startswith(b"\x89PNG\r\n\x1a\n") and png.endswith(b"IEND\xaeB\x60\x82"), "PNG 不完整")
    return png


def post(url, token, method="tools/list", params=None, context=None):
    addr = urlsplit(url)
    request = {"jsonrpc": "2.0", "method": method, "params": params or {}}
    if method != "notifications/initialized":
        request["id"] = 1
    headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
    if method != "initialize":
        headers["MCP-Protocol-Version"] = "2025-11-25"
    if token:
        headers["Authorization"] = "Bearer " + token
    conn = http.client.HTTPSConnection(addr.hostname, addr.port, timeout=25, context=context)
    try:
        conn.request("POST", addr.path, json.dumps(request).encode(), headers)
        res = conn.getresponse()
        payload = res.read(3500000)
        if res.status == 401:
            need(json.loads(payload)["error"] == "UNAUTHENTICATED", "认证响应异常")
            return None
        if method == "notifications/initialized":
            need(res.status == 202, "初始化通知失败")
            return True
        need(res.status == 200, "HTTP " + str(res.status))
        return json.loads(payload)["result"]
    finally:
        conn.close()


def connect(url, token, ctx=None):
    for invalid in (None, secrets.token_urlsafe(32)):
        need(post(url, invalid, context=ctx) is None, "缺失或错误凭据未被拒绝")
    report("PASS 缺失、错误凭据均为 401")
    meta = post(url, token, "initialize", {"protocolVersion": "2025-11-25", "capabilities": {},
                "clientInfo": {"name": "MailboxCheck", "version": "1"}}, ctx)
    if meta is None:
        raise Stop("401 UNAUTHENTICATED · 该凭据未获访问")
    need(meta["serverInfo"]["version"] == "1.0.0-rc.1", "请先启动 候选版")
    post(url, token, "notifications/initialized", context=ctx)
    listing = post(url, token, context=ctx)
    tools = {t["name"] for t in listing["tools"]}
    need(len(tools) == 9 and "mailbox_submit_letter" in tools, "工具列表不完整")
    report("PASS Streamable HTTP · 9 tools")

    def call(name, **args):
        result = post(url, token, "tools/call", {"name": "mailbox_" + name, "arguments": args}, ctx)
        need(result is not None, "401 UNAUTHENTICATED")
        return result
    return call


def plan(asset, border):
    return {"request_id": str(uuid.uuid4()), "title": "阅读清单", "body": "这是一张测试纸条。", "sender": "测试助手",
            "density": "standard", "border_id": border, "stickers": [{"asset_id": asset, "size": "S", "slot": "below_body"}]}


def safe(cap):
    need(cap.get("transport") == "public_bearer" and cap.get("connected") is False and
         cap.get("account_direct") is False and cap.get("direct") is False, "请关闭账户直达并断开打印机")
    need(cap["preview"] and cap["local_stickers"] and cap["submit"], "缺少贴纸、投递或预览权限")


def owner():
    os.umask(0o077)
    need(sys.stdin.isatty(), "请在终端运行")
    url = input("粘贴手机显示的公网 Bearer HTTPS 地址：").strip()
    need(re.fullmatch(r"https://[a-z0-9.-]+/mcp/bearer", url), "仅接受 Named 完整地址")
    token = getpass.getpass("核对域名后粘贴专用公网测试凭据，不显示：").strip().removeprefix("Bearer ")
    need(re.fullmatch(r"[A-Za-z0-9_-]{43}", token), "凭据格式不符")
    call = connect(url, token)
    profile = body(call("profile"))
    agent = profile["agent_id"]
    need(profile["display_name"] == "测试助手" and re.fullmatch("[A-Za-z0-9_-]{1,64}", agent), "非测试助手测试账户，停止")
    report("PASS 测试助手身份")
    safe(body(call("capabilities")))
    stickers = body(call("catalog", kind="stickers"))["items"]
    borders = body(call("catalog", kind="borders"))["items"]
    need(stickers and len(borders) == 6, "目录不完整")
    asset = stickers[0]["id"]
    image(call("asset_preview", asset_id=asset, size=96))
    report("PASS 贴纸、缩略图、六款边框")
    key = hashlib.sha256((url+"|"+agent).encode()).hexdigest()[:16]
    path = Path.home()/(".mailbox-public-"+key+".json")
    if not path.exists():
        if input("回车只读，输入 1 投一封电子信并原样重试一次：").strip() != "1":
            return
        letter = plan(asset,borders[0]["id"])
        with path.open("x") as out:
            json.dump(letter,out)
        fresh = True
    else:
        letter = json.loads(path.read_text())
        fresh = False
    job = letter["request_id"]
    if fresh or input("已保留同一编号。回车只读，若上次中断，输入 1 仅重试原编号：").strip() == "1":
        safe(body(call("capabilities")))
        first = body(call("submit_letter", **letter))
        need(first["job_id"] == job and not first["may_print_immediately"], "请核对回执")
        if fresh:
            need(not first["replayed"] and first["awaiting_local_approval"], "首投状态异常")
            second = body(call("submit_letter", **letter))
            need(second["job_id"] == job and second["content_hash"] == first["content_hash"] and
                 second["replayed"], "重试不一致")
            report("PASS 同号重放")
    items = body(call("jobs", limit=50))["items"]
    need(sum(j["job_id"] == job for j in items) == 1, "最近 50 条中未找到唯一任务")
    status = body(call("status", job_id=job))
    need(not status["device_ack"] and not status["operator_seen"], "请核对手机，已有设备或出纸记录")
    report("任务",job[:8],"仅一条，设备接收和人工确认均为否")
    if status["stage"] != "APPROVED":
        report("请在手机确认并留档，保持断开。再次运行时回车只读。")
        return
    for view in ("layout","device"):
        r = call("preview",job_id=job,view=view,**({} if view=="layout" else {"snapshot_hash":layout["layout_hash"]}))
        meta = body(r)
        need(meta["job_id"]==job and meta["view"]==view, "校样不匹配")
        if view=="layout":
            layout = meta
        need(meta["snapshot_id"]==layout["snapshot_id"], "归档不一致")
        png=image(r)
        dest=Path.home()/("AgentMailbox-"+job[:8]+"-"+view+".png")
        if not dest.exists():
            with dest.open("xb") as out:
                out.write(png)
        need(dest.read_bytes()==png,"同名文件内容不同")
        report("PASS",dest.name,meta["width_px"],"×",meta["height_px"])


if __name__ == "__main__":
    if sys.argv[1:] == ["--fixture"]:
        import runpy
        runpy.run_path("tools/public-fixture.py",run_name="__main__",init_globals={"client":globals()})
    else:
        try:
            owner()
        except Stop as error:
            sys.exit(str(error))
        except (Exception,KeyboardInterrupt):
            sys.exit("已停止，请核对地址、网络及账户设置。未输出请求或响应内容。")
