package org.agentmailbox.app.core;

import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.ProtocolTest.*;
import static org.agentmailbox.app.core.Json.*;

public final class TypographyTest {
    static Map<String,Object> letter(String type,Object size) throws Exception {
        var m=editable(Envelope.parse(sample("valid")));
        var b=new TreeMap<String,Object>();
        b.put("type",type);
        if(type.equals("verse")) b.put("lines",List.of("春天","","来信"));
        else b.put("text","春天来信");
        b.put("text_size",size);
        m.put("blocks",List.of(b));
        return m;
    }
    static byte[] canonical(Map<String,Object> m) {
        var wire=new TreeMap<>(m);
        wire.put("content_hash",digest(encode(m)));
        return encode(wire).getBytes(UTF_8);
    }
    public static void main(String[] args) throws Exception {
        TransportTest.diskCase(dir->{try(var q=AdminTest.fresh(new FileStore(dir))) {
            var api=new HttpAdapter(new Remote(q,DiscoveryTest.host,Loopback.MAX_PNG),HOST);
            var key=AdminTest.issue(q);
            var features=DiscoveryTest.readResult(api,key,"capabilities",Map.of());
            eq(encodeRpc(features.get("typography")),encodeRpc(Envelope.TextSize.profile()));
            var classic=Envelope.parse(sample("valid"));
            eq(new String(classic.bytes(),UTF_8).contains("text_size"),false);
            var post=new Input("submit");
            post.raw=classic.bytes();
            eq(post.send(api,key).status(),200);
            var variants=new HashSet<String>();
            for (String s:List.of("compact","standard","large","display")) {
                var e=seal(letter("heading",s));
                eq(Envelope.parse(e.bytes()).blocks.get(0).textSize().name(),s);
                variants.add(e.hash);
            }
            eq(variants.size(),4);
            for (String type:List.of("paragraph","verse","salutation","signature","closing","date")) {
                for(String s:List.of("compact","standard","large")) seal(letter(type,s));
                post.raw=canonical(letter(type,"display"));
                denied(post.send(api,key),400,"INVALID_FORMAT");
                business(DiscoveryTest.call(api,key,"submit",Map.of("envelope",new String(post.raw,UTF_8))),"INVALID_FORMAT");
            }
            for(Object bad:List.of("18px","18pt","18mm","font:16px","",18,"-1","1.5",true)) {
                var m=letter("heading",bad);
                expect("INVALID_FORMAT",()->Envelope.seal(encodeRpc(m).getBytes(UTF_8)));
            }
            for (var wrong:List.of(Map.of("type","paragraph","text","信","size","L"),
                    Map.of("type","sticker","slot","center","size","L","text_size","large","asset_id","cat"),
                    Map.of("type","spacer","size","L"),Map.of("type","spacer","text_size","large"),
                    Map.of("type","divider","size","S"),Map.of("type","divider","text_size","compact"))) {
                var m=editable(classic);m.put("blocks",List.of(wrong));
                expect("INVALID_FORMAT",()->seal(m));
            }
            var first=letter("paragraph","standard");
            first.put("job_id",UUID.randomUUID().toString());
            post.raw=seal(first).bytes();
            eq(post.send(api,key).status(),200);
            var larger=letter("paragraph","large");
            larger.put("job_id",first.get("job_id"));
            post.raw=seal(larger).bytes();
            denied(post.send(api,key),409,"ID_CONFLICT");
            business(DiscoveryTest.call(api,key,"submit",Map.of("envelope",new String(post.raw,UTF_8))),"ID_CONFLICT");
            eq(q.jobs().size(),2);
            eq(DiscoveryTest.prepared.get(),2);
        }});
        System.out.println("PASS typography discovery, v1 legacy, all block roles, format errors and REST/MCP hash conflicts");
    }
}
