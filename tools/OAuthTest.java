package org.agentmailbox.app.core;

import java.util.*;
import java.net.*;
import java.time.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.io.*;
import java.util.regex.*;
import static java.nio.charset.StandardCharsets.*;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.HttpAdapter.*;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.Json.*;
import static org.agentmailbox.app.core.OAuthServer.*;
import static org.agentmailbox.app.core.Mailbox.Key.of;
import static org.agentmailbox.app.core.TransportTest.E;

public class OAuthTest {
    static final String HOST="mailbox.example.com", BASE="https://"+HOST, AUD=BASE+"/mcp";
    static final String VERIFIER="a".repeat(64);
    static String args(String... pairs) {
        StringJoiner out=new StringJoiner("&");
        for(int i=0;i<pairs.length;i+=2)out.add(pairs[i]+"="+URLEncoder.encode(pairs[i+1],UTF_8));
        return out.toString();
    }
    static LoopbackTest.Reply wire(Origin cap,String path,String data,String token,ProtocolTest.Input v) throws Exception {
        return wire(cap,path,data,token,v,data==null?"":"Origin: "+BASE+"\r\n");
    }
    static LoopbackTest.Reply wire(Origin cap,String path,String data,String token,ProtocolTest.Input v,String extra) throws Exception {
        try(Socket s=new Socket("127.0.0.1",Origin.PORT)) {
            s.setSoTimeout(3000);
            String method=v!=null?v.method:data==null?"GET":"POST";
            byte[] payload=v!=null?v.payload():data==null?new byte[0]:data.getBytes(UTF_8);
            StringBuilder h=new StringBuilder(method+" "+path+" HTTP/1.1\r\nHost: "+HOST+"\r\nX-Forwarded-Proto: https\r\n");
            if(cap!=null)h.append("X-Mailbox-Pipe: "+cap.pipe()+"\r\n");
            if(data!=null)h.append("Content-Type: application/x-www-form-urlencoded\r\n");
            h.append(extra);
            if(token!=null)h.append("Authorization: Bearer "+token+"\r\n");
            if(v!=null) v.headers.forEach((k,val)->{if(!k.equalsIgnoreCase("host") && !k.equalsIgnoreCase("content-length"))h.append(k+": "+val+"\r\n");});
            OutputStream o=s.getOutputStream();
            o.write((h+"Content-Length: "+payload.length+"\r\n\r\n").getBytes(US_ASCII));
            o.write(payload);o.flush();
            byte[] b=s.getInputStream().readAllBytes();
            String raw=new String(b,ISO_8859_1);
            int n=raw.indexOf("\r\n\r\n");
            String[] lines=raw.substring(0,n).split("\r\n");
            Map<String,String> headers=new HashMap<>();
            for(int i=1;i<lines.length;i++){String[] kv=lines[i].split(": ",2); headers.put(kv[0],kv[1]);}
            return new LoopbackTest.Reply(Integer.parseInt(lines[0].split(" ")[1]),headers,Arrays.copyOfRange(b,n+4,b.length));
        }
    }
    static LoopbackTest.Reply rpc(Origin cap,String token,String name) throws Exception {
        var v=new ProtocolTest.Input(name);
        return wire(cap,v.target,null,token,v);
    }
    static String ticket(Origin cap,String scope) throws Exception {
        String proof=Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(VERIFIER.getBytes(US_ASCII)));
        String path="/authorize?"+args("response_type","code","client_id",CLIENT,"redirect_uri",CALLBACK,
            "scope",scope,"state","a-value","resource",AUD,"code_challenge",proof,"code_challenge_method","S256");
        eq(wire(cap,path.replace("S256","plain"),null,null,null).status(),400);
        var html=wire(cap,path,null,null,null);
        eq(html.status(),200);
        Matcher ticket=Pattern.compile("name=ticket value='(.+?)'").matcher(new String(html.body(),UTF_8));
        eq(ticket.find(),true);
        eq(html.headers().get("Referrer-Policy"),"strict-origin");
        eq(html.headers().get("Content-Security-Policy").contains("form-action 'self' https://chatgpt.com"),true);
        return args("ticket",ticket.group(1));
    }
    static String begin(OAuthServer auth,Origin cap,String scope,Agent agent) throws Exception {
        return begin(auth,cap,scope,agent,"Origin: "+BASE+"\r\n");
    }
    static String begin(OAuthServer auth,Origin cap,String scope,Agent agent,String headers) throws Exception {
        String form=ticket(cap,scope);
        var consent=auth.requests().get(0);
        var waiting=wire(cap,"/continue",form,null,null,headers);
        eq(waiting.status(),200);
        eq(waiting.headers().get("Referrer-Policy"),"strict-origin");
        eq(waiting.headers().get("Cache-Control"),"no-store");
        eq(waiting.headers().containsKey("Location"),false);
        eq(new String(waiting.body(),UTF_8).contains("name=ticket"),true);
        auth.decide(consent.match(),agent);
        if(headers.isEmpty()) {
            for(String bad:List.of("https://other.example.com",BASE+"/","null","",BASE+".example.org")) {
                var rejected=wire(cap,"/continue",form,null,null,"Origin: "+bad+"\r\n");
                eq(rejected.status(),400);
                eq(read(rejected.body()).equals(Map.of("error","invalid_request")),true);
                eq(auth.lastFailure(),StageCode.CONTINUE_ORIGIN_MISMATCH);
            }
            eq(wire(null,"/continue",form,null,null,"").status(),403);
            eq(wire(cap,"/continue",form,null,null,"Cookie: dummy=1\r\n").status(),403);
            eq(wire(cap,"/continue",form,null,null,"Origin: "+BASE+"\r\nOrigin: "+BASE+"\r\n").status(),403);
            eq(wire(cap,"/continue",form,"dummy",null,"").status(),400);
            eq(wire(cap,"/continue",form,null,null,"Authorization: \r\n").status(),400);
            eq(wire(cap,"/continue",args("ticket",Origin.random()),null,null,"").status(),400);
            eq(auth.lastFailure(),StageCode.CONTINUE_TICKET_INVALID);
        }
        var r=wire(cap,"/continue",form,null,null,headers);
        eq(r.status(),303);
        eq(r.headers().get("Referrer-Policy"),"no-referrer");
        eq(r.headers().get("Cache-Control"),"no-store");
        String location=r.headers().get("Location");
        eq(location.startsWith(CALLBACK+"?code="),true);
        eq(location.contains("state=a-value&iss="),true);
        eq(wire(cap,"/continue",form,null,null,headers).status(),400);
        eq(auth.lastFailure(),StageCode.CONTINUE_TICKET_INVALID);
        return args("grant_type","authorization_code","client_id",CLIENT,"redirect_uri",CALLBACK,"resource",AUD,
            "code",location.split("code=")[1].split("&")[0],"code_verifier",VERIFIER);
    }
    static String refresh(String token) {return args("grant_type","refresh_token","refresh_token",token,"resource",AUD,"client_id",CLIENT);}
    static Map<String,Object> exchange(Origin c,String input) throws Exception {
        var r=wire(c,"/token",input,null,null);
        eq(r.status(),200);return read(r.body());
    }
    static volatile String blocked;
    static final Remote.LocalShares policy=new Remote.LocalShares() {
        public boolean mayRead(String agent,String id) { return false; }
        public boolean ownerAllowed(String id) { return !id.equals(blocked); }
    };
    static OAuthServer auth(FileStore store,Mailbox box) throws Exception {
        return new OAuthServer(box,store,HOST,policy,(client,url)->CLIENT.equals(client) && CALLBACK.equals(url));
    }
    static String refresh,access;
    static void cross(Mailbox box,Origin cap,String[] args) throws Exception {
        byte[] local=box.admin(ADMIN).issue(DEMO,AdminTest.RIGHTS,null).take();
        try(ServerSocket free=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))){LoopbackTest.port=free.getLocalPort();}
        try(var listener=new Loopback(box,policy,LoopbackTest.port,status->{})) {
            Thread thread=LoopbackTest.start(listener);
            box.tunnel(TunnelState.OFFLINE);
            eq(rpc(cap,new String(local,US_ASCII),"profile").status(),401);
            eq(LoopbackTest.call(access.getBytes(US_ASCII),"profile","").status(),401);
            eq(rpc(cap,access,"init").status(),200);
            eq(array(rpc(cap,access,"list").result().get("tools")).size(),9);
            LoopbackTest.exchange(local,new ProtocolTest.Input("submit"),"",true);
            eq(rpc(cap,access,"mailbox_submit").result().get("isError"),false);
            eq(rpc(cap,access,"submit").status(),200);
            eq(LoopbackTest.call(local,"mailbox_submit","").result().get("isError"),false);
            eq(box.jobs().size(),1);
            eq(rpc(cap,access,"mailbox_status").result().get("isError"),false);
            byte[] packed=args.length>0?Files.readAllBytes(Path.of(args[0])):new byte[156*200];
            if(args.length==0)for(int y=0;y<200;y++)System.arraycopy(R.packed(),48*y,packed,156*y+54,48);
            boolean logical=args.length>3 && args[3].equals("logical");
            var profile=new Budget.Profile(logical?384:1248,logical?203:300,args.length>1?Files.readString(Path.of(args[1])).trim():"test_c2");
            Raster r=new Raster(profile,packed.length/(profile.widthDots()/8),packed);
            box.review(of(E)); box.approve(of(E),r,false);
            var rest=rpc(cap,access,"preview");
            eq(rest.status(),200);
            eq(rpc(cap,access,"mailbox_preview").result().get("isError"),true);
            var query=new ProtocolTest.Input("mailbox_preview");
            query.args().put("snapshot_hash",r.snapshotHash());
            var reply=wire(cap,query.target,null,access,query).result();
            var meta=object(reply.get("structuredContent"));
            eq(meta.get("raster_hash"),rest.headers().get("X-Raster-Hash"));
            eq(meta.get("print_state"),"WAITING_FOR_PRINTER");
            eq(meta.get("width_px").toString(),logical?"384":"1248");
            byte[] png=Base64.getDecoder().decode(str(object(array(reply.get("content")).get(1)).get("data")));
            TransportTest.bytes(rest.body(),png);
            TransportTest.bytes(LoopbackTest.call(local,"preview","").body(),png);
            TransportTest.bytes(box.album().png(str(meta.get("snapshot_id"))),png);
            box.printer(profile);box.printer(null);box.printer(profile);
            eq(box.resumeOne().isPresent(),false);
            AlbumTest.pixels(png,box.start(of(E),r));
            box.deviceAck(of(E));
            var ack=object(rpc(cap,access,"mailbox_status").result().get("structuredContent"));
            eq(ack.get("stage"),"COMPLETION_UNVERIFIED");
            eq(ack.get("operator_seen"),false);eq(ack.get("device_ack"),true);
            box.observePaper(of(E),"PRIVATE-NOTE");
            var seen=rpc(cap,access,"mailbox_status").result();
            eq(object(seen.get("structuredContent")).get("operator_seen"),true);
            eq(seen.toString().contains("PRIVATE-NOTE"),false);
            eq(rpc(cap,access,"mailbox_submit").result().get("isError"),false);
            eq(LoopbackTest.call(local,"submit","").status(),200);
            eq(box.jobs().size(),1);
            eq(box.local(of(E)).state(),JobState.DEVICE_ACCEPTED);
            try {box.start(of(E),r);throw new AssertionError("double send");}catch(IllegalStateException expected){}
            TransportTest.bytes(rpc(cap,access,"preview").body(),png);
            blocked=str(meta.get("snapshot_id"));
            eq(rpc(cap,access,"preview").status(),403);
            eq(LoopbackTest.call(local,"preview","").status(),403);
            eq(wire(cap,query.target,null,access,query).result().get("isError"),true);
            eq(box.local(of(E)).state(),JobState.DEVICE_ACCEPTED);
            blocked=null;
            TransportTest.bytes(rpc(cap,access,"preview").body(),png);
            if(args.length>2) {
                Files.write(Path.of(args[2]+".png"),png);
                Files.writeString(Path.of(args[2]+".json"),encodeRpc(meta)+"\n");
            }
            listener.close(); thread.join(2000);
            System.out.println("PASS local + remote REST/MCP deduplication, exactly one Dispatch, immutable "+profile.widthDots()+"-dot PNG");
        }
    }
    static final class TestClock extends Clock {
        volatile Instant at=NOW;
        public Instant instant(){return at;}
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId z){return Clock.fixed(at,z);}
    }
    static void expiry() throws Exception {
        TransportTest.diskCase(dir->{
            TestClock clock=new TestClock();
            var fs=new FileStore(dir);
            Origin cap=new Origin();
            try(var box=new Mailbox(fs,clock,B,"cat"::equals);var socket=new Loopback(cap)) {
                box.admin(ADMIN).create(DEMO,"test",ALL);
                var auth=auth(fs,box);cap.attach(HOST,auth);
                Thread t=LoopbackTest.start(socket);
                String form=ticket(cap,"mailbox:profile");
                auth.decide(auth.requests().get(0).match(),DEMO);
                clock.at=NOW.plusSeconds(300);
                auth.requests(); // native UI may purge the expired ticket first
                var expired=wire(cap,"/continue",form,null,null,"");
                eq(expired.status(),400);
                eq(read(expired.body()).equals(Map.of("error","invalid_request")),true);
                eq(auth.lastFailure(),StageCode.CONTINUE_TICKET_EXPIRED);
                socket.close();t.join(2000);
            }
        });
    }
    static void stickerPolicy() throws Exception {
        TransportTest.diskCase(dir -> {
            var fs = new FileStore(dir);
            var cap = new Origin();
            try (var box = AdminTest.fresh(fs); var tunnel = new Loopback(cap)) {
                var admin = box.admin(ADMIN);
                admin.setLocalStickers(DEMO, false);
                var oauth = auth(fs, box);
                cap.attach(HOST, oauth);
                Thread thread = LoopbackTest.start(tunnel);
                try {
                    String token = str(exchange(cap, begin(oauth,cap,"mailbox:submit",DEMO)).get("access_token"));
                    var letter = make("note",List.of(paragraph("来信"),image("L")));
                    var call = new ProtocolTest.Input("mailbox_submit");
                    call.args().put("envelope",new String(letter.bytes(),UTF_8));
                    var post = new ProtocolTest.Input("submit");
                    post.raw = letter.bytes();
                    eq(rpc(cap,token,"mailbox_submit").result().get("isError"),false);
                    var denied = wire(cap,call.target,null,token,call).result();
                    eq(denied.get("isError"),true);
                    eq(object(array(denied.get("content")).get(0)).get("text"),"{\"error\":\"FORBIDDEN\"}");
                    eq(box.jobs().size(),1);
                    admin.setLocalStickers(DEMO,true);
                    eq(admin.accounts().get(0).grant(),ALL);
                    for (String readOnly : List.of("mailbox:profile","mailbox:status","mailbox:preview",
                            "mailbox:profile mailbox:status mailbox:preview")) {
                        String read = str(exchange(cap,begin(oauth,cap,readOnly,DEMO)).get("access_token"));
                        eq(rpc(cap,read,"submit").status(),403);
                        eq(wire(cap,post.target,null,read,post).status(),403);
                        eq(wire(cap,call.target,null,read,call).result().get("isError"),true);
                    }
                    eq(box.jobs().size(),1);
                    eq(wire(cap,call.target,null,token,call).result().get("isError"),false);
                    eq(wire(cap,post.target,null,token,post).status(),200);
                    eq(box.jobs().size(),2);
                    var key = of(letter);
                    box.printer(P);
                    box.review(key);
                    box.approve(key,R,false);
                    eq(box.resumeOne().isEmpty(),true);
                    eq(box.start(key,R).key(),key);
                    box.deviceAck(key);
                    box.confirmPaper(key);
                    String full = str(exchange(cap,begin(oauth,cap,
                        "mailbox:profile mailbox:submit mailbox:status mailbox:preview",DEMO)).get("access_token"));
                    eq(wire(cap,call.target,null,full,call).result().get("isError"),false);
                    eq(box.local(key).state(),JobState.DEVICE_ACCEPTED);
                    eq(box.jobs().size(),2);
                    expect("NOT_READY", () -> box.start(key,R));
                    admin.setLocalStickers(DEMO,false);
                    eq(wire(cap,post.target,null,token,post).status(),401);
                    eq(box.local(key).state(),JobState.DEVICE_ACCEPTED);
                } finally {
                    tunnel.close(); thread.join(2000); oauth.close();
                }
            }
            try (var restored = AdminTest.reopen(new FileStore(dir),NOW)) {
                eq(restored.admin(ADMIN).accounts().get(0).grant().rights().contains(Right.LOCAL_STICKERS),false);
                eq(restored.jobs().size(),2);
            }
        });
        System.out.println("PASS OAuth submit + account sticker grant, read isolation, retries and revocation");
    }
    public static void main(String[] args) throws Exception {
        stickerPolicy();
        expiry();
        String cimd="{\"client_id\":\""+CLIENT+"\",\"redirect_uris\":[\""+CALLBACK+"\"],\"token_endpoint_auth_methods_supported\":[\"none\",\"private_key_jwt\"]}";
        eq(validCimd(CLIENT,CALLBACK,cimd.getBytes(UTF_8)),true);
        eq(validCimd(CLIENT,CALLBACK+"x",cimd.getBytes(UTF_8)),false);
        TransportTest.diskCase(dir->{
            var fs=new FileStore(dir);
            Origin c=new Origin();
            try(var box=AdminTest.fresh(fs);var tunnel=new Loopback(c)) {
                var oauth=auth(fs,box);
                c.attach(HOST,oauth);
                Thread t=LoopbackTest.start(tunnel);
                eq(wire(null,c.health(),null,null,null).status(),403);
                eq(c.verified(new String(wire(c,c.health(),null,null,null).body(),US_ASCII)),true);
                eq(wire(c,"/.well-known/oauth-authorization-server",null,null,null).status(),200);
                eq(wire(c,"/.well-known/oauth-protected-resource/mcp",null,null,null).status(),200);
                var anon=rpc(c,null,"init");
                eq(anon.status(),401);
                eq(anon.headers().get("WWW-Authenticate").contains("resource_metadata"),true);
                String failed=begin(oauth,c,"mailbox:profile",DEMO);
                eq(wire(c,"/token",failed.replace(VERIFIER,"z".repeat(64)),null,null).status(),400);
                eq(oauth.lastFailure(),StageCode.TOKEN_INVALID_GRANT);
                eq(wire(c,"/token","missing=fields",null,null).status(),400);
                eq(oauth.lastFailure(),StageCode.TOKEN_INVALID_REQUEST);
                eq(wire(c,"/token","client_assertion=unsupported",null,null).status(),400);
                eq(wire(c,"/revoke","token=dummy","dummy",null).status(),400);
                String form=begin(oauth,c,"mailbox:profile",DEMO);
                String narrow=str(exchange(c,form).get("access_token"));
                eq(wire(c,"/token",form,null,null).status(),400);
                eq(rpc(c,narrow,"submit").status(),403);
                String full=begin(oauth,c,String.join(" ",SCOPES),DEMO,"");
                var issued=exchange(c,full);
                access=str(issued.get("access_token"));refresh=str(issued.get("refresh_token"));
                eq(rpc(c,access,"mailbox_profile").result().get("isError"),false);
                cross(box,c,args);
                eq(wire(c,"/revoke",args("token",narrow),null,null).status(),200);
                eq(rpc(c,narrow,"profile").status(),401);
                tunnel.close();t.join(2000);oauth.close();
            }
            for(Path p:Files.list(dir).filter(p->p.getFileName().toString().startsWith("sessions-")).toList()) {
                String bytes=Files.readString(p);eq(bytes.contains(refresh)||bytes.contains(access),false);
            }
            var f=new FileStore(dir);
            Origin c2=new Origin();
            try(var q=AdminTest.reopen(f,NOW.plusSeconds(370L*86400));var tunnel=new Loopback(c2)) {
                var oauth=auth(f,q);c2.attach(HOST,oauth);
                Thread t=LoopbackTest.start(tunnel);
                eq(rpc(c2,access,"profile").status(),401);
                eq(wire(c2,"/token",refresh(refresh).replace("mcp","other"),null,null).status(),400);
                var fresh=exchange(c2,args("grant_type","refresh_token","refresh_token",refresh,"client_id",CLIENT));
                String valid=str(fresh.get("access_token"));
                eq(rpc(c2,valid,"profile").status(),200);
                eq(wire(c2,"/token",refresh(refresh),null,null).status(),400);
                eq(rpc(c2,valid,"profile").status(),401);
                eq(wire(c2,"/token",refresh(str(fresh.get("refresh_token"))),null,null).status(),400);
                var again=exchange(c2,begin(oauth,c2,"mailbox:profile",DEMO));
                q.admin(ADMIN).setEnabled(DEMO,false);q.admin(ADMIN).setEnabled(DEMO,true);
                eq(rpc(c2,str(again.get("access_token")),"profile").status(),401);
                tunnel.close();t.join(2000);
            }
        });
        System.out.println("PASS /continue exact + absent Origin 303, waiting, mismatch, 300s expiry, forgery, replay, 5 local codes");
        System.out.println("PASS OAuth origin socket, client, PKCE, approval, expiry +370d, revoke, reuse, epoch");
    }
}
