package org.agentmailbox.app.core;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static java.nio.charset.StandardCharsets.*;
import static org.agentmailbox.app.core.Remote.Operation.*;

/** In-process HTTP boundary. Supply the original target and every header occurrence separately. */
public final class HttpAdapter {
    public static final int HEADER_BYTES = 8192, HEADER_COUNT = 32, TARGET_BYTES = 128;
    public static final int MCP_BYTES = 136 * 1024, MCP_JSON = 16384;
    public static final int MCP_IMAGE = 4 * ((PREVIEW.responseLimit + 2) / 3) + 4096;
    private static final String JOBS = "/api/v1/jobs", PROFILE_PATH = "/api/v1/profile";
    private static final Pattern JOB = Pattern.compile(JOBS + "/(" + Envelope.ID + ")(/preview)?");
    private static final byte[] PREFIX = "Bearer ".getBytes(US_ASCII);
    private final Remote remote;
    private final String authority;

    public HttpAdapter(Remote remote, String authority) {
        this.remote = Objects.requireNonNull(remote);
        if (authority == null || !authority.matches("[A-Za-z0-9.-]{1,253}(:[0-9]{1,5})?"))
            throw new IllegalArgumentException("INVALID_AUTHORITY");
        this.authority = authority;
    }

    public static final class Header {
        final String name;
        final byte[] value;

        public Header(String name, byte[] value) {
            this.name = name;
            this.value = value != null && value.length <= HEADER_BYTES ? value.clone() : null;
        }
    }

    static boolean isMcpPath(String target) {
        return "/mcp".equals(target) || OAuthServer.BEARER_PATH.equals(target);
    }

    public static final class Request {
        final String method, target;
        final Header[] headers;
        final byte[] body;
        final boolean oversized;

        public Request(String method, String target, List<Header> headers, byte[] body) {
            this.method = method;
            this.target = target;
            this.headers = headers == null || headers.size() > HEADER_COUNT ? null : headers.toArray(new Header[0]);
            int max = isMcpPath(target) ? MCP_BYTES : SUBMIT.requestLimit;
            oversized = body != null && body.length > max;
            this.body = oversized || body == null ? null : body.clone();
        }
    }

    public static final class Response {
        final int status;
        final Map<String,String> headers;
        final byte[] body;

        Response(int status,String mime,byte[] body,Map<String,String> extra,boolean external) {
            this.status=status;
            this.body=body.clone();
            Map<String,String> headers=new LinkedHashMap<>(new Response(status,mime,body,null).headers);
            extra.forEach((k,v)->{
                if (!k.matches("[a-zA-Z-]+") || !v.matches("[ -~]{1,8192}")) throw new IllegalArgumentException();
                headers.put(k,v);
            });
            this.headers=Collections.unmodifiableMap(headers);
        }
        private Response(int status, String mime, byte[] body, String allow) {
            this(status,mime,body,allow,null);
        }
        private Response(int status, String mime, byte[] body, String allow, Job plate) {
            this.status = status;
            this.body = body;
            Map<String,String> fields = new LinkedHashMap<>();
            fields.put("Cache-Control", "no-store");
            fields.put("X-Content-Type-Options", "nosniff");
            fields.put("Content-Length", Integer.toString(body.length));
            if (mime != null) fields.put("Content-Type", mime);
            if (status == 401) fields.put("WWW-Authenticate", "Bearer");
            if (allow != null) fields.put("Allow", allow);
            if (plate != null) {
                fields.put("ETag", "\""+Album.sha(body)+"\"");
                fields.put("X-Raster-Hash",plate.approved().snapshotHash());
            }
            headers = Collections.unmodifiableMap(fields);
        }

        public int status() { return status; }
        public Map<String,String> headers() { return headers; }
        public byte[] body() { return body.clone(); }
    }

    static Response json(int status, byte[] bytes, int limit) {
        if (bytes.length > limit) return error(500, "RESPONSE_LIMIT");
        return new Response(status, Remote.JSON, bytes, null);
    }

    static Response accepted() { return new Response(202, null, new byte[0], null); }

    static Response error(int status, String code) {
        return error(status, code, null);
    }

    private static Response error(int status, String code, String allow) {
        return new Response(status, Remote.JSON, ("{\"error\":\"" + code + "\"}").getBytes(UTF_8), allow);
    }

    private static Response rest(Remote.Response r) {
        int status = r.error() == null ? 200 : switch (r.error()) {
            case "UNAUTHENTICATED" -> 401;
            case "FORBIDDEN" -> 403;
            case "NOT_FOUND" -> 404;
            case "ID_CONFLICT", "PREVIEW_STALE", "PREVIEW_NOT_READY" -> 409;
            case "REQUEST_LIMIT", "PAYLOAD_LIMIT" -> 413;
            case "UNSUPPORTED_MEDIA_TYPE" -> 415;
            case "PENDING_LIMIT" -> 429;
            case "TUNNEL_OFFLINE", "UNAVAILABLE" -> 503;
            case "RESPONSE_LIMIT", "INTERNAL_ERROR" -> 500;
            default -> 400;
        };
        return new Response(status, r.mime(), r.body(), null, r.plate());
    }

    private static boolean allowed(String name, boolean mcp) {
        return switch (name) {
            case "authorization", "host", "origin", "content-type", "content-length", "accept",
                    "user-agent", "accept-encoding", "accept-language", "cache-control", "connection" -> true;
            case "mcp-protocol-version", "mcp-method", "mcp-name" -> mcp;
            default -> false;
        };
    }

    private static byte[] bearer(byte[] value) {
        if (value == null || value.length <= PREFIX.length || value.length > PREFIX.length + Remote.MAX_CREDENTIAL)
            return null;
        for (int i = 0; i < PREFIX.length; i++)
            if (Character.toLowerCase(value[i]) != Character.toLowerCase(PREFIX[i])) return null;
        for (int i = PREFIX.length; i < value.length; i++) {
            int b = value[i];
            if (!(b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9'
                    || b == '-' || b == '_')) return null;
        }
        return Arrays.copyOfRange(value, PREFIX.length, value.length);
    }

    public Response handle(Request r) {
        if (r == null || r.target == null || r.method == null || r.method.length() > 12
                || r.target.length() > TARGET_BYTES || !r.target.matches("/[A-Za-z0-9/_-]*"))
            return error(400, "INVALID_REQUEST");
        if (r.headers == null) return error(431, "HEADER_LIMIT");
        boolean mcp = "/mcp".equals(r.target);
        Map<String,String> fields = new HashMap<>();
        byte[] auth = null;
        int total = 0;
        for (Header h : r.headers) {
            if (h == null || h.name == null) return error(400, "INVALID_HEADER");
            if (h.value == null || h.name.length() > 64
                    || (total += h.name.length() + h.value.length + 4) > HEADER_BYTES)
                return error(431, "HEADER_LIMIT");
            if (!h.name.matches("[A-Za-z0-9-]+")) return error(400, "INVALID_HEADER");
            String key = h.name.toLowerCase(Locale.ROOT);
            if (!allowed(key, mcp) || fields.containsKey(key)) return error(400, "INVALID_HEADER");
            for (byte b : h.value) if (b < 32 || b > 126) return error(400, "INVALID_HEADER");
            if ("connection".equals(key)) {
                String option = new String(h.value, US_ASCII);
                if (!"close".equalsIgnoreCase(option) && !"keep-alive".equalsIgnoreCase(option))
                    return error(400, "INVALID_HEADER");
            }
            if ("authorization".equals(key)) {
                if (auth != null) return error(400, "INVALID_HEADER");
                auth = h.value;
            } else fields.put(key, new String(h.value, US_ASCII));
        }
        if (!authority.equalsIgnoreCase(fields.get("host")) || fields.containsKey("origin")
                && !("https://" + authority).equalsIgnoreCase(fields.get("origin")))
            return error(403, "FORBIDDEN");
        byte[] credential = bearer(auth);
        if (credential == null) return error(401, "UNAUTHENTICATED");
        try {
            return dispatch(r, fields, credential, mcp);
        } catch (RuntimeException unexpected) {
            return error(500, "INTERNAL_ERROR");
        } finally {
            Arrays.fill(credential, (byte) 0);
        }
    }

    private Response dispatch(Request r, Map<String,String> fields, byte[] credential, boolean mcp) {
        Matcher job = JOB.matcher(r.target);
        boolean post = mcp || JOBS.equals(r.target);
        if (!post && !PROFILE_PATH.equals(r.target) && !job.matches()) return error(404, "NOT_FOUND");
        String method = post ? "POST" : "GET";
        if (!method.equals(r.method))
            return error(405, "METHOD_NOT_ALLOWED", method);
        if (r.oversized) return error(413, "REQUEST_LIMIT");
        if (r.body == null || fields.containsKey("content-length")
                && !Integer.toString(r.body.length).equals(fields.get("content-length")))
            return error(400, "INVALID_REQUEST");
        String mime = fields.get("content-type");
        if (post && (mime == null || !mime.matches("(?i)application/json(; *charset=utf-8)?"))
                || !post && mime != null) return error(415, "UNSUPPORTED_MEDIA_TYPE");
        if (post ? r.body.length == 0 : r.body.length != 0) return error(400, "INVALID_REQUEST");
        if (mcp) {
            Set<String> accept = new HashSet<>();
            for (String type : fields.getOrDefault("accept", "").split(","))
                accept.add(type.trim().toLowerCase(Locale.ROOT));
            if (!accept.contains(Remote.JSON) || !accept.contains("text/event-stream"))
                return error(406, "NOT_ACCEPTABLE");
            Remote.Response denied = remote.protocolCheck(credential, null);
            if (denied != null) return rest(denied);
            return Mcp.handle(remote, credential, fields, r.body);
        }
        Remote.Request request;
        if (post) request = new Remote.Request(SUBMIT, Remote.JSON, r.body);
        else if (PROFILE_PATH.equals(r.target)) request = new Remote.Request(PROFILE, Remote.JSON, "{}".getBytes(UTF_8));
        else request = new Remote.Request(job.group(2) == null ? STATUS : PREVIEW, Remote.JSON,
                ("{\"job_id\":\"" + job.group(1) + "\"}").getBytes(UTF_8));
        return rest(remote.handle(credential, request));
    }
}
