package org.agentmailbox.app.core;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.Json.*;

/** Disposable local account. The only peer is the offline renderer in check-border-port.py. */
public final class BorderPortTest {
    static final Agent TEST_AGENT = new Agent("demo_client");
    static final BufferedReader input = new BufferedReader(new InputStreamReader(System.in,UTF_8));
    static final Map<String,Raster> devices = new HashMap<>();
    static Path folder;
    static byte[] render(Map<String,Object> request) throws IOException {
        System.out.println(encodeRpc(request));
        String line = input.readLine();
        if (line==null) throw new EOFException();
        return line.getBytes(UTF_8);
    }
    static byte[] decode(Object value) { return Base64.getDecoder().decode(str(value)); }
    static final Remote.LocalShares HOST = new Remote.LocalShares() {
        public boolean mayRead(String a,String s) { return false; }
        public Map<String,Object> geometry(String a) {return Map.of("direct",false,"connected",false);}
        public byte[] catalog(String kind) throws IOException {
            return encodeRpc(object(readRpc(render(Map.of("kind",kind)))).get("items")).getBytes(UTF_8);
        }
        public Remote.Thumbnail thumbnail(String id,int size) throws IOException {
            var r=object(readRpc(render(Map.of("asset_id",id,"size",size))));
            return new Remote.Thumbnail(decode(r.get("packed")),str(r.get("revision")),str(r.get("hash")));
        }
        public Remote.Prepared prepare(Principal p, Envelope e, boolean oauth) throws IOException {
            eq(oauth,false);
            return new Remote.Prepared(render(Map.of("envelope",readRpc(e.bytes()))),false,()->{});
        }
        public int logicalRows(Job j,Remote.Prepared p) {
            return p==null ? 0 : ((Number)object(readRpc(p.data())).get("height")).intValue();
        }
        public Raster physical(String id) {return Objects.requireNonNull(devices.get(id));}
    };
    static LoopbackTest.Reply rpc(byte[] token,String tool,Map<String,Object> args) throws Exception {
        var q = new ProtocolTest.Input("legacyCall");
        q.params().put("name","mailbox_"+tool);
        q.params().put("arguments",args);
        return LoopbackTest.exchange(token,q,"",false);
    }
    static Map<String,Object> ok(byte[] t,String tool,Map<String,Object> args) throws Exception {
        var r=rpc(t,tool,args);
        eq(r.status(),200); eq(r.result().get("isError"),false);
        return object(r.result().get("structuredContent"));
    }
    static void denied(byte[] t,String tool,Map<String,Object> args,String code) throws Exception {
        var r=rpc(t,tool,args).result();
        eq(r.get("isError"),true);
        eq(object(readRpc(str(object(array(r.get("content")).get(0)).get("text")).getBytes(UTF_8))).get("error"),code);
    }
    static void blocked(byte[] t,boolean account,boolean credential,String asset,Map<String,Object> letter) throws Exception {
        var m=ok(t,"capabilities",Map.of());
        eq(m.get("account_local_stickers"),account);
        eq(m.get("credential_local_stickers"),credential);
        eq(m.get("local_stickers"),false);
        denied(t,"catalog",Map.of("kind","stickers"),"FORBIDDEN");
        denied(t,"asset_preview",Map.of("asset_id",asset),"FORBIDDEN");
        denied(t,"submit_letter",letter,"FORBIDDEN");
    }
    static byte[] image(Map<String,Object> result) {
        for(Object part:array(result.get("content"))) {
            var item=object(part);
            if ("image".equals(item.get("type"))) return decode(item.get("data"));
        }
        throw new AssertionError("No PNG");
    }
    static void proof(byte[] t,String label,Map<String,Object> job,String view,Raster expected) throws Exception {
        var params=new HashMap<>(job); params.put("view",view);
        var r=rpc(t,"preview",params).result();
        eq(r.get("isError"),false);
        var meta=object(r.get("structuredContent"));
        eq(meta.get("raster_hash"),expected.snapshotHash());
        eq(meta.get("view"),view);
        byte[] bytes=image(r);
        var png=ImageIO.read(new ByteArrayInputStream(bytes));
        eq(png.getWidth(),expected.width()); eq(png.getHeight(),expected.rows());
        byte[] data=expected.packed();
        for(int y=0;y<png.getHeight();y++) for(int x=0;x<png.getWidth();x++) {
            int bit=(data[y*expected.width()/8+x/8] >>> (7-x%8)) & 1;
            if (png.getRGB(x,y)!=(bit==1 ? 0xff000000 : 0xffffffff)) throw new AssertionError("pixel mismatch");
        }
        Files.write(folder.resolve(label+"-"+view+".png"),bytes);
    }
    static void run(Path dir) throws Exception {
        byte[] old,disabled,off,t;
        var grant=new Grant(EnumSet.of(Right.SUBMIT,Right.QUERY_OWN,Right.PROFILE,Right.PREVIEW),20,B.hard());
        try(var box=new Mailbox(new FileStore(dir),CLOCK,B,id->true)) {
            var admin=box.admin(ADMIN);
            admin.create(TEST_AGENT,"测试助手",grant);
            old=admin.issue(TEST_AGENT,grant.rights(),null).take();
            admin.setLocalStickers(TEST_AGENT,true);
            off=admin.issueLocal(TEST_AGENT,false,null).take();
            t=admin.issueLocal(TEST_AGENT,true,null).take();
            admin.create(OTHER,"未授权",grant);
            disabled=admin.issueLocal(OTHER,false,null).take();
            expect("DENIED",()->admin.issueLocal(OTHER,true,null));
        }
        try(var probe=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            LoopbackTest.port=probe.getLocalPort();
        }
        var fs=new FileStore(dir);
        try(var box=new Mailbox(fs,CLOCK,B,id->true);
            var listener=new Loopback(box,HOST,LoopbackTest.port,x->{})) {
            LoopbackTest.start(listener);
            var caps=ok(t,"capabilities",Map.of());
            for(String k:List.of("local_stickers","account_local_stickers","credential_local_stickers","submit","preview")) eq(caps.get(k),true);
            eq(caps.get("direct"),false);eq(caps.get("connected"),false);
            var items=array(ok(t,"catalog",Map.of("kind","stickers","query","好耶")).get("items"));
            String asset=str(object(items.get(0)).get("id"));
            var thumb=rpc(t,"asset_preview",Map.of("asset_id",asset,"size",144)).result();
            eq(ImageIO.read(new ByteArrayInputStream(image(thumb))).getWidth(),144);
            Files.write(folder.resolve("sticker.png"),image(thumb));
            var borders=array(ok(t,"catalog",Map.of("kind","borders")).get("items"));
            eq(borders.size(),6);
            var unique=new HashSet<String>();
            var args=new HashMap<String,Object>();
            args.put("body","阅读第二章并完成课后练习。");
            args.put("title","阅读清单");args.put("sender","测试助手");args.put("density","dense");
            args.put("stickers",List.of(Map.of("asset_id",asset,"size","M","slot","below_body")));
            args.put("request_id",UUID.randomUUID().toString());
            blocked(old,true,false,asset,args);blocked(off,true,false,asset,args);blocked(disabled,false,false,asset,args);
            var admin=box.admin(ADMIN);
            admin.setLocalStickers(TEST_AGENT,false);
            blocked(t,false,true,asset,args);
            admin.setLocalStickers(TEST_AGENT,true);
            blocked(old,true,false,asset,args);
            for (String bad:List.of("A","fine","tile","mailbox_border_missing_v1","../bad")) {
                args.put("border_id",bad);
                var r=rpc(t,"submit_letter",args);
                eq(r.status(),400);
                var err=object(object(readRpc(r.body())).get("error"));
                eq(object(err.get("data")).get("field"),"border_id");
            }
            eq(box.jobs().size(),0);
            System.err.println("PASS persisted old / new unchecked / no grant / revoked, field errors, catalog and thumbnail");
            var hashes=new HashSet<String>();
            for(Object item:borders) {
                var b=object(item);
                String id=str(b.get("id")),label=str(array(b.get("tags")).get(0));
                eq(unique.add(id),true);
                String request=UUID.randomUUID().toString();
                args.put("request_id",request);args.put("border_id",id);
                var sent=ok(t,"submit_letter",args);
                eq(sent.get("border_id"),id);eq(sent.get("body_dots").toString(),"14");
                eq(sent.get("may_print_immediately"),false);eq(sent.get("awaiting_local_approval"),true);
                eq(sent.get("replayed"),false);
                eq(ok(t,"submit_letter",args).get("replayed"),true);
                var other=new HashMap<>(args);
                other.put("border_id",object(borders.get((borders.indexOf(item)+1)%6)).get("id"));
                denied(t,"submit_letter",other,"IDEMPOTENCY_CONFLICT");
                var job=Map.<String,Object>of("job_id",request);
                denied(t,"preview",job,"PREVIEW_NOT_READY");
                var j=box.priorLetter(TEST_AGENT,request);
                eq(j.envelope().border.name(),id);
                eq(j.envelope().hash,sent.get("content_hash"));
                var page=object(readRpc(fs.frozen(j)));
                int rows=((Number)page.get("height")).intValue();
                var layout=object(page.get("layout"));
                eq(layout.get("border_id"),id);eq(layout.get("border_version"),b.get("revision"));
                eq(object(array(layout.get("stickers")).get(0)).get("asset_id"),asset);
                var raster=new Raster(P,rows,decode(page.get("packed")));
                eq(hashes.add(raster.snapshotHash()),true);
                var nativeBytes=decode(page.get("native"));
                byte[] padded=new byte[rows*3*156];
                for (int y=0;y<3*rows;y++) System.arraycopy(nativeBytes,144*y,padded,156*y+6,144);
                var device=new Raster(new Budget.Profile(1248,300,P.revision()),rows*3,padded);
                String snapshot=request+"_"+raster.snapshotHash();
                devices.put(snapshot,device);
                var key=Mailbox.Key.of(j.envelope());
                box.review(key);box.approve(key,raster,false,encodeRpc(layout));
                eq(object(readRpc(box.album().layout(snapshot).getBytes(UTF_8))).get("border_id"),id);
                proof(t,label,job,"layout",raster);proof(t,label,job,"device",device);
                var status=ok(t,"status",job);
                eq(status.get("state"),"WAITING_FOR_PRINTER");
                eq(status.get("operator_seen"),false);eq(status.get("device_ack"),false);
                System.err.println("PASS "+label+" "+b.get("display_name")+" "+rows+" rows, "+sent.get("layout_summary"));
            }
            eq(unique,new HashSet<>(Envelope.Border.catalogIds()));
            eq(box.jobs().size(),6);
            var plain=new HashMap<>(args);plain.remove("border_id");plain.remove("stickers");
            plain.put("request_id",UUID.randomUUID().toString());
            eq(ok(old,"submit_letter",plain).get("border_id"),"none");
            eq(box.jobs().size(),7);
            System.err.println("PASS original token plain letter, 6 unique frames, 12 verified previews, no dispatch");
        }
    }
    public static void main(String[] argv) throws Exception {
        folder=Files.createDirectories(Path.of(argv[0]));
        TransportTest.diskCase(BorderPortTest::run);
    }
}
