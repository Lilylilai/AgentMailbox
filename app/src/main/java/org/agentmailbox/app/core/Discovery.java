package org.agentmailbox.app.core;

import java.io.IOException;
import java.text.Normalizer;
import java.util.*;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.Access.Right.*;
import static org.agentmailbox.app.core.Json.*;

/** Only these fields may leave the app. No remote changes to the catalog or accounts. */
final class Discovery {
    static final String ID = "mbx_[a-f0-9]{32}";
    static final List<String> KINDS=List.of("stickers","borders","fonts","templates");
    static final List<Integer> SIZES=List.of(96,144,192);
    static final List<String> STATES=new ArrayList<>();
    static { for(JobState s:JobState.values()) STATES.add(s.name()); STATES.add("APPROVED"); STATES.add("COMPLETION_UNVERIFIED"); }
    static final List<String> NAMES=List.of("mailbox_capabilities","mailbox_catalog","mailbox_asset_preview","mailbox_jobs");

    static List<Object> definitions() {
        List<Object> tools=new ArrayList<>();
        for(String name:NAMES) {
            var props=new TreeMap<String,Object>();
            List<String> required=new ArrayList<>();
            String help;
            if(name.equals("mailbox_catalog") || name.equals("mailbox_jobs")) {
                props.put("limit",Map.of("type","integer","minimum",1,"maximum",50,"default",20,"description","每页 1 到 50 条，默认 20。"));
                props.put("cursor",Map.of("type","string","pattern","^[a-f0-9]{64}$","description","沿用相同筛选条件，传上页 next_cursor。过期请从首页重查。"));
            }
            switch(name) {
                case "mailbox_catalog" -> {
                    props.put("kind",Map.of("type","string","enum",KINDS,"description","stickers 查贴纸，templates 查模板，borders 查可选边框，fonts 仅浏览。"));required.add("kind");
                    props.put("query",Map.of("type","string","maxLength",64,"description","名称、别名或标签，最多 64 字，不含控制符。省略可列出全部。"));
                    help="查本机素材。普通写信先选 kind=stickers，取 items[].id 作为 asset_id，可用 mailbox_asset_preview 看缩略图。kind=borders 返回六款边框，用 items[].id 填 mailbox_submit_letter 的 border_id。fonts 仅供浏览。";
                }
                case "mailbox_asset_preview" -> {
                    props.put("asset_id",Map.of("type","string","pattern","^"+ID+"$","description","贴纸目录返回的完整 id，不填别名。"));required.add("asset_id");
                    props.put("size",Map.of("type","integer","enum",SIZES,"default",144,"description","缩略图宽度 96、144（默认）或 192 点。"));
                    help="投递前查看贴纸黑白缩略图。整信预览用 mailbox_preview。";
                }
                case "mailbox_jobs" -> {
                    props.put("state",Map.of("type","string","enum",STATES,"description","可选，按 state 或 stage 筛选。"));
                    help="按时间倒序查本账户任务。可按 job_id 核对重试是否重复，archive_available 表示归档可用，详细回执查 mailbox_status。";
                }
                default -> help="写信前查看 submit、local_stickers、preview。本机表情需账户和凭据同时允许，可分别查 account_local_stickers 与 credential_local_stickers。另查直达 direct、设备连接 connected、配额和字号。server_tools 是服务端 tools/list 名单，若与客户端不一致，请刷新工具再开新窗口。";
            }
            tools.add(Map.of("name",name,"description",help,"inputSchema",Map.of("type","object",
                "properties",props,"required",required,"additionalProperties",false),
                "annotations",Map.of("readOnlyHint",true,"destructiveHint",false,"idempotentHint",true,"openWorldHint",false)));
        }
        return tools;
    }

    record Request(String name,String kind,String query,String cursor,int limit,String asset,int size) {}
    private static int integer(Object value) {
        check(value instanceof Number && value.toString().matches("[1-9][0-9]{0,2}"));
        return Integer.parseInt(value.toString());
    }
    static Request parse(String name,Map<String,Object> args) {
        String kind="",query="",cursor="",asset="";
        int limit=20,size=144;
        if(name.equals("mailbox_jobs") || name.equals("mailbox_catalog")) {
            if(args.containsKey("cursor")) {cursor=str(args.remove("cursor"));check(cursor.matches("[0-9a-f]{64}"));}
            if(args.containsKey("limit")) {limit=integer(args.remove("limit"));check(limit<=50);}
        }
        switch(name) {
            case "mailbox_jobs" -> {
                if(args.containsKey("state")) {query=str(args.remove("state"));check(STATES.contains(query));}
            }
            case "mailbox_catalog" -> {
                kind=str(args.remove("kind"));check(KINDS.contains(kind));
                if(args.containsKey("query")) {
                    query=str(args.remove("query"));check(Envelope.chars(query)<=64 && query.codePoints().noneMatch(Character::isISOControl));
                    query=normalize(query);
                }
            }
            case "mailbox_asset_preview" -> {
                asset=str(args.remove("asset_id"));check(asset.matches(ID));
                if(args.containsKey("size")) {size=integer(args.remove("size"));check(SIZES.contains(size));}
            }
            default -> check(name.equals("mailbox_capabilities"));
        }
        check(args.isEmpty());
        return new Request(name,kind,query,cursor,limit,asset,size);
    }
    private static String normalize(String s) {
        return Normalizer.normalize(s,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).trim();
    }
    private static boolean matches(Object field,String query) {
        if(field instanceof List<?> items) return items.stream().anyMatch(v->matches(v,query));
        return field instanceof String s && normalize(s).contains(query);
    }
    static Map<String,Object> page(Request r,String agent,List<Map<String,Object>> rows,String key) {
        String prefix=agent+"|"+r.name+"|"+r.kind+"|"+r.query+"|";
        int start=0;
        if(!r.cursor.isEmpty()) {
            while(start<rows.size() && !digest(prefix+rows.get(start).get(key)).equals(r.cursor)) start++;
            check(start<rows.size());
            start++;
        }
        int end=Math.min(start+r.limit,rows.size());
        Map<String,Object> result=new TreeMap<>();
        result.put("items",rows.subList(start,end));
        if(end<rows.size()) result.put("next_cursor",digest(prefix+rows.get(end-1).get(key)));
        return result;
    }

    static Map<String,Object> call(Mailbox box,Remote.LocalShares host,Principal subject,Mailbox.Submission source,Request r) throws IOException {
        boolean oauth=source==Mailbox.Submission.OAUTH;
        Agent agent=subject.agent();
        var account=box.admin(Administrator.LOCAL).enabled(agent);
        if(account==null) throw new SecurityException();
        var rights=account.grant().rights();
        Right needed=switch(r.name) {
            case "mailbox_jobs" -> QUERY_OWN;
            case "mailbox_asset_preview" -> PREVIEW;
            default -> PROFILE;
        };
        subject.require(needed);
        account.grant().require(needed);
        boolean stickers=rights.contains(LOCAL_STICKERS) && (oauth || subject.scope().contains(LOCAL_STICKERS));
        boolean submit=rights.contains(SUBMIT) && subject.scope().contains(SUBMIT);
        var rows=new ArrayList<Map<String,Object>>();
        if(r.name.equals("mailbox_jobs")) {
            var jobs=box.ownJobs(agent);
            jobs.sort(Comparator.comparing(Job::received).reversed().thenComparing(Job::id));
            boolean found=r.cursor.isEmpty();
            String prefix=agent.id()+"|"+r.name+"|"+r.kind+"|"+r.query+"|";
            for(Job j:jobs) if(r.query.isEmpty() || r.query.equals(j.state().name()) || r.query.equals(j.stage())) {
                if(!found) {found=digest(prefix+j.id()).equals(r.cursor);continue;}
                if(rows.size()==r.limit)
                    return text(Map.of("items",rows,"next_cursor",digest(prefix+rows.get(rows.size()-1).get("job_id"))));
                String snapshot=j.approved()==null ? null : j.id()+"_"+j.approved().snapshotHash();
                rows.add(Map.of("job_id",j.id(),"created_at",j.envelope().createdAt.toString(),"state",j.state().name(),
                    "stage",j.stage(),"device_ack",j.acknowledged(),"operator_seen",j.observation()!=null,
                    "template_id",j.envelope().template.name(),"archive_available",snapshot!=null && host!=null
                    && host.ownerAllowed(snapshot) && box.album().available(snapshot)));
            }
            check(found);
            return text(Map.of("items",rows));
        }
        if(r.name.equals("mailbox_capabilities")) {
            var m=new TreeMap<String,Object>();
            var limits=account.grant().budget().intersect(new Budget().hard());
            m.put("server_version",Mcp.VERSION);
            m.put("server_tools",Mcp.toolNames());
            m.put("letter_density_dots",Map.of("comfortable",22,"standard",18,"dense",14,"micro",13));
            m.put("typography",Envelope.TextSize.profile());
            m.put("logical_width",384);m.put("max_length_mm",limits.mm());m.put("max_images",limits.images());
            m.put("max_chars",limits.chars());m.put("templates",List.of("letter","note","poem","card"));
            m.put("account_local_stickers",rights.contains(LOCAL_STICKERS));
            if (!oauth) m.put("credential_local_stickers",subject.scope().contains(LOCAL_STICKERS));
            m.put("local_stickers",stickers && submit);m.put("submit",submit);
            m.put("preview",rights.contains(PREVIEW) && subject.scope().contains(PREVIEW));
            if(host!=null) {
                var geometry=host.geometry(agent.id());
                for(String k:List.of("device_width","safe_width","left","right","dpi","connected","direct"))
                    if(geometry.containsKey(k)) m.put(k,geometry.get(k));
            }
            if (source==Mailbox.Submission.PUBLIC_BEARER) {
                m.put("transport","public_bearer");
                m.put("account_direct",Boolean.TRUE.equals(m.get("direct")));
                m.put("direct",false);
            }
            return text(m);
        }
        if(r.name.equals("mailbox_asset_preview")) {
            if(!stickers || host==null) throw new SecurityException();
            var thumb=host.thumbnail(r.asset,r.size);
            if(thumb==null) throw new SecurityException();
            var raster=new Raster(new Budget.Profile(r.size,203,"thumbnail"),r.size,thumb.packed());
            String fingerprint=Album.sha(raster.packed());
            byte[] png=PreviewPng.thumbnail(raster);
            var out=text(Map.of("asset_id",r.asset,"revision",thumb.revision(),"content_hash",thumb.hash(),
                    "bitmap_hash",fingerprint,"width_px",r.size,"height_px",r.size));
            out.put("content",List.of(array(out.get("content")).get(0),
                    Map.of("type","image","mimeType","image/png","data",Base64.getEncoder().encodeToString(png))));
            return out;
        }
        if(r.kind.equals("stickers") && !stickers) throw new SecurityException();
        if(host==null) throw new IOException();
        for(Object value:array(readRpc(host.catalog(r.kind)))) {
            var item=object(value);
            if(!Boolean.TRUE.equals(item.get("allow_remote_use"))) continue;
            var safe=new TreeMap<String,Object>();
            for(String key:List.of("id","display_name","category","revision","aliases","tags","recommended_width_dots",
                    "content_insets","allow_remote_use","has_thumbnail")) {
                Object v=item.get(key);
                if(v instanceof String || v instanceof Boolean || v instanceof Number) safe.put(key,v);
                if((key.equals("aliases") || key.equals("tags")) && v instanceof List<?> list
                        && list.stream().allMatch(String.class::isInstance)) safe.put(key,list);
                if(key.equals("content_insets") && v instanceof Map) {
                    var insets=new TreeMap<String,Object>();
                    for(String edge:List.of("top","bottom","left","right"))
                        if(object(v).get(edge) instanceof Number n) insets.put(edge,n);
                    safe.put(key,insets);
                }
            }
            if(r.query.isEmpty() || matches(safe.get("display_name"),r.query) || matches(safe.get("aliases"),r.query)
                    || matches(safe.get("tags"),r.query)) rows.add(safe);
        }
        rows.sort(Comparator.comparing(i->str(i.get("id"))));
        return text(page(r,agent.id(),rows,"id"));
    }
    static Map<String,Object> text(Map<String,Object> value) {
        var out=new TreeMap<String,Object>();
        out.put("structuredContent",value);
        out.put("content",List.of(Map.of("type","text","text",encodeRpc(value))));
        out.put("isError",false);
        return out;
    }
}
