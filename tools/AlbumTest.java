package org.agentmailbox.app.core;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.io.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.Mailbox.Key.of;
import static org.agentmailbox.app.core.JobState.*;

public final class AlbumTest {
    static void local(Mailbox q, Envelope e, Raster plate, String layout) throws Exception {
        q.draft(e);
        q.submitDraft(of(e));
        q.review(of(e));
        eq(q.approve(of(e),plate,false,layout).report().printable(),true);
    }
    static void pixels(byte[] png, Mailbox.Dispatch d) throws Exception {
        BufferedImage b=ImageIO.read(new ByteArrayInputStream(png));
        Raster raster=d.snapshot();
        eq(b.getWidth(),raster.width()); eq(b.getHeight(),raster.rows());
        byte[] data=raster.packed();
        for(int n=0;n<raster.width()*raster.rows();n++) {
            int value=(data[n/8] & (128>>(n%8)))!=0?0:0xffffff;
            eq(b.getRGB(n%raster.width(),n/raster.width())&0xffffff,value);
        }
        System.out.println("PASS PNG vs Dispatch "+raster.width()*raster.rows()+" pixels. sha256="+Album.sha(png));
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("mailbox-album");
        try {
            Raster plate=R;
            if(args.length>0) {
                byte[] data=Files.readAllBytes(Path.of(args[0]));
                plate=new Raster(P,data.length/48,data);
            }
            var a=make("letter",List.of(paragraph("寄给明天的你")));
            var b=note();
            String layout="{\"font_id\":\"serif\",\"layout_version\":\"thermal-1\",\"border_id\":\"C\"}";
            byte[] png;
            String snapshot;
            try(var q=open(new FileStore(root))) {
                local(q,a,plate,layout);
                var entry=q.album().entries(q.jobs()).get(0);
                snapshot=entry.id();
                png=q.album().png(snapshot);
                eq(q.local(of(a)).state(),WAITING_FOR_PRINTER);
                q.printer(P);
                eq(q.resumeOne().isPresent(),false);
                var dispatch=q.start(of(a),plate);
                pixels(png,dispatch);
                if(args.length>1)Files.write(Path.of(args[1]),png);
                q.lost(of(a));
                eq(q.local(of(a)).state(),UNCERTAIN);
                local(q,b,R,"{}");
                eq(q.failBeforeSend(of(b)).state(),FAILED);
                ready(q,TransportTest.E,false);
                var remote=new Remote(q,TransportTest.directory());
                var item=q.album().entries(q.jobs()).stream().filter(e->e.job().owner()!=null).findFirst().orElseThrow();
                TransportTest.bytes(remote.handle(TransportTest.A,TransportTest.IMAGE).body(),q.album().png(item.id()));
                eq(q.local(of(TransportTest.E)).state(),READY_TO_PRINT);
                System.out.println("PASS remote preview = album PNG, no dispatch");
                q.revoke(ADMIN,DEMO);
            }
            try(var q=open(new FileStore(root))) {
                eq(q.jobs().size(),3);
                for(var e:q.album().entries(q.jobs())) {
                    var state=e.job().state();
                    q.album().original(e);
                    q.album().png(e.id());
                    eq(q.local(of(e.job().envelope())).state(),state);
                }
                eq(q.local(of(b)).state(),FAILED);
                eq(q.local(of(a)).state(),UNCERTAIN);
                eq(q.album().layout(snapshot),layout);
                TransportTest.bytes(q.album().png(snapshot),png);
                var copy=a.reprint(NOW,NOW.plusSeconds(7200));
                eq(copy.reprintOf,a.id);
                eq(copy.id.equals(a.id),false);
                local(q,copy,plate,layout);
                q.printer(P);
                var dispatch=q.start(of(copy),plate);
                eq(dispatch.snapshot(),plate);
                q.deviceAck(of(copy));
                q.confirmPaper(of(copy));
                expect("NOT_READY",()->q.start(of(copy),dispatch.snapshot()));
                expect("DENIED",()->q.removeImage(null,snapshot));
                q.removeImage(ADMIN,snapshot);
                eq(q.local(of(a)).state(),UNCERTAIN);
                eq(q.album().entries(q.jobs()).stream().filter(e->!e.deleted()).count(),3L);
                var reprint=q.album().entries(q.jobs()).stream().filter(e->e.job().id().equals(copy.id)).findFirst().orElseThrow();
                eq(q.album().original(reprint),plate);
                System.out.println("PASS restart, failed/uncertain retention, reprint lineage, one dispatch, shared reference deletion");
                var changed=note();
                local(q,changed,R,"{}");
                Files.write(root.resolve(changed.id+"_"+R.snapshotHash()+".png"),new byte[]{0});
                expect("DAMAGED",()->q.start(of(changed),R));
                eq(q.local(of(changed)).state(),READY_TO_PRINT);
                System.out.println("PASS damaged PNG blocked before SENDING");
            }
        } finally {
            try(var files=Files.walk(root)){
                for(var f:files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
            }
        }
    }
}
