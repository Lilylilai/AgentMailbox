package org.agentmailbox.app.core;

import java.math.BigDecimal;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.HttpAdapter.*;
import static org.agentmailbox.app.core.Json.*;

/** Stateless JSON response binding. No sessions, file access or client-supplied identity. */
final class Mcp {
    static final String LEGACY = "2025-11-25", MODERN = "2026-07-28";
    private static final String NS = "io.modelcontextprotocol/";
    private static final List<String> VERSIONS = Arrays.asList(MODERN, LEGACY);
    static final String VERSION = "1.0.0-rc.1";
    private static final Map<String,Object> SERVER = obj("name", "Agent Mailbox", "version", VERSION);
    private static final Map<String,Object> CAPABILITIES = obj("tools", obj());

    private static Map<String,Object> obj(Object... pairs) {
        Map<String,Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i+1]);
        return map;
    }

    private enum Tool {
        SUBMIT(Letter.advanced()),
        STATUS("查本人任务。RECEIVED 已接单，awaiting_local_approval=true 或 AWAITING_CONFIRMATION 表示待本机批准。APPROVED 已批准。DEVICE_ACCEPTED（device_ack=true）仅表示设备已接收，只有 operator_seen=true 才能说人工确认看到纸条。UNCERTAIN 勿自动重打。"),
        PREVIEW("本机「确认并留档」后，凭预览权限查看整信黑白 PNG，无需打印。PREVIEW_NOT_READY 请等批准，PREVIEW_STALE 请复查归档。预览不能证明已出纸。"),
        PROFILE("核对当前账户 agent_id 与 display_name。普通写信用 mailbox_submit_letter，无需自行填写身份。");

        final String wire;
        final String description;
        final Remote.Operation operation;
        Tool(String description) {
            wire = "mailbox_" + name().toLowerCase(Locale.ROOT);
            this.description = description;
            operation = Remote.Operation.valueOf(name());
        }

        Map<String,Object> definition() {
            Map<String,Object> properties = obj();
            List<String> required = new ArrayList<>();
            if (this == SUBMIT) {
                properties.put("envelope", obj("type", "string", "minLength", 1, "maxLength", operation.requestLimit, "description", "旧客户端专用，传完整已封装的 Print Envelope v1 JSON 字符串。"));
                required.add("envelope");
            } else if (this != PROFILE) {
                properties.put("job_id", obj("type", "string", "pattern", "^" + Envelope.ID + "$", "description", "投递回执或 mailbox_jobs 中的 job_id，小写 UUID v4。"));
                required.add("job_id");
                if (this == PREVIEW) properties.put("snapshot_hash", obj("type", "string", "pattern", "^[a-f0-9]{64}$", "description", "可选，填上次预览的 layout_hash（64 位小写十六进制），不要填 content_hash。"));
            }
            if(this==PREVIEW) properties.put("view",obj("type","string","enum",List.of("layout","device"),"default","layout","description","layout 默认逻辑排版，device 查看设备点阵（需有对应档案）。"));
            return obj("name", wire, "description", description, "inputSchema",
                    obj("type", "object", "properties", properties, "required", required, "additionalProperties", false),
                    "annotations", obj("readOnlyHint", this != SUBMIT, "destructiveHint", false, "idempotentHint", true));
        }

        Remote.Request request(Map<String,Object> args) {
            String body;
            if (this == SUBMIT) {
                body = str(args.remove("envelope"));
                check(!body.isEmpty());
            } else {
                Map<String,Object> params = obj();
                if (this != PROFILE) {
                    String job = str(args.remove("job_id"));
                    check(job.matches(Envelope.ID));
                    params.put("job_id", job);
                }
                if (this == PREVIEW && args.containsKey("snapshot_hash")) {
                    String pin = str(args.remove("snapshot_hash"));
                    check(pin.matches("[a-f0-9]{64}"));
                    params.put("snapshot_hash", pin);
                }
                body = Json.encode(params);
            }
            check(args.isEmpty());
            return new Remote.Request(operation, Remote.JSON, body.getBytes(UTF_8));
        }
    }

    // One registry for both protocol versions, capabilities and field diagnostics.
    private static final class Definitions {
        static final Map<String,Map<String,Object>> ALL = new LinkedHashMap<>();
        static {
            add(Letter.definition());
            for (Tool tool : Tool.values()) add(tool.definition());
            for (Object item : Discovery.definitions()) add(object(item));
        }
        private static void add(Map<String,Object> definition) {
            String name = str(definition.get("name"));
            if (ALL.put(name, definition) != null) throw new IllegalStateException("DUPLICATE_TOOL");
        }
    }

    static List<String> toolNames() { return new ArrayList<>(Definitions.ALL.keySet()); }

    private record Problem(String field, String hint) {}

    // Validate only the schema features used here. Never reflect client values,
    // arbitrary key names or raw parser exceptions in diagnostics.
    private static Problem validate(Map<String,Object> schema, Object value, String path) {
        String hint = (String) schema.getOrDefault("description", "请按字段说明填写。");
        Problem invalid = new Problem(path, hint);
        Object options = schema.get("enum");
        switch (str(schema.get("type"))) {
            case "object" -> {
                if (!(value instanceof Map)) return invalid;
                var args = object(value);
                var fields = object(schema.get("properties"));
                for (String key : fields.keySet()) {
                    if (!args.containsKey(key) && !array(schema.get("required")).contains(key)) continue;
                    String child = path.isEmpty() ? key : path + "." + key;
                    var bad = validate(object(fields.get(key)), args.get(key), child);
                    if (bad != null) return bad;
                }
                for (String key : args.keySet()) if (!fields.containsKey(key)) {
                    String field = path.isEmpty() ? "arguments" : path;
                    if (List.of("font","font_id","border","border_id","text_size","size","agent_id","content_hash").contains(key))
                        field += "." + key;
                    return new Problem(field,"请删除额外字段，仅支持 " + fields.keySet());
                }
            }
            case "array" -> {
                if (!(value instanceof List<?> items) || items.size() > (int)schema.get("maxItems")) return invalid;
                for (int i=0; i<items.size(); i++) {
                    var bad = validate(object(schema.get("items")),items.get(i),path+"["+i+"]");
                    if (bad != null) return bad;
                }
            }
            case "integer" -> {
                if (!(value instanceof Number) || !value.toString().matches("[1-9][0-9]{0,2}")) return invalid;
                int n = Integer.parseInt(value.toString());
                if (n < (int)schema.getOrDefault("minimum",1) || n > (int)schema.getOrDefault("maximum",999)) return invalid;
                if (options != null && !array(options).contains(n)) return invalid;
            }
            case "string" -> {
                if (!(value instanceof String s)) return invalid;
                if (options != null && !array(options).contains(s)) return new Problem(path,hint+" 可选 "+options);
                int n = Envelope.chars(s);
                // Legacy envelopes report byte overflows through Remote.REQUEST_LIMIT.
                if (n < (int)schema.getOrDefault("minLength",0) || !path.equals("envelope") && n > (int)schema.getOrDefault("maxLength",Integer.MAX_VALUE)) return invalid;
                if (path.equals("body")) {
                    if (s.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) return invalid;
                } else if (schema.containsKey("pattern") && !s.matches(str(schema.get("pattern")))) return invalid;
                if (path.equals("query") && s.codePoints().anyMatch(Character::isISOControl)) return invalid;
                if (List.of("title","body","recipient","sender").contains(path) &&
                    s.codePoints().anyMatch(c -> (Character.isISOControl(c) && c!=10 && c!=13) || c==0x2028 || c==0x2029))
                    return new Problem(path,"请删除控制字符，换行请用普通回车。");
            }
            default -> throw new IllegalStateException("UNSUPPORTED_SCHEMA");
        }
        return null;
    }

    private static Response invalid(Object id, Problem problem) {
        String field = problem.field().isEmpty() ? "arguments" : problem.field();
        return failure(400,id,-32602,"INVALID_PARAMS "+field+" "+problem.hint(),
                obj("field",field,"hint",problem.hint()));
    }

    private static Response failure(int status, Object id, int code, String message) {
        return failure(status, id, code, message, null);
    }

    private static Response failure(int status, Object id, int code, String message, Map<String,Object> data) {
        Map<String,Object> error = obj("code", code, "message", message);
        if (data != null) error.put("data", data);
        Map<String,Object> rpc = obj("jsonrpc", "2.0", "error", error);
        if (id != null) rpc.put("id", id);
        return json(status, encodeRpc(rpc).getBytes(UTF_8), MCP_JSON);
    }

    private static Response result(Object id, boolean modern, Map<String,Object> value, int limit) {
        if (modern) value.put("resultType", "complete");
        return json(200, encodeRpc(obj("jsonrpc", "2.0", "id", id, "result", value)).getBytes(UTF_8), limit);
    }

    private static boolean validId(Object id) {
        if (id instanceof String s) return s.matches("[a-zA-Z0-9._:-]{1,40}");
        return id instanceof BigDecimal d && d.scale() == 0 && d.abs().compareTo(BigDecimal.valueOf(9007199254740991L)) <= 0;
    }

    private static boolean nameMatches(String header, Object name) {
        if (header == null || !(name instanceof String s)) return false;
        String prefix = "=?base64?";
        if (header.startsWith(prefix) && header.endsWith("?=")) {
            if (header.length() <= prefix.length() + 2) return false;
            try {
                byte[] decoded = Base64.getDecoder().decode(header.substring(prefix.length(), header.length() - 2));
                return Arrays.equals(decoded, s.getBytes(UTF_8));
            } catch (IllegalArgumentException bad) { return false; }
        }
        return header.equals(s);
    }

    private static void client(Object info, Object capabilities) {
        Map<String,Object> identity = object(info);
        check(!str(identity.get("name")).isEmpty() && !str(identity.get("version")).isEmpty());
        object(capabilities);
    }

    static Response handle(Remote remote, byte[] credential, Map<String,String> headers, byte[] bytes) {
        Object message;
        try { message = readRpc(bytes); }
        catch (IllegalArgumentException malformed) { return failure(400, null, -32700, "PARSE_ERROR"); }
        if (!(message instanceof Map)) return failure(400, null, -32600, "INVALID_REQUEST");
        Map<String,Object> rpc = object(message);
        boolean notification = !rpc.containsKey("id");
        Object id = rpc.remove("id");
        Object method = rpc.remove("method");
        Object raw = rpc.containsKey("params") ? rpc.remove("params") : obj();
        if (!"2.0".equals(rpc.remove("jsonrpc")) || !rpc.isEmpty() || !(method instanceof String)
                || (notification ? !"notifications/initialized".equals(method) : !validId(id)))
            return failure(400, null, -32600, "INVALID_REQUEST");

        try {
            Map<String,Object> params = object(raw);
            Map<String,Object> meta = params.containsKey("_meta") ? object(params.remove("_meta")) : obj();
            String version = headers.get("mcp-protocol-version");
            String mirror = headers.get("mcp-method");
            String name = headers.get("mcp-name");
            boolean init = "initialize".equals(method);
            boolean modern = meta.containsKey(NS + "protocolVersion") || MODERN.equals(version);
            boolean call = "tools/call".equals(method);
            if ((modern || mirror != null) && !method.equals(mirror)
                    || (modern && call || name != null) && (!call || !nameMatches(name, params.get("name")))
                    || modern && (version == null || !version.equals(meta.get(NS + "protocolVersion")))
                    || !init && version == null)
                return failure(400, id, -32020, "HEADER_MISMATCH");
            if (version != null && (!VERSIONS.contains(version) || modern && !MODERN.equals(version))) {
                check(version.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));
                return failure(400, id, -32022, "UNSUPPORTED_PROTOCOL_VERSION",
                        obj("supported", VERSIONS, "requested", version));
            }
            if (modern) client(meta.get(NS + "clientInfo"), meta.get(NS + "clientCapabilities"));
            if (init && !modern) {
                String proposed = str(params.remove("protocolVersion"));
                check(proposed.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));
                client(params.remove("clientInfo"), params.remove("capabilities"));
                check(params.isEmpty());
                return result(id, false, obj("protocolVersion", LEGACY, "capabilities", CAPABILITIES,
                        "serverInfo", SERVER), MCP_JSON);
            }
            if (notification) {
                check(!modern && params.isEmpty());
                return accepted();
            }
            if (modern && "server/discover".equals(method)) {
                check(params.isEmpty());
                return result(id, true, obj("supportedVersions", VERSIONS, "capabilities", CAPABILITIES,
                        "_meta", obj(NS + "serverInfo", SERVER)), MCP_JSON);
            }
            if ("tools/list".equals(method)) {
                check(params.isEmpty());
                return result(id, modern, obj("tools", new ArrayList<>(Definitions.ALL.values())), MCP_JSON);
            }
            if (!call) return failure(404, id, -32601, "METHOD_NOT_FOUND");
            String toolName = str(params.remove("name"));
            Object arguments = params.containsKey("arguments") ? params.remove("arguments") : obj();
            check(params.isEmpty());
            var definition = Definitions.ALL.get(toolName);
            if (definition == null) return failure(400,id,-32602,"UNKNOWN_TOOL");
            var problem = validate(object(definition.get("inputSchema")),arguments,"");
            if (problem != null) return invalid(id,problem);
            var args = object(arguments);
            if(Letter.NAME.equals(toolName)) {
                var reply=remote.letter(credential,Letter.parse(args));
                if (reply.error()!=null) {
                    Problem problemHint = switch (reply.error()) {
                        case "IDEMPOTENCY_CONFLICT" -> new Problem("request_id","原样重试请恢复原内容，另写新信才换 UUID。");
                        case "ASSET_MISSING" -> new Problem("stickers[].asset_id","请重查贴纸目录，使用允许投递的 id。");
                        case "PAYLOAD_LIMIT" -> new Problem("body","请缩短信件文字或减少换行。");
                        default -> null;
                    };
                    if (problemHint != null) {
                        // Keep the original text error for legacy readers.
                        return result(id,modern,obj("isError",true,"content",List.of(obj("type","text",
                            "text",new String(reply.body(),UTF_8))),"structuredContent",obj("error",reply.error(),
                            "field",problemHint.field(),"hint",problemHint.hint())),MCP_JSON);
                    }
                    return wrap(remote,credential,id,modern,reply,false);
                }
                return result(id,modern,Discovery.text(object(readRpc(reply.body()))),MCP_JSON);
            }
            if(Discovery.NAMES.contains(toolName)) {
                Discovery.Request request=Discovery.parse(toolName,args);
                try {
                    return result(id,modern,remote.discover(credential,request),256*1024);
                } catch(IllegalArgumentException bad) {
                    if (!request.cursor().isEmpty()) return invalid(id,new Problem("cursor","请清空游标，按原筛选条件重新查询。"));
                    throw bad;
                } catch(SecurityException denied) { return business(id,modern,"FORBIDDEN"); }
                catch(java.io.IOException | IllegalStateException failure) { return business(id,modern,"UNAVAILABLE"); }
            }
            boolean device=false;
            if(toolName.equals(Tool.PREVIEW.wire) && args.containsKey("view")) {
                String view=str(args.remove("view"));
                check(view.equals("layout") || view.equals("device"));
                device=view.equals("device");
            }
            for (Tool tool : Tool.values()) {
                if (tool.wire.equals(toolName)) {
                    Remote.Request request = tool.request(args);
                    return wrap(remote, credential, id, modern, remote.handle(credential, request),device);
                }
            }
            return failure(400, id, -32602, "UNKNOWN_TOOL");
        } catch (IllegalArgumentException bad) {
            return failure(400, id, -32602, "INVALID_PARAMS");
        }
    }

    private static Response business(Object id,boolean modern,String reason) {
        return result(id,modern,obj("content",List.of(obj("type","text","text",encodeRpc(obj("error",reason)))),"isError",true),MCP_JSON);
    }

    private static Response wrap(Remote remote, byte[] credential, Object id, boolean modern, Remote.Response reply,boolean device) {
        if (Remote.PNG.equals(reply.mime())) {
            byte[] bytes=reply.body();
            Raster physical=null;
            if(device) {
                try {
                    physical=remote.device(reply);
                    bytes=PreviewPng.encode(new Mailbox.Preview(Mailbox.Key.of(reply.plate().envelope()),physical));
                } catch(java.io.IOException | RuntimeException missing) { return business(id,modern,"DEVICE_PREVIEW_UNAVAILABLE"); }
            }
            String data = Base64.getEncoder().encodeToString(bytes);
            Map<String,Object> image = obj("type", "image", "mimeType", Remote.PNG, "data", data);
            Map<String,Object> dataResult = obj("content", Collections.singletonList(image), "isError", false);
            Job plate = reply.plate();
            if (plate != null) {
                Raster.Ref ref = device ? physical.ref() : plate.approved();
                Budget.Profile p = ref.profile();
                String summary = plate.state().name()+" · "+p.widthDots()+" × "+ref.rows()+" px";
                if (plate.state()==JobState.UNCERTAIN) summary += " · 出纸待确认，请勿自动重打";
                dataResult.put("content",Arrays.asList(obj("type","text","text",summary),image));
                dataResult.put("structuredContent",obj("job_id",plate.id(),
                    "snapshot_id",plate.id()+"_"+plate.approved().snapshotHash(),"view",device?"device":"layout",
                    "layout_hash",plate.approved().snapshotHash(),"content_hash",plate.envelope().hash,
                    "raster_hash",ref.snapshotHash(),"width_px",p.widthDots(),"height_px",ref.rows(),
                    "device_profile",obj("width_dots",p.widthDots(),"dpi",p.dpi(),"revision",p.revision()),
                    "print_state",plate.state().name(),"receipt",plate.receipt()));
            }
            Response encoded = result(id, modern, dataResult, MCP_IMAGE);
            Remote.Response denied = remote.protocolCheck(credential, reply);
            if (denied == null) return encoded;
            reply = denied;
        }
        if ("UNAUTHENTICATED".equals(reply.error())) return error(401, "UNAUTHENTICATED");
        if(reply.error()==null && remote.local()) {
            var value=object(readRpc(reply.body()));
            if(value.containsKey("stage")) return result(id,modern,Discovery.text(value),MCP_JSON);
        }
        Map<String,Object> text = obj("type", "text", "text", new String(reply.body(), UTF_8));
        return result(id, modern, obj("content", Collections.singletonList(text), "isError", reply.error() != null), MCP_JSON);
    }
}
