package org.agentmailbox.app.core;

import java.security.*;
import java.util.*;
import static org.agentmailbox.app.core.HttpAdapter.*;
import static java.nio.charset.StandardCharsets.*;

/** Only the bundled child has the capability to forward to this listener. */
public final class Origin {
    public static final int PORT=18766;
    private final String pipe=random(), challenge=random(), reply=random();
    private volatile String host;
    private volatile Loopback.Handler handler;
    static String random() {
        byte[] b=new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
    public String pipe(){return pipe;}
    public String health(){return "/_mailbox/"+challenge;}
    public boolean verified(String body){return reply.equals(body);}
    public void attach(String hostname,Loopback.Handler h) {
        if(host!=null || !hostname.matches("[a-z0-9.-]{3,253}")) throw new IllegalStateException();
        handler=h;host=hostname;
    }
    public void close(){ host=null; handler=null; }
    Response handle(Request r) {
        var deny=error(403,"FORBIDDEN");
        if(host==null || r.headers==null) return deny;
        Map<String,String> fields=new HashMap<>();
        List<Header> filtered=new ArrayList<>();
        for(Header h:r.headers) {
            if(h.value==null || !h.name.matches("[a-zA-Z0-9-]+")) return deny;
            String k=h.name.toLowerCase(Locale.ROOT);
            String v=new String(h.value,US_ASCII);
            if(fields.put(k,v)!=null || !v.matches("[ -~]*")) return deny;
            switch(k) {
                case "x-mailbox-pipe","x-forwarded-proto","x-forwarded-for","cf-connecting-ip",
                    "cf-ipcountry","cf-ray","cf-visitor","cdn-loop","cf-warp-tag-id","cf-connecting-ipv6" -> {}
                case "cookie","proxy-authorization","forwarded","x-forwarded-user","x-auth-request-user" -> {return deny;}
                default -> filtered.add(h);
            }
        }
        if(!MessageDigest.isEqual(pipe.getBytes(US_ASCII),fields.getOrDefault("x-mailbox-pipe","").getBytes(US_ASCII))
            || !"https".equals(fields.get("x-forwarded-proto")) || !Objects.equals(host,fields.get("host"))) return deny;
        if(r.target.equals(health()) && r.method.equals("GET"))
            return new Response(200,"text/plain",reply.getBytes(US_ASCII),Map.of(),true);
        var active=handler;
        if(active==null) return error(401,"UNAUTHENTICATED");
        return active.handle(new Request(r.method,r.target,filtered,r.body));
    }
}
