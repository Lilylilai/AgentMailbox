package org.agentmailbox.app.core;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.Json.*;
import static org.agentmailbox.app.core.ProtocolTest.*;
import static org.agentmailbox.app.core.DiscoveryTest.*;
import static org.agentmailbox.app.core.Access.*;

public class LetterTest {
    static void invalidField(HttpAdapter api, byte[] token, String tool, Map<String,Object> args, String field) {
        var response=call(api,token,tool,args);
        rpcError(response,400,-32602);
        var error=object(object(readRpc(response.body())).get("error"));
        eq(object(error.get("data")).get("field"),field);
        eq(str(error.get("message")).contains(field),true);
        eq(text(response).contains("SECRET"),false);
    }

    // Exercise the two examples actually published by the adapter. Use a
    // disposable journal, synthetic plate and simulated events, never Bluetooth.
    static void walkthrough() throws Exception {
        TransportTest.diskCase(dir -> {
            try (var box=new Mailbox(new FileStore(dir),CLOCK,B,DOG::equals)) {
                box.admin(ADMIN).create(DEMO,"Demo",ALL);
                var token=AdminTest.issue(box);
                var api=new HttpAdapter(new Remote(box,host,Loopback.MAX_PNG),HOST);
                var tools=array(result(send(api,token,"legacyList")).get("tools"));
                var caps=readResult(api,token,"capabilities",Map.of());
                var names=new ArrayList<String>();
                for (var raw:tools) {
                    var def=object(raw);
                    names.add(str(def.get("name")));
                    var props=object(object(def.get("inputSchema")).get("properties"));
                    for(var property:props.values())
                        eq(str(object(property).get("description")).isBlank(),false);
                }
                eq(caps.get("server_tools"),names);
                eq(caps.get("server_version"),Mcp.VERSION);
                var letter=object(tools.get(0));
                eq(letter.get("name"),Letter.NAME);
                var props=object(object(letter.get("inputSchema")).get("properties"));
                for (var key:List.of("heading_size","signature_size","body_size","density")) {
                    var field=object(props.get(key));
                    String help=str(field.get("description"));
                    eq(help.contains("默认"),true);
                    for(var size:array(field.get("enum"))) {
                        String dots=key.equals("density") ? object(caps.get("letter_density_dots")).get(size).toString()
                                : Integer.toString(Envelope.TextSize.valueOf(str(size)).dots);
                        eq(help.contains(str(size)) && help.contains(dots+" 点"),true);
                    }
                }
                eq(object(props.get("density")).containsKey("default"),false);
                String[] help=str(letter.get("description")).split("\\n");
                var minimal=object(readRpc(utf(help[1].substring(help[1].indexOf('{')))));
                eq(minimal.keySet(),Set.of("request_id","body"));
                var basic=readResult(api,token,"submit_letter",minimal);
                eq(basic.get("body_dots").toString(),"18");
                var longForm=object(readRpc(utf(help[2].substring(help[2].indexOf('{')))));
                var sticker=object(array(longForm.get("stickers")).get(0));
                var page=readResult(api,token,"catalog",Map.of("kind","stickers"));
                var first=object(array(page.get("items")).get(0));
                sticker.put("asset_id",first.get("id"));
                var sent=readResult(api,token,"submit_letter",longForm);
                eq(sent.get("replayed"),false);
                eq(sent.get("awaiting_local_approval"),true);
                eq(sent.get("may_print_immediately"),false);
                eq(sent.get("state"),"RECEIVED");
                eq(sent.get("body_dots").toString(),"14");
                eq(sent.get("heading_dots").toString(),"22");
                eq(sent.get("signature_dots").toString(),"16");
                eq(str(sent.get("layout_summary")).contains("254.0 毫米"),true);
                var replay=readResult(api,token,"submit_letter",longForm);
                eq(replay.get("replayed"),true);
                eq(replay.get("content_hash"),sent.get("content_hash"));
                String id=str(sent.get("job_id"));
                var jobs=array(readResult(api,token,"jobs",Map.of()).get("items"));
                eq(jobs.stream().filter(x -> id.equals(object(x).get("job_id"))).count(),1L);
                Map<String,Object> job=Map.of("job_id",id);
                business(call(api,token,"preview",job),"PREVIEW_NOT_READY");
                var key=Mailbox.Key.of(box.priorLetter(DEMO,id).envelope());
                box.review(key);
                eq(readResult(api,token,"status",job).get("state"),"AWAITING_CONFIRMATION");
                box.approve(key,R,false);
                eq(readResult(api,token,"status",job).get("stage"),"APPROVED");
                var image=result(call(api,token,"preview",job));
                eq(object(array(image.get("content")).get(1)).get("mimeType"),"image/png");
                box.printer(P);
                eq(box.resumeOne().isPresent(),false);
                box.start(key,R);
                box.deviceAck(key);
                var ack=readResult(api,token,"status",job);
                eq(ack.get("device_ack"),true); eq(ack.get("operator_seen"),false);
                box.confirmPaper(key);
                eq(readResult(api,token,"status",job).get("operator_seen"),true);
                longForm.put("request_id",UUID.randomUUID().toString());
                longForm.put("body_size","large");
                longForm.put("heading_size","display");
                longForm.put("signature_size","standard");
                longForm.put("density","micro");
                var tiny=readResult(api,token,"submit_letter",longForm);
                eq(tiny.get("body_dots").toString(),"13");
                eq(tiny.get("heading_dots").toString(),"28");
                eq(tiny.get("signature_dots").toString(),"18");
                eq(str(tiny.get("layout_summary")).contains("校样"),true);
                for(String field:List.of("heading_size","body_size","signature_size","density","template","request_id")) {
                    var bad=new HashMap<>(longForm);
                    bad.put(field,"SECRET");
                    invalidField(api,token,"submit_letter",bad,field);
                }
                invalidField(api,token,"submit_letter",Map.of("request_id",id,"body","　"),"body");
                for (String field:List.of("asset_id","slot","size")) {
                    Object old=sticker.put(field,"SECRET");
                    invalidField(api,token,"submit_letter",longForm,"stickers[0]."+field);
                    sticker.put(field,old);
                }
                invalidField(api,token,"catalog",Map.of("kind","SECRET"),"kind");
                invalidField(api,token,"asset_preview",Map.of("asset_id",DOG,"size",64),"size");
                invalidField(api,token,"jobs",Map.of("limit",0),"limit");
                invalidField(api,token,"status",Map.of("job_id","SECRET"),"job_id");
                invalidField(api,token,"preview",Map.of("job_id",id,"view","SECRET"),"view");
                eq(box.jobs().size(),3);
            }
        });
        System.out.println("PASS tools/list examples, size precedence, receipt, retry, approval, preview, simulated ACK and observation, safe field diagnostics");
    }

    public static void main(String[] argv) throws Exception {
        walkthrough();
        for(var row:Map.of("comfortable",22,"standard",18,"dense",14,"micro",13).entrySet()) {
            TransportTest.diskCase(dir->{
                try(var box=AdminTest.fresh(new FileStore(dir))) {
                    var api=new HttpAdapter(new Remote(box,host,Loopback.MAX_PNG),HOST);
                    var token=AdminTest.issue(box);
                    var args=Map.<String,Object>of("request_id",UUID.randomUUID().toString(),"body","笔记","density",row.getKey());
                    var receipt=readResult(api,token,"submit_letter",args);
                    eq(receipt.get("body_dots").toString(),row.getValue().toString());
                    eq(((Number)receipt.get("estimated_mm")).doubleValue(),254.0);
                    eq(receipt.get("density"),row.getKey());
                    eq(readResult(api,token,"submit_letter",args).get("replayed"),true);
                    var changed=new HashMap<>(args);
                    changed.put("density",row.getValue()==13?"dense":"micro");
                    business(call(api,token,"submit_letter",changed),"IDEMPOTENCY_CONFLICT");
                    changed.put("density","ultra");
                    eq(call(api,token,"submit_letter",changed).status(),400);
                }
            });
        }
        prepared.set(0);
        TransportTest.diskCase(dir->{
            String id=UUID.randomUUID().toString();
            Map<String,Object> plain=Map.of("request_id",id,"body","你好\r\nCafe\u0301");
            byte[] token;
            String hash;
            try(var box=new Mailbox(new FileStore(dir),CLOCK,B,DOG::equals)) {
                var admin=box.admin(ADMIN);
                admin.create(DEMO,"Demo",ALL);
                token=AdminTest.issue(box);
                var api=new HttpAdapter(new Remote(box,host,Loopback.MAX_PNG),HOST);
                var tools=array(result(send(api,token,"list")).get("tools"));
                if(System.getenv("PLATE_DIR")!=null) Files.writeString(Path.of(System.getenv("PLATE_DIR"),"tools.json"),encodeRpc(tools));
                var def=object(tools.get(0));
                eq(def.get("name"),"mailbox_submit_letter");
                var schema=object(def.get("inputSchema"));
                eq(array(schema.get("required")),List.of("request_id","body"));
                eq(object(object(schema.get("properties")).get("body_size")).get("default"),"standard");
                String help=str(object(tools.get(1)).get("description"));
                Envelope.parse(utf(help.substring(help.indexOf('{'),help.lastIndexOf('}')+1)));
                var caps=readResult(api,token,"capabilities",Map.of());
                eq(caps.get("submit"),true);
                var a=readResult(api,token,"submit_letter",plain);
                eq(a.get("job_id"),id); eq(a.get("state"),"RECEIVED");
                eq(a.get("awaiting_local_approval"),true);eq(a.get("may_print_immediately"),false);
                hash=str(a.get("content_hash"));
                var e=Envelope.parse(box.jobs().get(0).envelope().bytes());
                eq(e.claimedAgent,DEMO.id());eq(e.hash,hash);eq(e.createdAt,NOW);eq(e.expiresAt,NOW.plusSeconds(86400));
                eq(e.blocks.get(0).textSize(),Envelope.TextSize.standard);
                var replay=readResult(api,token,"submit_letter",Map.of("request_id",id,"body","你好\nCafé","body_size","standard","template","letter"));
                eq(replay.get("content_hash"),hash);eq(replay.get("replayed"),true);eq(prepared.get(),1);
                var conflict=call(api,token,"submit_letter",Map.of("request_id",id,"body","改信"));
                business(conflict,"IDEMPOTENCY_CONFLICT");
                eq(object(result(conflict).get("structuredContent")).get("field"),"request_id");
                for(String bad:List.of("url","svg","path","agent_id","content_hash","font","created_at","expires_at")) {
                    var args=new HashMap<>(plain);args.put(bad,"other");
                    eq(call(api,token,"submit_letter",args).status(),400);
                }
                for(String bad:List.of(""," \n","　")) eq(call(api,token,"submit_letter",Map.of("request_id",id,"body",bad)).status(),400);
                var catalog=readResult(api,token,"catalog",Map.of("kind","stickers","query","？？？"));
                var item=object(array(catalog.get("items")).get(0));
                var dog=Map.of("asset_id",item.get("id"),"size","M","slot","below_body");
                var args=new HashMap<String,Object>(Map.of("request_id",UUID.randomUUID().toString(),"body","一\n\n二",
                    "body_size","standard","template","poem","stickers",List.of(dog),"title","诗","recipient","读者","sender","Demo"));
                var narrow=AdminTest.issue(box,Right.SUBMIT);
                business(call(api,narrow,"submit_letter",args),"FORBIDDEN");
                admin.setLocalStickers(DEMO,false);
                business(call(api,token,"submit_letter",args),"FORBIDDEN");
                admin.setLocalStickers(DEMO,true);
                args.put("stickers",Collections.nCopies(4,dog));
                eq(call(api,token,"submit_letter",args).status(),400);
                args.put("stickers",List.of(Map.of("asset_id","？？？","size","M","slot","center")));
                eq(call(api,token,"submit_letter",args).status(),400);
                args.put("stickers",List.of(dog));
                var pool=Executors.newFixedThreadPool(4);
                try {
                    var runs=pool.invokeAll(Collections.nCopies(8,(Callable<Object>)()->readResult(api,token,"submit_letter",args).get("content_hash")));
                    for(var r:runs)eq(r.get(),runs.get(0).get());
                } finally { pool.shutdownNow(); }
                eq(box.jobs().size(),2);
                var poem=box.priorLetter(DEMO,str(args.get("request_id"))).envelope();
                eq(poem.blocks.get(2).lines(),List.of("一","","二"));eq(poem.blocks.get(3).asset(),DOG);
                admin.create(OTHER,"other",ALL);
                var other=admin.issue(OTHER,AdminTest.RIGHTS,null).take();
                business(call(api,other,"submit_letter",plain),"FORBIDDEN");
                business(call(api,AdminTest.issue(box,Right.PROFILE),"submit_letter",plain),"FORBIDDEN");
                var oauth=new HttpAdapter(Remote.oauth(box,t->new Principal(DEMO,"fixture",Set.of(Right.SUBMIT),
                    NOW.plusSeconds(60),false),Loopback.MAX_PNG,host),HOST);
                args.put("request_id",UUID.randomUUID().toString());
                eq(readResult(oauth,token,"submit_letter",args).get("state"),"RECEIVED");
                eq(box.jobs().size(),3);
            }
            try(var box=AdminTest.reopen(new FileStore(dir),NOW.plusSeconds(120))) {
                var api=new HttpAdapter(new Remote(box,host,Loopback.MAX_PNG),HOST);
                eq(readResult(api,token,"submit_letter",plain).get("content_hash"),hash);
                eq(box.jobs().size(),3);
            }
        });
        System.out.println("PASS closed letter schema, catalog, OAuth and bearer rights, NFC/LF, concurrent and restart retries");
    }
}
