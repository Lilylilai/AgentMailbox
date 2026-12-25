package org.agentmailbox.app.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.AdminTest.*;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.HttpAdapter.*;
import static org.agentmailbox.app.core.Json.*;
import static org.agentmailbox.app.core.Mailbox.Key.of;
import static org.agentmailbox.app.core.TransportTest.E;

/** Exercise the published HTTP vectors. Inject newly issued secrets in memory only. */
public final class ProtocolTest {
    static final String HOST = "mailbox.example.com";
    static final String SUBMIT = "mailbox_submit", PROFILE = "mailbox_profile",
            STATUS = "mailbox_status", PREVIEW = "mailbox_preview";
    static final String RECEIVED = "{\"job_id\":\"" + E.id + "\",\"state\":\"RECEIVED\"}";
    static final byte[] VECTORS;
    static {
        try { VECTORS = Files.readAllBytes(Path.of("contracts/http-mcp-v1.json")); }
        catch (IOException ex) { throw new ExceptionInInitializerError(ex); }
    }

    static HttpAdapter api(Mailbox q) { return new HttpAdapter(new Remote(q), HOST); }
    static byte[] utf(String s) { return s.getBytes(UTF_8); }
    static String text(Response r) { return new String(r.body(), UTF_8); }

    static Header auth(String name, byte[] token) {
        byte[] prefix = utf("Bearer ");
        byte[] b = Arrays.copyOf(prefix, prefix.length + token.length);
        System.arraycopy(token, 0, b, prefix.length, token.length);
        Header h = new Header(name, b);
        Arrays.fill(b, (byte) 0);
        return h;
    }

    static final class Input {
        String method, target;
        Map<String,Object> headers, body;
        byte[] raw;
        Input(String name) {
            var v = object(object(readRpc(VECTORS)).get(name));
            method = str(v.get("method"));
            target = str(v.get("target"));
            headers = object(v.get("headers"));
            if (v.containsKey("body")) body = object(v.get("body"));
        }
        Map<String,Object> params() { return object(body.get("params")); }
        Map<String,Object> args() { return object(params().get("arguments")); }
        Input header(String k, String v) {
            if (v == null) headers.remove(k);
            else headers.put(k,v);
            return this;
        }
        byte[] payload() { return raw != null ? raw : body == null ? new byte[0] : utf(encodeRpc(body)); }
        Response send(HttpAdapter api, byte[] token, Header... extra) {
            List<Header> h = new ArrayList<>();
            headers.forEach((k,v) -> h.add(new Header(k,utf(str(v)))));
            if (token != null) h.add(auth("aUtHoRiZaTiOn",token));
            h.addAll(Arrays.asList(extra));
            Request request = new Request(method,target,h,payload());
            Response r = api.handle(request);
            eq(r.headers().get("Cache-Control"),"no-store");
            eq(r.headers().get("Content-Length"),Integer.toString(r.body().length));
            eq(r.headers().get("X-Content-Type-Options"),"nosniff");
            if (r.status() == 401) eq(r.headers().get("WWW-Authenticate"),"Bearer");
            boolean png = target.endsWith("/preview") && r.status() == 200;
            eq(r.headers().get("Content-Type"), r.status() == 202 ? null : png ? Remote.PNG : Remote.JSON);
            int limit = target.equals("/mcp") ? MCP_IMAGE : png ? Remote.Operation.PREVIEW.responseLimit : Remote.MAX_JSON;
            eq(r.body().length <= limit,true);
            if (token != null && token.length >= 32) {
                eq(contains(r.body(),token),false);
                eq(contains(utf(request + h.toString() + r + r.headers()),token),false);
            }
            return r;
        }
    }

    static Response send(HttpAdapter api, byte[] token, String vector) { return new Input(vector).send(api,token); }
    static void denied(Response r, int status, String error) {
        eq(r.status(),status);
        eq(text(r).equals("{\"error\":\"" + error + "\"}"),true);
    }
    static Map<String,Object> result(Response r) {
        eq(r.status(),200);
        var rpc = object(readRpc(r.body()));
        eq(rpc.get("jsonrpc"),"2.0");
        eq(rpc.containsKey("id"),true);
        return object(rpc.get("result"));
    }
    static void rpcError(Response r, int status, int code) {
        eq(r.status(),status);
        var rpc = object(readRpc(r.body()));
        eq(object(rpc.get("error")).get("code").toString(),Integer.toString(code));
        eq(rpc.containsKey("result"),false);
    }
    static Map<String,Object> content(Response r, boolean error) {
        var res = result(r);
        eq(res.get("isError"),error);
        var items = array(res.get("content"));
        eq(items.size(),1);
        return object(items.get(0));
    }
    static String tool(Response r, boolean error) {
        var block = content(r,error);
        eq(block.get("type"),"text");
        return str(block.get("text"));
    }
    static void business(Response r, String error) {
        eq(tool(r,true).equals("{\"error\":\"" + error + "\"}"),true);
    }

    static void discovery() throws Exception {
        test("legacy initialize, empty notification, list and call without session state", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q);
                var init = send(api,t,"init");
                eq(result(init).get("protocolVersion"),Mcp.LEGACY);
                eq(init.headers().containsKey("Mcp-Session-Id"),false);
                var ack = send(api,t,"initialized");
                eq(ack.status(),202);
                eq(ack.body().length,0);
                var list = result(send(api,t,"legacyList"));
                eq(list.containsKey("resultType"),false);
                eq(list.get("tools"),result(send(api,t,"list")).get("tools"));
                eq(tool(send(api,t,"legacyCall"),false),text(send(api,t,"profile")));
            }
        });
        test("modern discovery, nine closed schemas, no implicit PROFILE on discovery", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q,Right.QUERY_OWN);
                var discover = send(api,t,"discover");
                eq(object(readRpc(discover.body())).get("id"),"discover-1");
                eq(result(discover).get("supportedVersions"),List.of(Mcp.MODERN,Mcp.LEGACY));
                var list = send(api,t,"list");
                eq(list.body().length <= MCP_JSON,true);
                eq(result(list).get("resultType"),"complete");
                var names = new ArrayList<>();
                for (Object o : array(result(list).get("tools"))) {
                    var definition = object(o);
                    var schema = object(definition.get("inputSchema"));
                    eq(schema.get("additionalProperties"),false);
                    String name = str(definition.get("name"));
                    names.add(name);
                    if(Letter.NAME.equals(name)) { eq(array(schema.get("required")),List.of("request_id","body")); continue; }
                    if(Discovery.NAMES.contains(name)) {
                        eq(object(definition.get("annotations")).get("readOnlyHint"),true);
                        continue;
                    }
                    var args = new Input(name).args();
                    eq(args.keySet().containsAll(array(schema.get("required"))),true);
                    eq(object(schema.get("properties")).keySet().containsAll(args.keySet()),true);
                }
                eq(names,List.of(Letter.NAME,SUBMIT,STATUS,PREVIEW,PROFILE,"mailbox_capabilities","mailbox_catalog","mailbox_asset_preview","mailbox_jobs"));
                business(send(api,t,PROFILE),"FORBIDDEN");
                var full = issue(q);
                var ok = new Input(PROFILE).header("Mcp-Name","=?base64?" + Base64.getEncoder().encodeToString(utf(PROFILE)) + "?=");
                eq(tool(ok.send(api,full),false),"{\"agent_id\":\"demo\",\"display_name\":\"测试端\"}");
            }
        });
        test("version, method, name and client metadata checked before submission", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q);
                for (String key : List.of("MCP-Protocol-Version","Mcp-Method","Mcp-Name"))
                    for (String value : new String[]{null,"wrong"})
                        rpcError(new Input(SUBMIT).header(key,value).send(api,t),400,-32020);
                var v = new Input(SUBMIT).header("MCP-Protocol-Version","2099-12-31");
                object(v.params().get("_meta")).put("io.modelcontextprotocol/protocolVersion","2099-12-31");
                rpcError(v.send(api,t),400,-32022);
                var missing = new Input(SUBMIT);
                object(missing.params().get("_meta")).remove("io.modelcontextprotocol/clientInfo");
                rpcError(missing.send(api,t),400,-32602);
                var bad = new Input(SUBMIT).header("Mcp-Name","=?base64?!!?=");
                rpcError(bad.send(api,t),400,-32020);
                eq(q.jobs().isEmpty(),true);
            }
        });
        test("invalid JSON, duplicates, batch, notifications, unknown method/tool and injected args", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q);
                for (byte[] raw : List.of(utf("{"),utf("{\"id\":1,\"id\":2}"),new byte[]{(byte)0xff},
                        utf("[".repeat(20) + "]".repeat(20)))) {
                    var v = new Input(SUBMIT);
                    v.raw = raw;
                    rpcError(v.send(api,t),400,-32700);
                }
                var batch = new Input("list");
                batch.raw = utf("[]");
                rpcError(batch.send(api,t),400,-32600);
                var notify = new Input(SUBMIT);
                notify.body.remove("id");
                rpcError(notify.send(api,t),400,-32600);
                var unknown = new Input("list").header("Mcp-Method","admin/create");
                unknown.body.put("method","admin/create");
                rpcError(unknown.send(api,t),404,-32601);
                var fake = new Input(SUBMIT).header("Mcp-Name","mailbox_admin");
                fake.params().put("name","mailbox_admin");
                rpcError(fake.send(api,t),400,-32602);
                var inject = new Input(SUBMIT);
                inject.args().put("agent_id","other");
                rpcError(inject.send(api,t),400,-32602);
                eq(q.jobs().isEmpty(),true);
            }
        });
    }

    static void boundary() throws Exception {
        test("every vector requires one valid Bearer, including discovery and initialized", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var token = issue(q);
                var invalid = token.clone();
                invalid[0] = (byte)(invalid[0] == 'A' ? 'B' : 'A');
                for (String name : object(readRpc(VECTORS)).keySet()) {
                    denied(send(api,null,name),401,"UNAUTHENTICATED");
                    denied(send(api,invalid,name),401,"UNAUTHENTICATED");
                    denied(new Input(name).send(api,token,auth("Authorization",token)),400,"INVALID_HEADER");
                }
                for (String value : List.of("Bearer ","Basic x","Bearer a,b","Bearer  x","Bearer x y"))
                    denied(new Input("profile").header("Authorization",value).send(api,null),401,"UNAUTHENTICATED");
                eq(q.jobs().isEmpty(),true);
            }
        });
        test("reject query, proxy identity, cookies, smuggling headers and untrusted hosts/origins", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q);
                for (String name : List.of("submit",SUBMIT)) {
                    for (String h : List.of("Cookie","Proxy-Authorization","X-User","Forwarded","X-Forwarded-For",
                            "X-Agent-Id","X-Api-Key","Transfer-Encoding","X-HTTP-Method-Override","Authorization "))
                        denied(new Input(name).header(h,"x").send(api,t),400,"INVALID_HEADER");
                    for (String suffix : List.of("?access_token=x","?","%3f","#access","?agent_id=demo")) {
                        var r = new Input(name);
                        r.target += suffix;
                        denied(r.send(api,t),400,"INVALID_REQUEST");
                    }
                    denied(new Input(name).header("User-Agent","x\r\nx").send(api,t),400,"INVALID_HEADER");
                    denied(new Input(name).header("Origin","null").send(api,t),403,"FORBIDDEN");
                    denied(new Input(name).header("Host",HOST+".invalid").send(api,t),403,"FORBIDDEN");
                    denied(new Input(name).header("Host",null).send(api,t),403,"FORBIDDEN");
                }
                eq(q.jobs().isEmpty(),true);
                eq(new Input("profile").header("Origin","https://"+HOST).send(api,t).status(),200);
            }
        });
        test("exact methods, paths, framing, accept and content type", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q);
                for (String name : List.of("submit",SUBMIT)) {
                    for (String mime : new String[]{null,"text/plain","application/json; charset=latin1"})
                        denied(new Input(name).header("Content-Type",mime).send(api,t),415,"UNSUPPORTED_MEDIA_TYPE");
                    denied(new Input(name).header("Content-Length","0").send(api,t),400,"INVALID_REQUEST");
                    var wrong = new Input(name);
                    wrong.method = "GET";
                    var r = wrong.send(api,t);
                    denied(r,405,"METHOD_NOT_ALLOWED");
                    eq(r.headers().get("Allow"),"POST");
                }
                for (String path : List.of("/api/v1/admin","/api/v1/jobs/bad","/mcp/","/api/v1/profile/")) {
                    var wrong = new Input("profile");
                    wrong.target = path;
                    denied(wrong.send(api,t),404,"NOT_FOUND");
                }
                for (String accept : new String[]{null,"application/json","text/event-stream","*/*"})
                    denied(new Input(SUBMIT).header("Accept",accept).send(api,t),406,"NOT_ACCEPTABLE");
                var get = new Input("profile");
                get.raw = utf("{}");
                denied(get.send(api,t),400,"INVALID_REQUEST");
                eq(q.jobs().isEmpty(),true);
            }
        });
        test("exact REST and RPC byte ceilings, embedded envelope limit, header and response limits", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q);
                for (String name : List.of("submit",SUBMIT)) {
                    var v = new Input(name);
                    int limit = name.equals(SUBMIT) ? MCP_BYTES : Envelope.MAX_BYTES;
                    v.raw = new byte[limit+1];
                    denied(v.send(api,t),413,"REQUEST_LIMIT");
                    v.raw = null;
                    byte[] data = v.payload();
                    v.raw = Arrays.copyOf(data,limit);
                    Arrays.fill(v.raw,data.length,limit,(byte)' ');
                    eq(v.send(api,t).status(),200);
                }
                var inner = new Input(SUBMIT);
                inner.args().put("envelope"," ".repeat(Envelope.MAX_BYTES+1));
                business(inner.send(api,t),"REQUEST_LIMIT");
                denied(new Input("profile").header("User-Agent","x".repeat(HEADER_BYTES)).send(api,t),431,"HEADER_LIMIT");
                denied(new Input("profile").send(api,t,new Header[HEADER_COUNT]),431,"HEADER_LIMIT");
                ready(q,E,false);
                var tiny = new HttpAdapter(new Remote(q,Remote.MAX_JSON),HOST);
                denied(send(tiny,t,"preview"),500,"RESPONSE_LIMIT");
                business(send(tiny,t,PREVIEW),"RESPONSE_LIMIT");
                for (int limit : List.of(MCP_JSON,MCP_IMAGE)) {
                    eq(HttpAdapter.json(200,new byte[limit],limit).status(),200);
                    denied(HttpAdapter.json(200,new byte[limit+1],limit),500,"RESPONSE_LIMIT");
                }
            }
        });
        test("public errors and string representations omit secrets, body, paths and traces", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = new HttpAdapter(new Remote(q,b -> {
                    throw new IllegalStateException("private/store Café java.lang.Exception");
                }),HOST);
                var t = issue(q);
                for (String name : List.of("submit",SUBMIT))
                    denied(send(api,t,name),401,"UNAUTHENTICATED");
                var bad = new Input(SUBMIT);
                bad.body.put("id","/private/store");
                rpcError(bad.send(api(q),t),400,-32600);
                bad.body.put("id",1);
                bad.args().put("envelope","private/store Café");
                var r = bad.send(api(q),t);
                business(r,"INVALID_FORMAT");
                eq(text(r).contains("Café") || text(r).contains("store"),false);
            }
        });
    }

    static void delivery() throws Exception {
        test("lost REST reply after atomic replace, restart, MCP retry with sibling token, replay again", () ->
            TransportTest.diskCase(dir -> {
                var fault = new InterruptingStore(new FileStore(dir));
                byte[] a, b;
                try (var q = fresh(fault)) {
                    a = issue(q);
                    b = issue(q);
                    fault.after = true;
                    denied(send(api(q),a,"submit"),503,"UNAVAILABLE");
                }
                for (int restart = 1; restart <= 2; restart++) {
                    try (var q = reopen(new FileStore(dir),NOW.plusSeconds(restart))) {
                        var api = api(q);
                        eq(tool(send(api,b,SUBMIT),false),RECEIVED);
                        eq(text(send(api,a,"submit")),RECEIVED);
                        eq(tool(send(api,a,STATUS),false),RECEIVED);
                        eq(text(send(api,b,"status")),RECEIVED);
                        eq(q.jobs().size(),1);
                        eq(q.local(of(E)).history().size(),1);
                    }
                }
            }));
        test("REST to MCP concurrent retries and one pending slot, conflicting resealed envelope", () -> {
            try (var q = fresh(new Store.Memory())) {
                q.admin(ADMIN).update(DEMO,"name",new Grant(ALL.rights(),1,B.hard()));
                var api = api(q);
                byte[] a = issue(q), b = issue(q);
                eq(text(send(api,a,"submit")),RECEIVED);
                var work = new ArrayList<Callable<Void>>();
                for (int i=0; i<20; i++) {
                    work.add(() -> { eq(tool(send(api,b,SUBMIT),false),RECEIVED); return null; });
                    work.add(() -> { eq(text(send(api,a,"submit")),RECEIVED); return null; });
                }
                var pool = Executors.newFixedThreadPool(8);
                try { for (var f : pool.invokeAll(work)) f.get(); }
                finally { pool.shutdownNow(); }
                var changed = editable(E);
                changed.put("border","tile");
                var conflict = seal(changed);
                var post = new Input("submit");
                var call = new Input(SUBMIT);
                post.raw = conflict.bytes();
                call.args().put("envelope",new String(post.raw,UTF_8));
                denied(post.send(api,a),409,"ID_CONFLICT");
                business(call.send(api,b),"ID_CONFLICT");
                post.raw = note().bytes();
                denied(post.send(api,b),429,"PENDING_LIMIT");
                eq(q.jobs().size(),1);
                eq(q.local(of(E)).history().size(),1);
            }
        });
        test("manual import then MCP, retries return the current approved state", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q);
                q.paste(E.bytes());
                business(send(api,t,STATUS),"FORBIDDEN");
                eq(tool(send(api,t,SUBMIT),false),RECEIVED);
                q.review(of(E));
                q.approve(of(E),R,false);
                var receipt = text(send(api,t,"submit"));
                eq(receipt,RECEIVED.replace("RECEIVED","WAITING_FOR_PRINTER"));
                eq(tool(send(api,t,SUBMIT),false),receipt);
                eq(q.jobs().size(),1);
                eq(q.local(of(E)).sources().size(),2);
            }
        });
        test("wrong scope, impersonation, cross-owner and absent job use public errors", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var admin = q.admin(ADMIN);
                admin.create(OTHER,"Other",ALL);
                var t = admin.issue(OTHER,RIGHTS,END).take();
                var narrow = issue(q,Right.PROFILE);
                ready(q,E,false);
                for (byte[] key : List.of(t,narrow)) {
                    for (String v : List.of("status","preview","submit")) {
                        denied(send(api,key,v),403,"FORBIDDEN");
                        business(send(api,key,"mailbox_"+v),"FORBIDDEN");
                    }
                }
                var absent = new Input(STATUS);
                absent.args().put("job_id",note().id);
                business(absent.send(api,t),"FORBIDDEN");
                eq(q.jobs().size(),1);
            }
        });
        test("revoked, expired, disabled and offline access on both protocols", () -> {
            var store = new Store.Memory();
            byte[] sibling;
            try (var q = fresh(store)) {
                var admin = q.admin(ADMIN);
                var issued = admin.issue(DEMO,RIGHTS,END);
                var revoked = issued.take();
                sibling = issue(q);
                var api = api(q);
                admin.revoke(DEMO,issued.id());
                for (String name : List.of("profile",PROFILE,"list")) {
                    denied(send(api,revoked,name),401,"UNAUTHENTICATED");
                    eq(send(api,sibling,name).status(),200);
                }
                q.tunnel(TunnelState.OFFLINE);
                for (String name : List.of("profile",PROFILE,"list"))
                    denied(send(api,sibling,name),503,"TUNNEL_OFFLINE");
                q.tunnel(TunnelState.ONLINE);
                admin.setEnabled(DEMO,false);
                for (String name : List.of("profile",PROFILE,"list"))
                    denied(send(api,sibling,name),401,"UNAUTHENTICATED");
            }
            try (var q = reopen(store,NOW)) {
                q.admin(ADMIN).setEnabled(DEMO,true);
                eq(send(api(q),sibling,"profile").status(),200);
            }
            try (var q = reopen(store,END)) {
                for (String name : List.of("profile",PROFILE,"list"))
                    denied(send(api(q),sibling,name),401,"UNAUTHENTICATED");
            }
        });
    }

    static void images() throws Exception {
        test("preview before approval, pinned original bytes across three paths and disk restart", () ->
            TransportTest.diskCase(dir -> {
                byte[] t, original;
                try (var q = fresh(new FileStore(dir))) {
                    var api = api(q);
                    t = issue(q);
                    eq(text(send(api,t,"submit")),RECEIVED);
                    denied(send(api,t,"preview"),409,"PREVIEW_NOT_READY");
                    var early = new Input(PREVIEW);
                    early.args().remove("snapshot_hash");
                    business(early.send(api,t),"PREVIEW_NOT_READY");
                    q.review(of(E));
                    q.approve(of(E),R,false);
                    original = new Remote(q).handle(t,TransportTest.IMAGE).body();
                    eq(original.length,10175);
                    TransportTest.bytes(send(api,t,"preview").body(),original);
                }
                try (var q = reopen(new FileStore(dir),NOW)) {
                    var api = api(q);
                    var r = send(api,t,PREVIEW);
                    var image = content(r,false);
                    eq(image.get("type"),"image");
                    eq(image.get("mimeType"),Remote.PNG);
                    TransportTest.bytes(Base64.getDecoder().decode(str(image.get("data"))),original);
                    TransportTest.bytes(send(api,t,"preview").body(),original);
                    var stale = new Input(PREVIEW);
                    stale.args().put("snapshot_hash","0".repeat(64));
                    business(stale.send(api,t),"PREVIEW_STALE");
                }
            }));
        test("revoke during PNG generation or after MCP wrapping, never release the image", () -> {
            for (int at : List.of(2,3,4)) {
                try (var q = fresh(new Store.Memory())) {
                    ready(q,E,false);
                    var admin = q.admin(ADMIN);
                    var issued = admin.issue(DEMO,RIGHTS,END);
                    var t = issued.take();
                    var calls = new AtomicInteger();
                    var api = new HttpAdapter(new Remote(q,b -> {
                        if (calls.incrementAndGet() == at) admin.revoke(DEMO,issued.id());
                        return q.authenticate(b);
                    }),HOST);
                    denied(send(api,t,at == 2 ? "preview" : PREVIEW),401,"UNAUTHENTICATED");
                    eq(calls.get(),at);
                }
            }
        });
        test("last MCP gate rejects a rerender or permission change during Base64 wrapping", () -> {
            for (boolean invalidate : List.of(true,false)) {
                try (var q = fresh(new Store.Memory())) {
                    ready(q,E,false);
                    var t = issue(q);
                    var calls = new AtomicInteger();
                    var api = new HttpAdapter(new Remote(q,b -> {
                        if (calls.incrementAndGet() == 4) {
                            if (invalidate) q.invalidate(of(E));
                            else q.admin(ADMIN).update(DEMO,"name",new Grant(Set.of(Right.PROFILE),1,B.hard()));
                        }
                        return q.authenticate(b);
                    }),HOST);
                    business(send(api,t,PREVIEW),invalidate ? "PREVIEW_STALE" : "FORBIDDEN");
                    eq(calls.get(),4);
                }
            }
        });
    }

    static void edgeCases() throws Exception {
        test("UTF-8 framing, signed RPC id, legacy negotiation and metadata isolation", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q);
                var init = new Input("init");
                init.params().put("protocolVersion","2025-06-18");
                eq(result(init.send(api,t)).get("protocolVersion"),Mcp.LEGACY);
                var v = new Input(SUBMIT);
                v.body.put("id",-21);
                var meta = object(v.params().get("_meta"));
                meta.put("example.com/options",List.of(true,false,0.25));
                meta.put("example.com/agent","other");
                v.header("Content-Length",Integer.toString(v.payload().length));
                var r = v.send(api,t);
                eq(tool(r,false),RECEIVED);
                eq(object(readRpc(r.body())).get("id").toString(),"-21");
                eq(q.local(of(E)).owner(),DEMO.id());
                for (Object id : new Object[]{true,null,3.5,"x".repeat(43)}) {
                    var invalid = new Input(PROFILE);
                    invalid.body.put("id",id);
                    rpcError(invalid.send(api,t),400,-32600);
                }
            }
        });
        test("outer RPC JSON does not widen, normalize or repair inner Envelope v1", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = api(q);
                var t = issue(q);
                String raw = new String(E.bytes(),UTF_8);
                for (String wire : List.of(raw.replace("\"note\"","true"),raw.replace("\"note\"","null"),
                        raw.replace("\"note\"","1.0"),raw.replace("{","{\"job_id\":0,"))) {
                    var call = new Input(SUBMIT);
                    call.args().put("envelope",wire);
                    business(call.send(api,t),"INVALID_FORMAT");
                    var post = new Input("submit");
                    post.raw = utf(wire);
                    denied(post.send(api,t),400,"INVALID_FORMAT");
                }
                var changed = new Input(SUBMIT);
                changed.args().put("envelope",raw.replace("Café","other"));
                business(changed.send(api,t),"HASH_MISMATCH");
                eq(q.jobs().size(),0);
                var normalized = new Input(SUBMIT);
                normalized.args().put("envelope",raw.replace("Café","Cafe\u0301"));
                eq(tool(normalized.send(api,t),false),RECEIVED);
                eq(text(send(api,t,"submit")),RECEIVED);
                eq(q.jobs().size(),1);
            }
        });
        test("a crash in SENDING leaves both routes reporting UNCERTAIN without dispatch", () -> {
            var store = new Store.Memory();
            byte[] a,b;
            try (var q = fresh(store)) {
                a = issue(q);
                b = issue(q);
                eq(text(send(api(q),a,"submit")),RECEIVED);
                q.review(of(E));
                q.approve(of(E),R,true);
                q.printer(P);
                q.start(of(E),R);
            }
            try (var q = reopen(store,NOW)) {
                var api = api(q);
                q.printer(P);
                String expected = RECEIVED.replace("RECEIVED","UNCERTAIN");
                eq(tool(send(api,b,SUBMIT),false),expected);
                eq(text(send(api,a,"submit")),expected);
                eq(q.resumeOne().isPresent(),false);
                eq(q.jobs().size(),1);
            }
        });
    }

    public static void main(String[] args) throws Exception {
        discovery();
        boundary();
        delivery();
        images();
        edgeCases();
        System.out.println("PASS " + count + " protocol groups");
    }
}
