package org.agentmailbox.app.core;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.Json.*;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.ProtocolTest.*;

public class DiscoveryTest {
    static final String DOG="mbx_912ba57c96e54130b8dd0d54787f9c67";
    static final AtomicInteger prepared=new AtomicInteger();
    static final Remote.LocalShares host=new Remote.LocalShares() {
        public boolean mayRead(String a,String id) {return false;}
        public byte[] catalog(String kind) {
            return encodeRpc(List.of(
                Map.of("id",DOG,"display_name","疑惑","aliases",List.of("？？？"),"allow_remote_use",true,"path","PRIVATE"),
                Map.of("id","zzz","tags",List.of("动物"),"allow_remote_use",true),
                Map.of("id","PRIVATE","allow_remote_use",false))).getBytes(UTF_8);
        }
        public Remote.Thumbnail thumbnail(String id,int size) {
            if(!DOG.equals(id))return null;
            byte[] packed=new byte[size*size/8];packed[0]=(byte)128;
            return new Remote.Thumbnail(packed,"rev1",Album.sha(packed));
        }
        public int logicalRows(Job job,Remote.Prepared prepared) {return 1000;}
        public Remote.Prepared prepare(Principal p,Envelope e,boolean oauth) {
            prepared.incrementAndGet();
            return new Remote.Prepared("pin-v1".getBytes(UTF_8),()->{});
        }
    };
    static HttpAdapter.Response call(HttpAdapter api,byte[] token,String name,Map<String,Object> args) {
        Input v=new Input("legacyCall");
        v.params().put("name","mailbox_"+name);v.params().put("arguments",args);
        return v.send(api,token);
    }
    static Map<String,Object> readResult(HttpAdapter api,byte[] token,String name,Map<String,Object> args) {
        var reply=call(api,token,name,args);
        eq(text(reply).contains("PRIVATE"),false);
        var m=result(reply);eq(m.get("isError"),false);
        return object(m.get("structuredContent"));
    }
    public static void main(String[] args)throws Exception {
        TransportTest.diskCase(dir->{
            var disk=new FileStore(dir);
            try(var q=AdminTest.fresh(disk)) {
                var api=new HttpAdapter(new Remote(q,host,Loopback.MAX_PNG),HOST);
                var token=AdminTest.issue(q);
                var narrow=AdminTest.issue(q,Right.PROFILE,Right.PREVIEW);
                var admin=q.admin(ADMIN);
                admin.create(OTHER,"other",ALL);
                var other=admin.issue(OTHER,AdminTest.RIGHTS,null).take();
                eq(readResult(api,token,"capabilities",Map.of()).get("logical_width").toString(),"384");
                var first=readResult(api,token,"catalog",Map.of("kind","stickers","limit",1));
                var cursor=str(first.get("next_cursor"));
                eq(object(array(first.get("items")).get(0)).get("id"),DOG);
                var second=readResult(api,token,"catalog",Map.of("kind","stickers","cursor",cursor));
                eq(array(second.get("items")).size(),1);
                eq(object(array(second.get("items")).get(0)).get("id"),"zzz");
                for(String query:List.of("疑惑","???","动物"))
                    eq(array(readResult(api,token,"catalog",Map.of("kind","stickers","query",query)).get("items")).size(),1);
                eq(call(api,other,"catalog",Map.of("kind","stickers","cursor",cursor)).status(),400);
                business(call(api,narrow,"catalog",Map.of("kind","stickers")),"FORBIDDEN");
                for(int size:List.of(96,144,192)) {
                    var r=result(call(api,token,"asset_preview",Map.of("asset_id",DOG,"size",size)));
                    var data=Base64.getDecoder().decode(str(object(array(r.get("content")).get(1)).get("data")));
                    eq(data[24],(byte)1);eq(data[25],(byte)0);
                    var img=ImageIO.read(new ByteArrayInputStream(data));
                    eq(img.getWidth(),size);eq(img.getHeight(),size);
                    eq(img.getRGB(0,0),0xff000000);eq(img.getRGB(1,0),0xffffffff);
                    eq(object(r.get("structuredContent")).get("bitmap_hash"),Album.sha(host.thumbnail(DOG,size).packed()));
                }
                for(var t:List.of(narrow,AdminTest.issue(q,Right.LOCAL_STICKERS)))
                    business(call(api,t,"asset_preview",Map.of("asset_id",DOG)),"FORBIDDEN");
                for(Object bad:List.of(0,51,-1,"20",1.5))
                    eq(call(api,token,"catalog",Map.of("kind","stickers","limit",bad)).status(),400);
                for(String bad:List.of("？？？","../font","https://example.com",DOG+"/extra"))
                    eq(call(api,token,"asset_preview",Map.of("asset_id",bad)).status(),400);
                eq(call(api,token,"asset_preview",Map.of("asset_id",DOG,"size",100)).status(),400);
                eq(call(api,token,"jobs",Map.of("agent_id",OTHER.id())).status(),400);
                eq(send(api,token,"submit").status(),200);
                eq(send(api,token,"mailbox_submit").status(),200);
                eq(prepared.get(),1);
                eq(array(readResult(api,other,"jobs",Map.of()).get("items")).size(),0);
                eq(array(readResult(api,token,"jobs",Map.of("state","RECEIVED")).get("items")).size(),1);
                eq(array(readResult(api,token,"jobs",Map.of("state","FAILED")).get("items")).size(),0);
                business(call(api,narrow,"jobs",Map.of()),"FORBIDDEN");
                admin.setLocalStickers(DEMO,false);
                business(call(api,token,"asset_preview",Map.of("asset_id",DOG)),"FORBIDDEN");
            }
            var reopened=new FileStore(dir);
            try(var box=AdminTest.reopen(reopened,NOW)) {
                eq(new String(reopened.frozen(box.jobs().get(0)),UTF_8),"pin-v1");
            }
        });
        System.out.println("PASS MCP catalog privacy, scoped cursors, 1-bit thumbnails, account jobs and durable enqueue pin");
    }
}
