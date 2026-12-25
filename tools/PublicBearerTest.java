package org.agentmailbox.app.core;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.*;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.Json.*;
import static org.agentmailbox.app.core.OAuthServer.*;
import static org.agentmailbox.app.core.OAuthTest.*;
import static org.agentmailbox.app.core.BorderPortTest.TEST_AGENT;

/** Disposable gateway and phone-side approval. Secrets cross only an anonymous subprocess pipe. */
public final class PublicBearerTest {
    static LoopbackTest.Reply call(Origin origin,String token,String name,Map<String,Object> args) throws Exception {
        var q=new ProtocolTest.Input("legacyCall");
        q.params().put("name","mailbox_"+name);
        q.params().put("arguments",args);
        return wire(origin,BEARER_PATH,null,token,q);
    }
    static void forbidden(Origin origin,String token,String name,Map<String,Object> args) throws Exception {
        var reply=call(origin,token,name,args);
        eq(reply.status(),200);
        var r=reply.result();
        eq(r.get("isError"),true);
        eq(object(readRpc(str(object(array(r.get("content")).get(0)).get("text")).getBytes(UTF_8))).get("error"),"FORBIDDEN");
    }
    static void otherPaths(Origin c,String oauth,byte[] local) throws Exception {
        eq(rpc(c,oauth,"mailbox_profile").result().get("isError"),false);
        eq(LoopbackTest.call(local,"mailbox_profile","").result().get("isError"),false);
    }
    static String secret(LocalAdmin.Issued i) {return new String(i.take(),US_ASCII);}
    static void run(Path dir) throws Exception {
        byte[] local;
        String token,narrow,other,revoked,plain;
        var rights=EnumSet.of(Right.SUBMIT,Right.PROFILE,Right.PREVIEW,Right.QUERY_OWN);
        try(var box=new Mailbox(new FileStore(dir),CLOCK,B,id->true)) {
            var a=box.admin(ADMIN);
            a.create(TEST_AGENT,"测试助手",ALL);
            a.create(DEMO,"Demo",ALL);
            a.create(OTHER,"另一账户",new Grant(rights,20,B.hard()));
            local=a.issueLocal(TEST_AGENT,true,null).take();
        }
        try(var box=new Mailbox(new FileStore(dir),CLOCK,B,id->true)) {
            var a=box.admin(ADMIN);
            eq(a.credentials(TEST_AGENT).get(0).publicBearer(),false);
            var scope=EnumSet.copyOf(rights); scope.add(Right.LOCAL_STICKERS);
            expect("DENIED",()->a.issuePublic(OTHER,scope,null));
            expect("INVALID_CREDENTIAL",()->a.issuePublic(TEST_AGENT,ALL.rights(),null));
            var first=a.issuePublic(TEST_AGENT,scope,null);
            token=secret(a.rotate(TEST_AGENT,first.id(),null));
            revoked=secret(first);
            narrow=secret(a.issuePublic(TEST_AGENT,Set.of(Right.PROFILE),null));
            plain=secret(a.issuePublic(TEST_AGENT,rights,null));
            other=secret(a.issuePublic(OTHER,rights,null));
        }
        try(var probe=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            LoopbackTest.port=probe.getLocalPort();
        }
        var fs=new FileStore(dir);
        var c=new Origin();
        var shares=BorderPortTest.HOST;
        try(var box=new Mailbox(fs,CLOCK,B,id->true); var tunnel=new Loopback(c);
            var loop=new Loopback(box,shares,LoopbackTest.port,code->{})) {
            var a=box.admin(ADMIN);
            var quick=new OAuthServer(box,fs,HOST,shares,false);
            eq(quick.publicBearerUrl(),"");
            expect("NAMED_REQUIRED",()->quick.setPublicBearer(true));
            quick.close();
            // Force a switch cycle in the unlocked render interval before journal commit.
            var race=new OAuthServer[1];
            var probeShares=new Remote.LocalShares() {
                public boolean mayRead(String agent,String snapshot) {return false;}
                public Remote.Prepared prepare(Principal p,Envelope e,boolean oauth) {
                    eq(oauth,false);
                    race[0].setPublicBearer(false);
                    race[0].setPublicBearer(true);
                    return new Remote.Prepared(new byte[]{1},()->{throw new AssertionError("stale submit");});
                }
                public Map<String,Object> geometry(String agent) {return Map.of("direct",true);}
            };
            race[0]=new OAuthServer(box,fs,HOST,probeShares,true);
            race[0].setPublicBearer(true);
            c.attach(HOST,race[0]);
            LoopbackTest.start(tunnel);LoopbackTest.start(loop);
            var caps=object(call(c,token,"capabilities",Map.of()).result().get("structuredContent"));
            eq(caps.get("account_direct"),true);eq(caps.get("direct"),false);
            eq(call(c,token,"submit_letter",Map.of("request_id",UUID.randomUUID().toString(),"body","换闸测试")).status(),401);
            eq(box.jobs().size(),0);
            race[0].close();c.close();
            System.err.println("PASS switch off/on during render rejects stale commit, direct override");
            var server=new OAuthServer(box,fs,HOST,shares,(client,url)->CLIENT.equals(client)&&CALLBACK.equals(url),true);
            eq(server.publicBearerUrl(),BASE+BEARER_PATH);
            c.attach(HOST,server);
            var oauth=str(exchange(c,begin(server,c,"mailbox:profile",DEMO)).get("access_token"));
            eq(server.publicBearerEnabled(),false);
            eq(call(c,token,"profile",Map.of()).status(),401);
            otherPaths(c,oauth,local);
            server.setPublicBearer(true);
            otherPaths(c,oauth,local);
            for(String bad:Arrays.asList(null,Origin.random(),new String(local,US_ASCII),revoked,oauth)) {
                var denied=call(c,bad,"profile",Map.of());
                eq(denied.status(),401);
                eq(denied.headers().get("WWW-Authenticate"),"Bearer");
                eq(read(denied.body()).get("error"),"UNAUTHENTICATED");
            }
            eq(LoopbackTest.call(token.getBytes(US_ASCII),"mailbox_profile","").status(),401);
            eq(rpc(c,token,"mailbox_profile").status(),401);
            eq(rpc(c,token,"profile").status(),401);
            eq(wire(null,BEARER_PATH,null,token,new ProtocolTest.Input("list")).status(),403);
            eq(wire(c,BEARER_PATH,null,token,new ProtocolTest.Input("list"),"Authorization: Bearer dummy\r\n").status(),403);
            eq(wire(c,BEARER_PATH+"?token=dummy",null,null,new ProtocolTest.Input("list")).status(),404);
            var asset="mbx_"+"0".repeat(32);
            var letter=Map.<String,Object>of("request_id",UUID.randomUUID().toString(),"body","权限检查",
                "stickers",List.of(Map.of("asset_id",asset,"size","S","slot","below_body")));
            for(String no:List.of(plain,other,narrow)) {
                forbidden(c,no,"catalog",Map.of("kind","stickers"));
                forbidden(c,no,"asset_preview",Map.of("asset_id",asset));
                forbidden(c,no,"submit_letter",letter);
            }
            a.setLocalStickers(TEST_AGENT,false);
            forbidden(c,token,"submit_letter",letter);
            a.setLocalStickers(TEST_AGENT,true);
            eq(box.jobs().size(),0);
            System.err.println("PASS default off, Quick blocked, route isolation, rotation/reopen, 401 and scoped FORBIDDEN");
            var client=new ProcessBuilder(System.getenv().getOrDefault("MBX_PYTHON","python3"),"tools/check-public.py","--fixture")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try(var out=new PrintWriter(client.getOutputStream(),true,UTF_8);
                var in=new BufferedReader(new InputStreamReader(client.getInputStream(),UTF_8))) {
                out.println(encodeRpc(Map.of("pipe",c.pipe(),"url",server.publicBearerUrl(),"token",token)));
                eq("approve".equals(in.readLine()),true);
                eq(box.jobs().size(),1);
                var j=box.ownJobs(TEST_AGENT).get(0);
                eq(j.state(),JobState.RECEIVED);
                var page=object(readRpc(fs.frozen(j)));
                var layout=object(page.get("layout"));
                int rows=((Number)page.get("height")).intValue();
                eq(layout.get("border_id"),j.envelope().border.name());
                eq(array(layout.get("stickers")).size(),1);
                var raster=new Raster(P,rows,BorderPortTest.decode(page.get("packed")));
                byte[] nativeBytes=BorderPortTest.decode(page.get("native")),padded=new byte[rows*3*156];
                for(int y=0;y<rows*3;y++) System.arraycopy(nativeBytes,y*144,padded,y*156+6,144);
                var device=new Raster(new Budget.Profile(1248,300,P.revision()),rows*3,padded);
                BorderPortTest.devices.put(j.id()+"_"+raster.snapshotHash(),device);
                var key=Mailbox.Key.of(j.envelope());
                box.review(key);box.approve(key,raster,false,encodeRpc(layout));
                var job=Map.<String,Object>of("job_id",j.id());
                for(String no:List.of(other,narrow)) {
                    forbidden(c,no,"status",job);
                    for(String view:List.of("layout","device"))
                        forbidden(c,no,"preview",Map.of("job_id",j.id(),"view",view));
                }
                eq(array(object(call(c,other,"jobs",Map.of()).result().get("structuredContent")).get("items")).size(),0);
                out.println(encodeRpc(Map.of("layout",raster.snapshotHash(),"device",device.snapshotHash())));
                eq(client.waitFor(40,java.util.concurrent.TimeUnit.SECONDS),true);
                eq(client.exitValue(),0);
            } finally {client.destroyForcibly();}
            eq(box.jobs().size(),1);
            var spare=a.issuePublic(TEST_AGENT,rights,null);
            String temporary=secret(spare);
            eq(call(c,temporary,"profile",Map.of()).status(),200);
            a.revoke(TEST_AGENT,spare.id());
            eq(call(c,temporary,"profile",Map.of()).status(),401);
            eq(call(c,token,"profile",Map.of()).status(),200);
            server.setPublicBearer(false);
            eq(call(c,token,"profile",Map.of()).status(),401);
            otherPaths(c,oauth,local);
            server.setPublicBearer(true);
            eq(call(c,temporary,"profile",Map.of()).status(),401);
            eq(call(c,token,"profile",Map.of()).status(),200);
            server.close();c.close();
            eq(server.publicBearerEnabled(),false);
            System.err.println("PASS account isolation, local approval, separate revocation, switch OFF, OAuth and local before/during/after");
        }
    }
    public static void main(String[] args) throws Exception {
        TransportTest.diskCase(PublicBearerTest::run);
    }
}
