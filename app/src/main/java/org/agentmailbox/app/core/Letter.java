package org.agentmailbox.app.core;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.Json.*;

/** A closed composer. Only the authenticated host adds identity, times and the v1 seal. */
record Letter(String id,String template,List<Object> blocks,String bodySize,String borderId) {
    static final String NAME="mailbox_submit_letter";
    private static final List<String> sizes=List.of("compact","standard","large");
    private static final List<String> headings=List.of("compact","standard","large","display");
    private static final List<String> templates=List.of("note","letter","poem","card");
    private static final List<String> slots=List.of("title_side","above_body","below_body","footer_left","footer_right","center");
    private static final List<String> images=List.of("S","M","L","hero");
    private static final List<String> borders=Envelope.Border.catalogIds();
    private static final String DOTS="compact 16 点、standard 18 点、large 22 点";
    private static final String HELP="""
        普通写信首选。真实投递。先查 mailbox_capabilities，direct=true 时可能立即打印。校样请先关闭直达。
        最小示例 {"request_id":"2bdedb03-a7d6-427a-b0ca-ea2eff155a02","body":"这是一张测试纸条。"}
        阅读清单示例 {"request_id":"381d29bb-2906-4926-b079-4bd788e869fd","title":"阅读清单","body":"1. 阅读第二章。\\n2. 整理笔记，标出需要复习的章节。","density":"dense","heading_size":"large","sender":"读书小组","signature_size":"compact","border_id":"mailbox_border_vintage_full_v1","stickers":[{"asset_id":"mbx_b731abc88d0d4ddab7d005eba33b0ac9","size":"S","slot":"below_body"}]}
        新信换 UUID，贴纸 ID 换成 mailbox_catalog(kind=stickers) 返回的 id。边框用 mailbox_catalog(kind=borders) 的 id 填 border_id。原样重试保留 request_id。回报 body_dots 点、estimated_mm 估算毫米（若有）。用 job_id 查 mailbox_status，本机确认并留档后用 mailbox_preview。replayed=true 表示同号重试，勿重复投递。""";

    static Map<String,Object> definition() {
        var props=new TreeMap<String,Object>();
        props.put("request_id",Map.of("type","string","pattern","^"+Envelope.ID+"$","description",
            "每封新信生成小写 UUID v4。重试须同号同内容，改信换号。"));
        props.put("template",choice(templates,"letter","默认 letter 信件，note 便条，poem 分行诗，card 卡片。"));
        props.put("body",Map.of("type","string","minLength",1,"pattern","\\S","description",
            "必填非空白纯文本，保留换行。letter 最多 1000 字，含标题、称呼和署名，另受账户限制。"));
        props.put("border_id",Map.of("type","string","enum",borders,"description",
            "可选。取 mailbox_catalog(kind=borders) 的 items[].id，省略则无边框。改边框要用新 request_id。"));
        props.put("title",Map.of("type","string","description","可选标题，省略则不排印。"));
        props.put("recipient",Map.of("type","string","description","可选称呼，固定 standard 18 点。"));
        props.put("sender",Map.of("type","string","description","可选署名文字。"));
        props.put("heading_size",choice(headings,"large","标题独立选档，默认 large 22 点。"+DOTS+"、display 28 点（仅标题）。"));
        props.put("density",Map.of("type","string","enum",List.of("comfortable","standard","dense","micro"),
            "description","正文密度优先于 body_size。默认不指定，沿用 body_size（默认 standard 18 点）。comfortable 舒展 22 点、standard 标准 18 点、dense 省纸 14 点、micro 极省纸 13 点（先看手机校样）。"));
        props.put("body_size",choice(sizes,"standard","正文默认 standard 18 点。"+DOTS+"。指定 density 时以后者为准。"));
        props.put("signature_size",choice(sizes,"compact","署名独立选档，默认 compact 16 点。"+DOTS+"。"));
        var sticker=Map.of("type","object","additionalProperties",false,"required",List.of("asset_id","size","slot"),
            "properties",Map.of("asset_id",Map.of("type","string","pattern","^"+Discovery.ID+"$",
                "description","用 mailbox_catalog 的 stickers 结果 items[].id，别名仅可搜索。"),
                "size",Map.of("type","string","enum",images,"description","S 96、M 144、L 或 hero 192 点。本地固定样式优先。"),
                "slot",Map.of("type","string","enum",slots,"description","选择位置，例如 below_body 放在正文下。")));
        props.put("stickers",Map.of("type","array","maxItems",3,"items",sticker,
            "description","可选，最多 3 枚，card 最多 2 枚，hero 最多 1 枚，受账户限制。"));
        return Map.of("name",NAME,"description",HELP,
            "inputSchema",Map.of("type","object","properties",props,"required",List.of("request_id","body"),"additionalProperties",false),
            "annotations",Map.of("readOnlyHint",false,"destructiveHint",false,"idempotentHint",true,"openWorldHint",true));
    }
    static String advanced() {
        var example=parse(Map.of("request_id","01020304-0506-4708-890a-0b0c0d0e0f10","body","这是一张测试纸条。"))
            .seal("demo",Instant.parse("2026-01-01T00:00:00Z"));
        return "底层 Print Envelope v1 JSON 字符串，真实任务，直达可能出纸。普通来信优先 mailbox_submit_letter。最小示例（替换为 mailbox_profile 的 agent_id、新 UUID 和有效 UTC 时间，重算哈希）"
            +new String(example.bytes(),UTF_8)
            +"。顶层必填字段如示例，可选 sender_hint、signature、parent_job_id 与 split、reprint_of。source=manual 仅限本机。"
            +"文字块 type 为 heading/salutation/paragraph/closing/signature/date 配 text，verse 配 lines 字符串数组。可选 text_size 为 compact/standard/large，仅 heading 可用 display。divider/spacer 只填 type。"
            +"表情块 type=sticker，asset_id 用 mailbox_catalog 返回的稳定 id，size 为 S/M/L/hero，slot 为 "+slots+"。"
            +"content_hash 为移除顶层 content_hash 和 signature 后，对 LF 换行、NFC、递归按键升序、数组保序、无多余空格、非 ASCII 不转义的 UTF-8 JSON 计算 SHA-256 小写十六进制。重试复用 job_id 和原哈希及内容。";
    }
    private static Object choice(List<String> options,String initial,String help) {
        return Map.of("type","string","enum",options,"default",initial,"description",help);
    }
    private static String select(Map<String,Object> a,String key,List<String> options,String initial) {
        String v=str(a.getOrDefault(key,initial)); check(options.contains(v)); return v;
    }
    private static void text(List<Object> out,String kind,String value,String size) {
        if(value.isEmpty()) return;
        if(kind.equals("verse")) out.add(Map.of("type",kind,"lines",Arrays.asList(value.split("\n",-1)),"text_size",size));
        else out.add(Map.of("type",kind,"text",value,"text_size",size));
    }
    static Letter parse(Map<String,Object> args) {
        check(definitionProperties.containsAll(args.keySet()));
        var a=read(encodeRpc(args).getBytes(UTF_8));
        String id=str(a.get("request_id")), body=str(a.get("body"));
        check(id.matches(Envelope.ID) && body.codePoints().anyMatch(c->!Character.isWhitespace(c)&&!Character.isSpaceChar(c)));
        String t=select(a,"template",templates,"letter");
        var before=new ArrayList<Object>(); var after=new ArrayList<Object>(); var footer=new ArrayList<Object>();
        var raw=array(a.getOrDefault("stickers",List.of())); check(raw.size()<=3);
        for(Object item:raw) {
            var s=object(item);
            check(s.size()==3 && str(s.get("asset_id")).matches(Discovery.ID));
            String slot=select(s,"slot",slots,null);
            var target=switch(slot) {
                case "title_side","above_body" -> before;
                case "footer_left","footer_right" -> footer;
                default -> after;
            };
            target.add(Map.of("type","sticker","asset_id",s.get("asset_id"),"slot",slot,"size",select(s,"size",images,null)));
        }
        var out=new ArrayList<Object>();
        text(out,"heading",str(a.getOrDefault("title","")),select(a,"heading_size",headings,"large"));
        text(out,"salutation",str(a.getOrDefault("recipient","")),"standard");
        out.addAll(before);
        String size=select(a,"body_size",sizes,"standard");
        if(a.containsKey("density")) size=switch(str(a.get("density"))) {
            case "comfortable" -> "large";
            case "standard" -> "standard";
            case "dense" -> "dense";
            case "micro" -> "micro";
            default -> throw new IllegalArgumentException("INVALID_FORMAT");
        };
        text(out,t.equals("poem")?"verse":"paragraph",body,(size.equals("micro")||size.equals("dense"))?"compact":size);
        out.addAll(after);
        text(out,"signature",str(a.getOrDefault("sender","")),select(a,"signature_size",sizes,"compact"));
        out.addAll(footer);
        String border=a.containsKey("border_id") ? select(a,"border_id",borders,null) : "none";
        return new Letter(id,t,out,size,border);
    }
    private static final Set<String> definitionProperties=Set.of("request_id","template","body","title","recipient","sender",
        "heading_size","body_size","signature_size","density","stickers","border_id");
    Envelope seal(String agent,Instant time) {
        Instant start=time.truncatedTo(ChronoUnit.SECONDS);
        var data=new TreeMap<String,Object>(Map.of("schema_version",1,"job_id",id,"agent_id",agent,"template_id",template,
            "blocks",blocks,"border",borderId,"created_at",start.toString(),"expires_at",start.plusSeconds(86400).toString()));
        // Optional v1 hint binds the density to the content hash. Old readers accept
        // the compact fallback and use the already-frozen layout and device bytes.
        if(bodySize.equals("dense") || bodySize.equals("micro"))
            data.put("sender_hint","mailbox.density.v1."+bodySize);
        return Envelope.seal(encode(data).getBytes(UTF_8));
    }
}
