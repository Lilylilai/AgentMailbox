package org.agentmailbox.app.core;

import java.time.Clock;
import java.util.*;
import java.util.zip.ZipFile;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.HttpAdapter.*;
import static org.agentmailbox.app.core.Json.*;

/** Run in a disposable Android shell process with the installed APK first on its classpath.
 * No application data or Bluetooth access. Only a temporary in-memory account. */
public final class InstalledProbe {
    static void check(boolean b) { if (!b) throw new AssertionError(); }
    static byte[] bytes(String s) { return s.getBytes(UTF_8); }
    static Map<String,Object> rpc(HttpAdapter api,byte[] key,String name,Map<String,Object> args) {
        List<Header> h=Arrays.asList(new Header("Host",bytes("mailbox.example.com")),
            new Header("Authorization",bytes("Bearer "+new String(key,UTF_8))),
            new Header("Content-Type",bytes("application/json")),
            new Header("Accept",bytes("application/json, text/event-stream")),
            new Header("MCP-Protocol-Version",bytes("2025-11-25")));
        Map<String,Object> req=new HashMap<>();
        req.put("id",1); req.put("jsonrpc","2.0");
        req.put("method",name==null?"tools/list":"tools/call");
        if(name!=null)req.put("params",Map.of("name","mailbox_"+name,"arguments",args));
        else req.put("params",Map.of());
        Response res=api.handle(new Request("POST","/mcp",h,bytes(encodeRpc(req))));
        if(res.status()!=200)throw new AssertionError(res.status());
        Map<String,Object> result=object(object(readRpc(res.body())).get("result"));
        if(name==null)return result;
        check(Boolean.FALSE.equals(result.get("isError")));
        return object(result.get("structuredContent"));
    }
    static byte[] asset(ZipFile z,String path) throws Exception {
        try(var in=z.getInputStream(z.getEntry("assets/design/"+path));
            var out=new java.io.ByteArrayOutputStream()) {
            byte[] b=new byte[4096]; int n;
            while((n=in.read(b))>0) out.write(b,0,n);
            return out.toByteArray();
        }
    }
    public static void main(String[] args) throws Exception {
        Budget budget=new Budget();
        Set<String> ids=new HashSet<>();
        Set<String> frames=new HashSet<>();
        try(var z=new ZipFile(args[0])) {
            for(Object raw:array(object(readRpc(asset(z,"original-stickers-v0.1/print-v1/manifest.json"))).get("assets")))
                ids.add(str(object(raw).get("asset_id")));
            for(Object raw:array(object(readRpc(asset(z,"original-borders-v0.1/manifest.json"))).get("borders")))
                frames.add(str(object(raw).get("border_id")));
        }
        check(ids.size()==16 && frames.size()==6);
        try(var box=new Mailbox(new Store.Memory(),Clock.systemUTC(),budget,ids::contains)) {
            Agent agent=new Agent("demo");
            LocalAdmin admin=box.admin(Administrator.LOCAL);
            admin.create(agent,"Demo",new Grant(EnumSet.allOf(Right.class),20,budget.hard()));
            byte[] key=admin.issueLocal(agent,true,null).take();
            Remote.LocalShares shares=new Remote.LocalShares() {
                public boolean mayRead(String id,String snapshot) {return false;}
                public Map<String,Object> geometry(String agent) {return Map.of("direct",false,"connected",false);}
            };
            HttpAdapter api=new HttpAdapter(new Remote(box,shares,Loopback.MAX_PNG),"mailbox.example.com");
            var tools=array(rpc(api,key,null,null).get("tools"));
            check(tools.size()==9);
            String help=str(object(tools.get(0)).get("description"));
            String[] lines=help.split("\\n");
            var note=object(readRpc(bytes(lines[1].substring(lines[1].indexOf('{')))));
            var example=object(readRpc(bytes(lines[2].substring(lines[2].indexOf('{')))));
            check("这是一张测试纸条。".equals(note.get("body")) && "阅读清单".equals(example.get("title")));
            check(ids.contains(object(array(example.get("stickers")).get(0)).get("asset_id")));
            check(frames.contains(example.get("border_id")));
            check(Boolean.FALSE.equals(rpc(api,key,"capabilities",Map.of()).get("direct")));
            System.out.println("PASS installed DEX: nine tools, both examples, 16 stickers, six borders, direct off");
            var receipt=rpc(api,key,"submit_letter",note);
            check(Boolean.TRUE.equals(receipt.get("awaiting_local_approval")));
            check(Boolean.TRUE.equals(rpc(api,key,"submit_letter",note).get("replayed")));
            check(box.jobs().size()==1);
            System.out.println("PASS installed DEX: local Bearer, one task, replay, waiting approval");
        }
    }
}
