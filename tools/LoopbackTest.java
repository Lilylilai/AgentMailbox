package org.agentmailbox.app.core;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static java.nio.charset.StandardCharsets.*;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.Json.*;
import static org.agentmailbox.app.core.Mailbox.Key.of;
import static org.agentmailbox.app.core.TransportTest.E;

/** Exercise real TCP bytes, not a mock HTTP client. No fixture contains a credential. */
public class LoopbackTest {
    static int port;
    static final String HOST="127.0.0.1";
    static final AtomicInteger seen=new AtomicInteger();
    static final AtomicReference<String> share=new AtomicReference<>();
    record Reply(int status,Map<String,String> headers,byte[] body) {
        Map<String,Object> result() { return object(object(readRpc(body)).get("result")); }
    }
    static Socket connect() throws IOException { return new Socket(HOST,port); }
    static void closed() throws IOException {
        try (Socket unexpected=connect()) { throw new AssertionError("Still listening"); }
        catch (ConnectException expected) {}
    }
    static Thread start(Loopback server) {
        Thread t=new Thread(()->{
            try { server.serve(); }
            catch(IOException stopped) { if(server.listening()) throw new AssertionError(stopped); }
        });
        t.start();
        return t;
    }
    static Loopback bind(Mailbox box) throws IOException {
        return new Loopback(box,(agent,id)->agent.equals("demo") && id.equals(share.get()),port,
            code->seen.incrementAndGet());
    }
    static Reply call(byte[] token,String vector,String extra) throws Exception {
        return exchange(token,new ProtocolTest.Input(vector),extra,false);
    }
    static Reply exchange(byte[] token,ProtocolTest.Input v,String extra,boolean drop) throws Exception {
        try (Socket socket=connect()) {
            socket.setSoTimeout(5000);
            var out=socket.getOutputStream();
            var buf=new StringBuilder(v.method+" "+v.target+" HTTP/1.1\r\n");
            v.header("Host",HOST+":"+port);
            v.headers.forEach((key,val)->buf.append(key+": "+val+"\r\n"));
            out.write(buf.toString().getBytes(US_ASCII));
            if(token!=null) {
                out.write("Authorization: Bearer ".getBytes(US_ASCII));
                out.write(token);
                out.write("\r\n".getBytes(US_ASCII));
            }
            byte[] body=v.payload();
            out.write((extra+"Content-Length: "+body.length+"\r\n\r\n").getBytes(US_ASCII));
            out.write(body);
            if(drop) return null;
            byte[] raw=socket.getInputStream().readAllBytes();
            if(token!=null) eq(AdminTest.contains(raw,token),false);
            int n=new String(raw,ISO_8859_1).indexOf("\r\n\r\n");
            String[] lines=new String(raw,0,n,US_ASCII).split("\r\n");
            Map<String,String> values=new HashMap<>();
            for(int i=1;i<lines.length;i++) {
                String[] parts=lines[i].split(": ",2);
                values.put(parts[0],parts[1]);
            }
            eq(values.get("Cache-Control"),"no-store");
            eq(values.get("Content-Length"),""+(raw.length-n-4));
            return new Reply(Integer.parseInt(lines[0].split(" ")[1]),values,Arrays.copyOfRange(raw,n+4,raw.length));
        }
    }

    static byte[] image(Mailbox q,byte[] token,Envelope e) throws Exception {
        var before=q.local(of(e));
        var rest=new ProtocolTest.Input("preview");
        rest.target=rest.target.replace(E.id,e.id);
        var r=exchange(token,rest,"",false);
        eq(r.status,200);
        var mcp=new ProtocolTest.Input("mailbox_preview");
        mcp.args().put("job_id",e.id);
        mcp.args().put("snapshot_hash",before.approved().snapshotHash());
        var rpc=exchange(token,mcp,"",false).result();
        eq(rpc.get("isError"),false);
        var blocks=array(rpc.get("content"));
        eq(blocks.size(),2);
        eq(object(blocks.get(0)).get("type"),"text");
        var png=object(blocks.get(1));
        eq(png.get("type"),"image");
        eq(png.get("mimeType"),"image/png");
        var info=object(rpc.get("structuredContent"));
        eq(info.get("print_state"),before.state().name());
        eq(info.get("job_id"),e.id);
        eq(info.get("content_hash"),e.hash);
        eq(info.get("width_px").toString(),"384");
        eq(info.get("height_px").toString(),""+before.approved().rows());
        eq(info.get("raster_hash"),before.approved().snapshotHash());
        eq(info.get("snapshot_id"),e.id+"_"+before.approved().snapshotHash());
        eq(object(info.get("device_profile")).get("revision"),P.revision());
        eq(r.headers.get("X-Raster-Hash"),info.get("raster_hash"));
        eq(r.headers.get("Content-Type"),"image/png");
        eq(r.headers.get("ETag"),"\""+Album.sha(r.body)+"\"");
        TransportTest.bytes(r.body,q.album().png(str(info.get("snapshot_id"))));
        TransportTest.bytes(r.body,Base64.getDecoder().decode(str(png.get("data"))));
        eq(q.local(of(e)),before);
        System.out.println("PASS socket PNG "+before.state()+" bytes="+r.body.length+" raster="+info.get("raster_hash"));
        return r.body;
    }

    public static void main(String[] args) throws Exception {
        try(ServerSocket free=new ServerSocket(0,1,InetAddress.getByName(HOST))) { port=free.getLocalPort(); }
        closed();
        TransportTest.diskCase(dir -> {
            byte[] token;
            Raster plate=R;
            if(args.length>0) {
                byte[] packed=Files.readAllBytes(Path.of(args[0]));
                plate=new Raster(P,packed.length/48,packed);
            }
            try (var q=AdminTest.fresh(new FileStore(dir)); var server=bind(q)) {
                q.tunnel(TunnelState.OFFLINE);
                var thread=start(server);
                try(var other=bind(q)) { throw new AssertionError("Missing conflict"); } catch(BindException ok) {}
                var admin=q.admin(ADMIN);
                var issued=admin.issue(DEMO,AdminTest.RIGHTS,AdminTest.END);
                token=issued.take();
                admin.create(OTHER,"other",ALL);
                byte[] second=admin.issue(OTHER,AdminTest.RIGHTS,AdminTest.END).take();
                eq(call(null,"profile","").status,401);
                for(String header:List.of("Authorization: Bearer duplicate","Cookie: name=value",
                        "X-Forwarded-User: test","Proxy-Authorization: test","Transfer-Encoding: chunked",
                        "Content-Length: 0","Authorization : test"))
                    eq(call(token,"profile",header+"\r\n").status,400);
                var query=new ProtocolTest.Input("profile");
                query.target+="?token=invalid";
                eq(exchange(token,query,"",false).status,400);
                eq(call(token,"profile","Origin: https://foreign.invalid\r\n").status,403);
                eq(call(token,"profile","").status,200);
                eq(call(token,"init","").result().get("protocolVersion"),Mcp.LEGACY);
                eq(call(token,"initialized","").status,202);
                for(String key:List.of("legacyList","list"))
                    eq(array(call(token,key,"").result().get("tools")).size(),9);
                eq(call(token,"discover","").status,200);
                eq(call(token,"mailbox_profile","").result().get("isError"),false);
                exchange(token,new ProtocolTest.Input("submit"),"",true);
                for(int i=0;i<100 && q.jobs().isEmpty();i++) Thread.sleep(10);
                eq(q.jobs().size(),1);
                eq(call(token,"mailbox_submit","").result().get("isError"),false);
                eq(q.jobs().size(),1);
                eq(call(token,"status","").status,200);
                eq(call(token,"preview","").status,409);
                eq(call(second,"status","").status,403);
                eq(call(second,"preview","").status,403);
                eq(call(AdminTest.issue(q,Right.PROFILE),"preview","").status,403);
                System.out.println("PASS bind, framing, isolation, discovery, lost REST response -> MCP retry");
                q.review(of(E));
                q.approve(of(E),plate,false,"{\"font_id\":\"serif\",\"border_id\":\"C\"}");
                byte[] png=image(q,token,E);
                var stale=new ProtocolTest.Input("mailbox_preview");
                stale.args().put("snapshot_hash","0".repeat(64));
                eq(exchange(token,stale,"",false).result().get("isError"),true);
                var unknown=new ProtocolTest.Input("preview");
                unknown.target=unknown.target.replace(E.id,UUID.randomUUID().toString());
                eq(exchange(token,unknown,"",false).status,404);
                if(args.length>1) Files.write(Path.of(args[1]),png);
                var tiny=new Remote(q,(agent,id)->false,256);
                var limit=tiny.handle(token,TransportTest.IMAGE);
                eq(limit.error(),"RESPONSE_LIMIT");
                eq(read(limit.body()).get("width_px"),384);
                q.printer(P);
                image(q,token,E);
                AlbumTest.pixels(png,q.start(of(E),plate));
                q.lost(of(E));
                image(q,token,E);
                eq(q.resumeOne().isPresent(),false);
                for(boolean fail:List.of(true,false)) {
                    var e=note();
                    q.submit(DEMO,e.bytes(),AdminTest.RIGHTS,true);
                    q.review(of(e));
                    q.approve(of(e),R,false);
                    if(fail) q.failBeforeSend(of(e));
                    else {
                        q.start(of(e),R);
                        q.deviceAck(of(e));
                        image(q,token,e);
                        q.confirmPaper(of(e));
                    }
                    image(q,token,e);
                }
                var manual=editable(note());
                manual.remove("agent_id"); manual.put("source","manual");
                var local=seal(manual);
                AlbumTest.local(q,local,R,"{}");
                var request=new ProtocolTest.Input("preview");
                request.target=request.target.replace(E.id,local.id);
                eq(exchange(token,request,"",false).status,403);
                share.set(local.id+"_"+R.snapshotHash());
                image(q,token,local);
                eq(exchange(second,request,"",false).status,403);
                share.set(null);
                eq(exchange(token,request,"",false).status,403);
                admin.setEnabled(DEMO,false);
                eq(call(token,"preview","").status,401);
                admin.setEnabled(DEMO,true);
                image(q,token,E);
                admin.revoke(DEMO,issued.id());
                eq(call(token,"preview","").status,401);
                token=AdminTest.issue(q);
                server.close(); thread.join(2000); eq(thread.isAlive(),false);
            }
            closed();
            try(var q=AdminTest.reopen(new FileStore(dir),NOW);var server=bind(q)) {
                var thread=start(server);
                image(q,token,E);
                q.removeImage(ADMIN,E.id+"_"+plate.snapshotHash());
                eq(call(token,"preview","").status,409);
                eq(q.local(of(E)).state(),JobState.UNCERTAIN);
                server.close(); thread.join(2000); eq(thread.isAlive(),false);
            }
            closed();
            try(var q=AdminTest.reopen(new FileStore(dir),AdminTest.END);var server=bind(q)) {
                var thread=start(server);
                eq(call(token,"profile","").status,401);
                server.close(); thread.join(2000); eq(thread.isAlive(),false);
            }
            closed();
            System.out.println("PASS stop/restart, revoked/expired, removed snapshot, exchanges="+seen.get());
        });
    }
}
