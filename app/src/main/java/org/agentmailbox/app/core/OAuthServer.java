package org.agentmailbox.app.core;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.HttpAdapter.*;
import static org.agentmailbox.app.core.Json.*;
import static java.nio.charset.StandardCharsets.*;

/** Per-issuer OAuth public client. Session state shares the Mailbox lock with authorization. */
public final class OAuthServer implements Loopback.Handler {
    static final String CLIENT="https://chatgpt.com/oauth/client.json";
    static final String CALLBACK="https://chatgpt.com/connector_platform_oauth_redirect";
    static final List<String> SCOPES=Arrays.asList("mailbox:profile","mailbox:submit","mailbox:status","mailbox:preview");
    static final List<Right> RIGHTS=Arrays.asList(Right.PROFILE,Right.SUBMIT,Right.QUERY_OWN,Right.PREVIEW);
    private final String issuer,resource;
    private final Mailbox box;
    private final LocalAdmin admin;
    public static final String BEARER_PATH="/mcp/bearer";
    private final HttpAdapter adapter;
    private final String bearerHost;
    private final Remote.LocalShares shares;
    private volatile BearerSession bearerSession;

    // A fresh identity on every enable also invalidates work still rendering at switch-off.
    private final class BearerSession {
        final HttpAdapter route=new HttpAdapter(Remote.publicBearer(box,this::principal,shares),bearerHost);
        Principal principal(byte[] token) throws IOException {
            synchronized (box) {
                return !closed && bearerSession==this ? admin.authenticate(token,true) : null;
            }
        }
    }

    public boolean publicBearerEnabled() { return bearerSession!=null; }
    public String publicBearerUrl() { return bearerHost==null ? "" : issuer+BEARER_PATH; }

    // Native controls do not wait for rendering, printer I/O or journal operations.
    public synchronized void setPublicBearer(boolean enabled) {
        if (closed || bearerHost==null) throw new IllegalStateException("NAMED_REQUIRED");
        if (!enabled) bearerSession=null;
        else if (bearerSession==null) bearerSession=new BearerSession();
    }

    private final FileStore files;
    private final Path path;
    private final Client client;
    private boolean closed;
    // Enum only. Accessible to the phone UI, never serialized into OAuth replies or logs.
    public enum StageCode {
        CONTINUE_ORIGIN_MISMATCH, CONTINUE_TICKET_EXPIRED, CONTINUE_TICKET_INVALID,
        TOKEN_INVALID_REQUEST, TOKEN_INVALID_GRANT
    }
    private volatile StageCode lastFailure;
    public StageCode lastFailure() { return lastFailure; }
    // Keep only digests for recent expirations, even if the phone has already polled requests().
    private final Set<String> expired=new LinkedHashSet<>();
    private Response reject(StageCode stage,String error) {
        lastFailure=stage;
        return json(400,map("error",error));
    }
    private final Map<String,Pending> pending=new HashMap<>();
    private final Map<String,Pending> codes=new HashMap<>();
    private final Map<String,Map<String,Object>> sessions=new TreeMap<>();
    private static final class Pending {
        String client,redirect,state,scope,challenge,match;
        Agent agent;
        int epoch;
        boolean denied;
        Instant until;
    }
    public record Consent(String match,String scope,String issuer) {}
    public record Session(String id,String agent,String scope) {}
    interface Client { boolean matches(String id,String redirect) throws Exception; }
    public OAuthServer(Mailbox box,FileStore files,String host,Remote.LocalShares shares,boolean named) throws IOException {
        this(box,files,host,shares,OAuthServer::fetchClient,named);
    }
    public OAuthServer(Mailbox box,FileStore files,String host,Remote.LocalShares shares) throws IOException {
        this(box,files,host,shares,OAuthServer::fetchClient);
    }
    OAuthServer(Mailbox box,FileStore files,String host,Remote.LocalShares shares,Client client) throws IOException {
        this(box,files,host,shares,client,false);
    }
    OAuthServer(Mailbox box,FileStore files,String host,Remote.LocalShares shares,Client client,boolean named) throws IOException {
        this.box=box; this.files=files; this.client=client;
        admin=box.admin(Administrator.LOCAL);
        issuer="https://"+host; resource=issuer+"/mcp";
        adapter=new HttpAdapter(Remote.oauth(box,this::authenticate,Loopback.MAX_PNG,shares),host);
        bearerHost=named ? host : null;
        this.shares=shares;
        path=files.albumDirectory().resolve("sessions-"+digest(issuer)+".json");
        synchronized(box) {
            if(Files.exists(path)) {
                Map<String,Object> root=read(Files.readAllBytes(path));
                check(issuer.equals(root.get("issuer")));
                object(root.get("sessions")).forEach((k,v)->sessions.put(k,object(v)));
                if(sessions.values().removeIf(s->!live(s))) save();
            }
        }
    }
    private static boolean fetchClient(String id,String redirect) throws Exception {
        if(!id.matches("https://chatgpt[.]com/oauth/([a-zA-Z0-9_-]{1,128}/)?client[.]json")) return false;
        if(!redirect.startsWith("https://chatgpt.com/") || redirect.contains("#") || redirect.contains("?")) return false;
        HttpsURLConnection c=(HttpsURLConnection)new URL(id).openConnection();
        c.setInstanceFollowRedirects(false); c.setConnectTimeout(4000); c.setReadTimeout(4000);
        c.setUseCaches(false); c.setRequestProperty("Accept","application/json");
        try {
            if(c.getResponseCode()!=200 || c.getContentType()==null || !c.getContentType().startsWith("application/json")) return false;
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            try(InputStream in=c.getInputStream()) {
                byte[] b=new byte[2048];
                for(int n;(n=in.read(b))!=-1;) { check(out.size()+n<=65536);out.write(b,0,n); }
            }
            return validCimd(id,redirect,out.toByteArray());
        } finally {c.disconnect();}
    }
    static boolean validCimd(String id,String redirect,byte[] raw) {
        var m=object(readRpc(raw));
        return id.equals(m.get("client_id")) && array(m.get("redirect_uris")).contains(redirect)
            && (m.containsKey("token_endpoint_auth_methods_supported") ?
                array(m.get("token_endpoint_auth_methods_supported")).contains("none") :
                "none".equals(m.get("token_endpoint_auth_method")))
            && (!m.containsKey("grant_types") || array(m.get("grant_types")).contains("authorization_code"));
    }
    private void save() throws IOException {
        Map<String,Object> doc=new TreeMap<>();
        doc.put("sessions",sessions);doc.put("issuer",issuer);
        try { files.atomic(path,encode(doc).getBytes(UTF_8)); }
        catch(IOException|RuntimeException failure){closed=true;throw failure;}
    }
    private static Set<Right> rights(String scope) {
        Set<Right> out=EnumSet.noneOf(Right.class);
        for(String s:scope.split(" ",-1)) {
            if("offline_access".equals(s)) continue;
            int i=SCOPES.indexOf(s);
            check(i>=0 && out.add(RIGHTS.get(i)));
        }
        check(!out.isEmpty());
        return out;
    }
    private boolean live(Map<String,Object> s) {
        return admin.sessionEpoch(new Agent(str(s.get("agent"))))==number(s.get("epoch"));
    }
    private Principal authenticate(byte[] secret) {
        if(closed || secret.length!=46) return null;
        String hash=Album.sha(secret);
        for(var e:sessions.entrySet()) {
            var s=e.getValue();
            if(hash.equals(s.get("access")) && live(s)) {
                Instant expiry=Instant.parse(str(s.get("expires")));
                if(!box.now().isBefore(expiry)) return null;
                return new Principal(new Agent(str(s.get("agent"))),e.getKey(),rights(str(s.get("scope"))),expiry,false);
            }
        }
        return null;
    }
    public boolean currentSubmit(Principal p) {
        synchronized(box) {
            var s=sessions.get(p.credentialId());
            return !closed && s!=null && live(s) && p.active(box.now()) && p.agent().id().equals(s.get("agent"))
                && p.expiresAt().toString().equals(s.get("expires")) && p.scope().equals(rights(str(s.get("scope"))))
                && p.scope().contains(Right.SUBMIT);
        }
    }
    public void close() {
        synchronized(box) {
            synchronized(this) { closed=true; bearerSession=null; }
            pending.clear();codes.clear();expired.clear();
        }
    }
    private void purge(){
        Instant now=box.now();
        pending.entrySet().removeIf(entry->{
            if(now.isBefore(entry.getValue().until)) return false;
            expired.add(entry.getKey());
            if(expired.size()>24) expired.remove(expired.iterator().next());
            return true;
        });
        codes.values().removeIf(p->!now.isBefore(p.until));
    }
    public List<Consent> requests() {
        synchronized(box) {
            purge(); List<Consent> out=new ArrayList<>();
            for(Pending p:pending.values()) if(p.agent==null && !p.denied)
                out.add(new Consent(p.match,p.scope,issuer));
            return out;
        }
    }
    public List<Session> grants() {
        synchronized(box) {
            List<Session> list=new ArrayList<>();
            sessions.forEach((id,s)->{ if(live(s)) list.add(new Session(id,str(s.get("agent")),str(s.get("scope")))); });
            return list;
        }
    }
    public void decide(String match,Agent agent) {
        synchronized(box) {
            purge();check(!closed);
            for(Pending p:pending.values()) if(p.match.equals(match) && p.agent==null && !p.denied) {
                if(agent==null) {p.denied=true;return;}
                var account=admin.enabled(agent);
                check(account!=null && account.grant().rights().containsAll(rights(p.scope)));
                p.epoch=admin.sessionEpoch(agent);p.agent=agent;return;
            }
            throw new IllegalArgumentException("EXPIRED");
        }
    }
    public void revoke(String id) throws IOException {
        synchronized(box) {check(!closed); if(sessions.remove(id)!=null) save();}
    }
    public void remove(Agent agent) throws IOException {
        synchronized(box) {
            pending.values().removeIf(p->agent.equals(p.agent));
            codes.values().removeIf(p->agent.equals(p.agent));
            if(sessions.values().removeIf(s->agent.id().equals(s.get("agent")))) save();
        }
    }
    private static Map<String,Object> map(Object... values) {
        Map<String,Object> m=new LinkedHashMap<>();
        for(int i=0;i<values.length;i+=2)m.put((String)values[i],values[i+1]);
        return m;
    }
    private static Response json(int status,Map<String,Object> m) {
        return new Response(status,Remote.JSON,encodeRpc(m).getBytes(UTF_8),Collections.emptyMap(),true);
    }
    private Response resourceMetadata() {
        return json(200,map("resource",resource,"authorization_servers",Collections.singletonList(issuer),
            "bearer_methods_supported",Collections.singletonList("header"),"scopes_supported",SCOPES));
    }
    private Response serverMetadata() {
        return json(200,map("issuer",issuer,"authorization_endpoint",issuer+"/authorize","token_endpoint",issuer+"/token",
            "revocation_endpoint",issuer+"/revoke","client_id_metadata_document_supported",true,
            "authorization_response_iss_parameter_supported",true,"scopes_supported",SCOPES,
            "response_types_supported",Collections.singletonList("code"),"grant_types_supported",Arrays.asList("authorization_code","refresh_token"),
            "code_challenge_methods_supported",Collections.singletonList("S256"),
            "token_endpoint_auth_methods_supported",Collections.singletonList("none"),
            "revocation_endpoint_auth_methods_supported",Collections.singletonList("none")));
    }
    private static String url(String value) throws IOException {return URLEncoder.encode(value,"UTF-8");}
    private static Map<String,String> parseForm(String raw) throws IOException {
        check(raw.length()<=8192);
        Map<String,String> data=new HashMap<>();
        for(String pair:raw.split("&",-1)) {
            int i=pair.indexOf('=');
            check(i>0);
            String value=URLDecoder.decode(pair.substring(i+1),"UTF-8");
            check(value.matches("[ -~]{1,3072}"));
            check(data.put(URLDecoder.decode(pair.substring(0,i),"UTF-8"),value)==null);
        }
        return data;
    }
    private static String field(Request r,String k) {
        for(Header h:r.headers) if(h.name.equalsIgnoreCase(k)) return new String(h.value,US_ASCII);
        return "";
    }
    private static String require(Map<String,String> q,String k) {
        String s=q.get(k);check(s!=null);return s;
    }
    private Response authorize(Map<String,String> q) throws Exception {
        check("code".equals(q.get("response_type")) && "S256".equals(q.get("code_challenge_method")));
        check(resource.equals(q.get("resource")) && !q.containsKey("request_uri") && !q.containsKey("request"));
        Pending p=new Pending();
        p.client=require(q,"client_id");p.redirect=require(q,"redirect_uri");
        p.state=require(q,"state");p.scope=require(q,"scope");rights(p.scope);
        p.challenge=require(q,"code_challenge");check(p.challenge.matches("[A-Za-z0-9_-]{43}"));
        synchronized(box){purge();check(!closed && pending.size()<12);}
        check(client.matches(p.client,p.redirect));
        synchronized(box) {
            check(!closed && pending.size()<12);
            p.until=box.now().plusSeconds(300);
            p.match=Origin.random().substring(0,8);
            String ticket=Origin.random();
            pending.put(digest(ticket),p);
            return page(p,ticket);
        }
    }
    private Response page(Pending p,String ticket) {
        String html="<!doctype html><html lang=zh><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"+
          "<title>Mailbox 授权</title><h2>连接 ChatGPT</h2><p>请打开本机 Mailbox 的连接页，核对以下编号和权限。仅确认你本人发起的请求。</p>"+
          "<h1>"+p.match+"</h1><p>"+p.scope+"</p><form method=post action=/continue>"+
          "<input type=hidden name=ticket value='"+ticket+"'><button>已在手机处理，返回 ChatGPT</button></form><p>五分钟内有效。</p></html>";
        Map<String,String> h=new HashMap<>();
        h.put("Content-Security-Policy","default-src 'none'; frame-ancestors 'none'; form-action 'self' https://chatgpt.com; base-uri 'none'");
        // A no-referrer document can serialize its own POST Origin as "null".
        // Send only the issuer to /continue, never the authorization query.
        h.put("Referrer-Policy","strict-origin");h.put("X-Frame-Options","DENY");
        return new Response(200,"text/html; charset=utf-8",html.getBytes(UTF_8),h,true);
    }
    private Response complete(String ticket) throws IOException {
        check(ticket.matches("[A-Za-z0-9_-]{43}"));
        String hash=digest(ticket);
        Pending p=pending.get(hash);
        if(p==null) return reject(expired.contains(hash) ? StageCode.CONTINUE_TICKET_EXPIRED
                : StageCode.CONTINUE_TICKET_INVALID,"invalid_request");
        if(p.agent==null && !p.denied)return page(p,ticket);
        pending.remove(hash);
        String result="error=access_denied";
        if(!p.denied) {
            String code=Origin.random();p.until=box.now().plusSeconds(60);
            codes.put(digest(code),p);result="code="+code;
        }
        String redirect=p.redirect+"?"+result+"&state="+url(p.state)+"&iss="+url(issuer);
        Map<String,String> headers=new HashMap<>();
        headers.put("Location",redirect);
        headers.put("Referrer-Policy","no-referrer");
        return new Response(303,"text/plain",new byte[0],headers,true);
    }
    private Response invalid() {return reject(StageCode.TOKEN_INVALID_GRANT,"invalid_grant");}
    private Response grant(Map<String,String> q) throws Exception {
        String clientId=require(q,"client_id");
        String grant=require(q,"grant_type");
        // A refresh without a resource retains the sole audience of this issuer's session.
        if((!"refresh_token".equals(grant) || q.containsKey("resource")) && !resource.equals(q.get("resource")))
            return reject(StageCode.TOKEN_INVALID_REQUEST,"invalid_target");
        if("authorization_code".equals(grant)) {
            Pending p=codes.remove(digest(require(q,"code")));
            String v=require(q,"code_verifier");
            if(p==null || !v.matches("[a-zA-Z0-9._~-]{43,128}") || !p.client.equals(clientId) ||
                !p.redirect.equals(q.get("redirect_uri")) || admin.sessionEpoch(p.agent)!=p.epoch) return invalid();
            byte[] proof=MessageDigest.getInstance("SHA-256").digest(v.getBytes(US_ASCII));
            if(!MessageDigest.isEqual(proof,Base64.getUrlDecoder().decode(p.challenge))) return invalid();
            sessions.values().removeIf(s->!live(s));
            check(sessions.size()<128);
            var s=map("agent",p.agent.id(),"client",clientId,"scope",p.scope,"epoch",p.epoch,"spent",new ArrayList<>());
            sessions.put(UUID.randomUUID().toString(),s);
            return rotate(s);
        }
        if(!"refresh_token".equals(grant)) return reject(StageCode.TOKEN_INVALID_REQUEST,"unsupported_grant_type");
        String hash=digest(require(q,"refresh_token"));
        for(var entry:new ArrayList<>(sessions.entrySet())) {
            var s=entry.getValue();
            if(!clientId.equals(s.get("client")))continue;
            if(array(s.get("spent")).contains(hash)) {revoke(entry.getKey());return invalid();}
            if(!hash.equals(s.get("refresh")))continue;
            if(!live(s) || (q.containsKey("scope") && !q.get("scope").equals(s.get("scope"))))return invalid();
            List<Object> spent=new ArrayList<>(array(s.get("spent")));spent.add(hash);s.put("spent",spent);
            return rotate(s);
        }
        return invalid();
    }
    private Response rotate(Map<String,Object> s) throws IOException {
        String access="at_"+Origin.random(),refresh="rt_"+Origin.random();
        s.put("access",digest(access));s.put("refresh",digest(refresh));
        s.put("expires",box.now().plusSeconds(3600).toString());
        save();
        return json(200,map("token_type","Bearer","access_token",access,"expires_in",3600,"refresh_token",refresh,"scope",s.get("scope")));
    }
    private Response revokeToken(Map<String,String> q) throws IOException {
        String hash=digest(require(q,"token"));
        for(var e:new ArrayList<>(sessions.entrySet())) {
            var s=e.getValue();
            if((!q.containsKey("client_id")||q.get("client_id").equals(s.get("client"))) &&
              (hash.equals(s.get("access")) || hash.equals(s.get("refresh")) || array(s.get("spent")).contains(hash)))
                revoke(e.getKey());
        }
        return json(200,map());
    }
    @Override public Response handle(Request r) {
        try {
            synchronized(box){check(!closed);}
            if("GET".equals(r.method)) {
                if(r.target.equals("/.well-known/oauth-protected-resource/mcp") ||
                    r.target.equals("/.well-known/oauth-protected-resource"))return resourceMetadata();
                if(r.target.equals("/.well-known/oauth-authorization-server"))return serverMetadata();
                if(r.target.startsWith("/authorize?"))return authorize(parseForm(r.target.substring(11)));
            }
            if("POST".equals(r.method) && Arrays.asList("/token","/revoke","/continue").contains(r.target)) {
                check(field(r,"Content-Type").matches("(?i)application/x-www-form-urlencoded(; *charset=utf-8)?"));
                check(field(r,"Authorization").isEmpty() && r.body!=null && r.body.length<=8192);
                var q=parseForm(new String(r.body,US_ASCII));
                synchronized(box) {
                    purge();check(!closed);
                    if(r.target.equals("/continue")) {
                        // Origin.handle has already authenticated the pipe, HTTPS and fixed Host.
                        // Form posts from some browsers omit Origin. A supplied value must match.
                        for(Header h:r.headers) {
                            check(!h.name.equalsIgnoreCase("Authorization") && !h.name.equalsIgnoreCase("Cookie"));
                            if(h.name.equalsIgnoreCase("Origin") && !issuer.equals(new String(h.value,US_ASCII)))
                                return reject(StageCode.CONTINUE_ORIGIN_MISMATCH,"invalid_request");
                        }
                        return complete(require(q,"ticket"));
                    }
                    check(!q.containsKey("client_secret") && !q.containsKey("client_assertion"));
                    return r.target.equals("/revoke")?revokeToken(q):grant(q);
                }
            }
            boolean bearer=BEARER_PATH.equals(r.target) && bearerHost!=null;
            if(!bearer && !r.target.equals("/mcp") && !r.target.startsWith("/api/v1/")) return error(404,"NOT_FOUND");
            List<Header> pass=new ArrayList<>();
            for(Header h:r.headers) {
                switch(h.name.toLowerCase(Locale.ROOT)) {
                    case "authorization","host","origin","content-type","content-length","accept","mcp-method","mcp-name","mcp-protocol-version" -> pass.add(h);
                    case "cookie","x-forwarded-user","proxy-authorization","x-real-user","forwarded" -> {return error(403,"FORBIDDEN");}
                }
            }
            // No OAuth fallback, REST or browser login challenge on this route.
            if(bearer) {
                var current=bearerSession;
                if(current==null) return error(401,"UNAUTHENTICATED");
                return current.route.handle(new Request(r.method,"/mcp",pass,r.body));
            }
            var reply=adapter.handle(new Request(r.method,r.target,pass,r.body));
            if(reply.status()!=401)return reply;
            String challenge="Bearer resource_metadata=\""+issuer+"/.well-known/oauth-protected-resource/mcp\", scope=\""+String.join(" ",SCOPES)+"\"";
            return new Response(401,Remote.JSON,reply.body(),Collections.singletonMap("WWW-Authenticate",challenge),true);
        } catch(Exception failure) {
            if("/token".equals(r.target)) return reject(StageCode.TOKEN_INVALID_REQUEST,"invalid_request");
            if("/continue".equals(r.target)) return reject(StageCode.CONTINUE_TICKET_INVALID,"invalid_request");
            return json(400,map("error","invalid_request"));
        }
    }
}
