"""Isolated relay for PublicBearerTest. No public binding, tunnel, phone or real credentials."""
import asyncio, base64, http.client, io, json, logging, ssl, subprocess, sys, tempfile, threading
from pathlib import Path
from http.server import BaseHTTPRequestHandler, HTTPServer
import httpx
from mcp.client.streamable_http import streamable_http_client
from mcp import ClientSession

logging.disable(logging.CRITICAL)
cfg=json.loads(input())
assert cfg["url"]=="https://mailbox.example.com/mcp/bearer"
class Relay(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass
    def do_POST(self):
        assert self.path=="/mcp/bearer"
        fields={k:v for k,v in self.headers.items() if k.lower() not in ("host","x-mailbox-pipe","x-forwarded-proto")}
        fields.update({"Host":"mailbox.example.com","X-Mailbox-Pipe":cfg["pipe"],"X-Forwarded-Proto":"https"})
        upstream=http.client.HTTPConnection("127.0.0.1",18766,timeout=18)
        try:
            upstream.request("POST",self.path,self.rfile.read(int(fields["Content-Length"])),fields)
            r=upstream.getresponse()
            self.send_response(r.status)
            for k,v in r.getheaders():
                self.send_header(k,v)
            self.end_headers()
            self.wfile.write(r.read())
        finally:
            upstream.close()

async def test(url,ctx):
    token=cfg["token"]
    call=client["connect"](url,token,ctx)
    assert client["body"](call("profile"))["display_name"]=="测试助手"
    async with httpx.AsyncClient(headers={"Authorization":"Bearer "+token},verify=ctx,trust_env=False) as h:
        async with streamable_http_client(url,http_client=h) as (rx,tx,_), ClientSession(rx,tx) as session:
            await session.initialize()
            assert len((await session.list_tools()).tools)==9
            async def tool(name,**params):
                r=await session.call_tool("mailbox_"+name,params)
                return r.model_dump(mode="json",exclude_none=True)
            async def ok(name,**params):
                return client["body"](await tool(name,**params))
            assert (await ok("profile"))["display_name"]=="测试助手"
            client["safe"](await ok("capabilities"))
            stickers=(await ok("catalog",kind="stickers"))["items"]
            borders=(await ok("catalog",kind="borders"))["items"]
            assert len(borders)==6
            asset=stickers[0]["id"]
            client["image"](await tool("asset_preview",asset_id=asset,size=96))
            args=client["plan"](asset,borders[0]["id"])
            first=await ok("submit_letter",**args)
            replay=await ok("submit_letter",**args)
            assert first["awaiting_local_approval"] and not first["may_print_immediately"]
            assert replay["replayed"] and not first["replayed"] and first["content_hash"]==replay["content_hash"]
            job=first["job_id"]
            assert job==replay["job_id"]==args["request_id"]
            assert [j["job_id"] for j in (await ok("jobs"))["items"]]==[job]
            assert (await ok("status",job_id=job))["state"]=="RECEIVED"
            client["body"](await tool("preview",job_id=job),"PREVIEW_NOT_READY")
            client["report"]("PASS SDK 测试助手",job[:8],first["layout_summary"],first["border_id"],"one job replay=false,true")
            print("approve",flush=True)
            proofs=json.loads(input())
            state=await ok("status",job_id=job)
            assert state["stage"]=="APPROVED" and state["state"]=="WAITING_FOR_PRINTER"
            assert not state["operator_seen"] and not state["device_ack"]
            for view,width in (("layout",384),("device",1248)):
                r=await tool("preview",job_id=job,view=view,snapshot_hash=proofs["layout"])
                meta=client["body"](r)
                assert meta["raster_hash"]==proofs[view] and meta["width_px"]==width
                assert meta["snapshot_id"]==job+"_"+proofs["layout"]
                png=client["image"](r)
                assert int.from_bytes(png[16:20],"big")==width
                assert int.from_bytes(png[20:24],"big")==meta["height_px"]
                client["report"]("PASS SDK",view,width,meta["height_px"],"no device_ack, no operator_seen")

with tempfile.TemporaryDirectory() as d:
    key,cert=Path(d)/"key",Path(d)/"cert"
    subprocess.run(["openssl","req","-newkey","rsa:2048","-nodes","-x509","-days","1","-subj","/CN=localhost",
                    "-addext","subjectAltName=IP:127.0.0.1","-keyout",key,"-out",cert],stderr=subprocess.DEVNULL,check=True)
    tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(cert,key)
    with HTTPServer(("127.0.0.1",0),Relay) as server:
        server.socket=tls.wrap_socket(server.socket,server_side=True)
        threading.Thread(target=server.serve_forever,daemon=True).start()
        try:
            asyncio.run(test("https://127.0.0.1:%d/mcp/bearer"%server.server_port,ssl.create_default_context(cafile=cert)))
        finally:
            server.shutdown()
