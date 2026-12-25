package org.agentmailbox.app.core;

import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Private sidecars. Job events own the mutable state. A queue operation never unlinks a plate. */
public final class Album {
    private final FileStore files;
    Album(FileStore files) { this.files = files; }

    public record Entry(String id, Job job, Raster.Ref ref, Instant created, boolean deleted) {}
    public static String sha(byte[] data) {
        try {
            StringBuilder s = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(data))
                s.append(Integer.toHexString(256 + (b & 255)).substring(1));
            return s.toString();
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private Path path(String id,String ext) {
        if (!id.matches("[0-9a-f-]{36}_[0-9a-f]{64}")) throw new IllegalArgumentException("BAD_ID");
        return files.albumDirectory().resolve(id + ext);
    }
    private String identifier(Job j,Raster.Ref ref) { return j.id()+"_"+ref.snapshotHash(); }

    /** Publish pixels before metadata. A failed approval cannot replace a sealed plate. */
    public void pinDevice(String id,byte[] packed) throws IOException {
        Path p=path(id,".native");
        if(Files.exists(path(id,".deleted"))) throw new IOException("REMOVED");
        if(Files.exists(path(id,".plate"))) {
            if(!Arrays.equals(packed,device(id))) throw new IOException("LAYOUT_CONFLICT");
            return;
        }
        files.atomic(p,packed);
        if(!Arrays.equals(packed,device(id))) throw new IOException("DAMAGED");
    }
    /** Optional local overlay. Legacy journals ignore .archive, no record is rewritten. */
    public record Annotation(String title,String note) {}
    private String defaultTitle(Entry entry) {
        Envelope e=entry.job().envelope();
        String heading="", recipient="", body="";
        for(var block:e.blocks) for(var line:block.lines()) {
            String s=line.trim();
            if(s.isEmpty()) continue;
            switch(block.type()) {
                case heading -> { if(heading.isEmpty()) heading=s; }
                case salutation -> { if(recipient.isEmpty()) recipient=s; }
                case paragraph,verse -> { if(body.isEmpty()) body=s; }
                default -> {}
            }
        }
        String template=switch(e.template) {case note->"纸条"; case letter->"信件"; case card->"卡片"; case poem->"诗歌";};
        String date=entry.created().atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString();
        String name=!heading.isEmpty()?heading:!recipient.isEmpty()?recipient+" · "+template:
            !body.isEmpty()?body:template+" · "+date;
        return name.substring(0,name.offsetByCodePoints(0,Math.min(32,name.codePointCount(0,name.length()))));
    }
    public synchronized Annotation annotation(Entry e) throws IOException {
        Path p=path(e.id(),".archive");
        if(!Files.exists(p)) return new Annotation(defaultTitle(e),"");
        if(Files.size(p)>8192) throw new IOException("ARCHIVE_SIZE");
        var data=Json.read(Files.readAllBytes(p));
        String name=Json.str(data.get("archive_title"));
        return new Annotation(name.isEmpty()?defaultTitle(e):name,Json.str(data.get("archive_note")));
    }
    public synchronized Annotation annotate(Entry e,String field,String value) throws IOException {
        boolean title=field.equals("archive_title");
        if(!(title || field.equals("archive_note")) || value.length()>(title?64:600)
            || value.chars().anyMatch(c -> Character.isISOControl(c) && !(!title && c=='\n')))
            throw new IllegalArgumentException("BAD_ANNOTATION");
        Path p=path(e.id(),".archive");
        var data=new TreeMap<String,Object>();
        data.put("archive_title",""); data.put("archive_note","");
        if(Files.exists(p)) {
            annotation(e);
            data.putAll(Json.read(Files.readAllBytes(p)));
        }
        data.put(field,value.trim());
        byte[] bytes=Json.encode(data).getBytes(UTF_8);
        Json.read(bytes);
        files.atomic(p,bytes);
        return annotation(e);
    }

    public void diagnostic(String id,String json) throws IOException {
        if(json.length()>4096) throw new IOException("TRACE_LIMIT");
        files.atomic(path(id,".trace"),json.getBytes(UTF_8));
    }
    public String diagnostic(String id) throws IOException {
        Path p=path(id,".trace");
        if(Files.size(p)>8192) throw new IOException("TRACE_LIMIT");
        return new String(Files.readAllBytes(p),UTF_8);
    }
    public byte[] device(String id) throws IOException {
        Path p=path(id,".native");
        if(Files.exists(path(id,".deleted")) || Files.size(p)>Raster.MAX_BYTES) throw new IOException("DAMAGED");
        return Files.readAllBytes(p);
    }
    // Box-average at most the first 156 thumbnail rows. No bitmap or PNG allocation.
    private static byte[] reduce(Raster raster) {
        int w=raster.width(), h=raster.rows(), rows=Math.max(1,Math.min(156,h*96/w));
        byte[] src=raster.packed(), out=new byte[rows*96];
        for(int y=0;y<rows;y++) for(int x=0;x<96;x++) {
            int black=0, count=0;
            for(int j=y*w/96;j<Math.min(h,(y+1)*w/96);j++)
                for(int i=x*w/96;i<(x+1)*w/96;i++) {
                    if((src[(j*w+i)/8] & (128>>(i%8)))!=0) black++;
                    count++;
                }
            out[y*96+x]=(byte)(255-255*black/Math.max(1,count));
        }
        return out;
    }
    public byte[] thumbnail(Entry e) throws IOException {
        String id=e.id();
        Path cache=path(id,".thumb");
        if(!available(id)) {
            if(Files.exists(path(id,".deleted")) || Files.exists(path(id,".plate"))) throw new IOException("UNAVAILABLE");
            // Pre-album legacy snapshot. Never synthesize a journal event.
            return reduce(files.snapshot(e.ref()).orElseThrow(()->new IOException("DAMAGED")));
        }
        if(Files.isRegularFile(cache) && Files.size(cache)<=96*156) {
            byte[] bytes=Files.readAllBytes(cache);
            if(bytes.length>0 && bytes.length%96==0) return bytes;
        }
        // Legacy miss. Validate one image, then use the original packed raster.
        png(id);
        Raster r=files.snapshot(e.ref()).orElseThrow(()->new IOException("DAMAGED"));
        byte[] data=reduce(r);
        synchronized(this) {
            if(!available(id)) throw new IOException("REMOVED");
            files.atomic(cache,data);
        }
        return data;
    }
    void archive(Job j,Raster raster,Instant now,String layout) throws IOException {
        String id=identifier(j,raster.ref());
        Path png=path(id,".png"), meta=path(id,".plate");
        if (Files.exists(path(id,".deleted"))) throw new IOException("REMOVED");
        if (Files.exists(meta)) {
            verify(j,raster);
            if (!layout.isEmpty() && !layout.equals(layout(id))) throw new IOException("LAYOUT_CONFLICT");
            return;
        }
        if (layout.isEmpty()) {
            // Legacy hosts supplied only pixels. Do not infer their missing revisions.
            Map<String,Object> legacy=new TreeMap<>();
            legacy.put("layout_version",raster.profile().revision());
            legacy.put("template_id",j.envelope().template.name());
            legacy.put("font_id","legacy_unspecified");
            legacy.put("border_id",j.envelope().border.name());
            legacy.put("border_version","v1");
            legacy.put("stickers",Collections.emptyList());
            layout=Json.encode(legacy);
        }
        if (layout.length()>65536) throw new IOException("LAYOUT_LIMIT");
        byte[] bytes=PreviewPng.encode(new Mailbox.Preview(Mailbox.Key.of(j.envelope()),raster));
        Map<String,Object> m=new TreeMap<>();
        m.put("snapshot_id",id); m.put("job_id",j.id()); m.put("raster_hash",raster.snapshotHash());
        m.put("content_hash",j.envelope().hash); m.put("png_hash",sha(bytes));
        m.put("layout",layout); m.put("width",raster.width()); m.put("height",raster.rows());
        m.put("layout_content_hash",Json.digest(j.envelope().hash+"|"+layout+"|"+raster.snapshotHash()));
        m.put("created_at",now.toString());
        if (raster.profile().revision().startsWith("c2_") && raster.width()>=384)
            files.atomic(path(id,".editor"),LogicalPlate.extract(raster));
        files.atomic(png,bytes);
        files.atomic(meta,Json.encode(m).getBytes(UTF_8));
        try { files.atomic(path(id,".thumb"),reduce(raster)); }
        catch(IOException ignored) { /* Optional cache. The reader retries missing entries. */ }
        verify(j,raster);
    }
    private Map<String,Object> metadata(String id) throws IOException {
        return Json.read(Files.readAllBytes(path(id,".plate")));
    }
    public String layout(String id) throws IOException { return Json.str(metadata(id).get("layout")); }
    void verify(Job j,Raster r) throws IOException {
        String id=identifier(j,r.ref());
        Map<String,Object> m=metadata(id);
        byte[] original=PreviewPng.encode(new Mailbox.Preview(Mailbox.Key.of(j.envelope()),r));
        if (!id.equals(m.get("snapshot_id")) || !j.envelope().hash.equals(m.get("content_hash"))
                || !Json.digest(j.envelope().hash+"|"+m.get("layout")+"|"+r.snapshotHash()).equals(m.get("layout_content_hash"))
                || !sha(original).equals(m.get("png_hash")) || !Arrays.equals(original,png(id)))
            throw new IOException("ALBUM_MISMATCH");
    }
    boolean available(String id) {
        return !Files.exists(path(id,".deleted")) && Files.isRegularFile(path(id,".png")) && Files.isRegularFile(path(id,".plate"));
    }
    public byte[] png(String id) throws IOException {
        if (Files.exists(path(id,".deleted"))) throw new IOException("REMOVED");
        byte[] bytes=Files.readAllBytes(path(id,".png"));
        if (!sha(bytes).equals(metadata(id).get("png_hash"))) throw new IOException("DAMAGED");
        return bytes;
    }
    public List<Entry> entries(List<Job> jobs) {
        Map<String,Entry> result=new LinkedHashMap<>();
        for(Job job:jobs) for(Job.Change event:job.history()) {
            if(event.raster()==null) continue;
            String id=identifier(job,event.raster());
            result.putIfAbsent(id,new Entry(id,job,event.raster(),event.at(),Files.exists(path(id,".deleted"))));
        }
        List<Entry> entries=new ArrayList<>(result.values());
        entries.sort(Comparator.comparing(Entry::created).reversed());
        return entries;
    }
    public void migrate(Entry entry) throws IOException {
        if (entry.deleted() || Files.exists(path(entry.id(),".plate"))) return;
        Raster r=files.snapshot(entry.ref()).orElseThrow(()->new IOException("ASSET_MISSING"));
        archive(entry.job(),r,entry.created(),"");
    }
    public Raster original(Entry entry) throws IOException {
        Raster r=files.snapshot(entry.ref()).orElseThrow(()->new IOException("ASSET_MISSING"));
        verify(entry.job(),r);
        return r;
    }
    synchronized void remove(Entry e,List<Job> jobs) throws IOException {
        files.atomic(path(e.id(),".deleted"),new byte[]{1});
        Files.deleteIfExists(path(e.id(),".png"));
        Files.deleteIfExists(path(e.id(),".editor"));
        Files.deleteIfExists(path(e.id(),".native"));
        Files.deleteIfExists(path(e.id(),".thumb"));
        if(entries(jobs).stream().noneMatch(a->!a.deleted() && a.ref().equals(e.ref())))
            files.removeSnapshot(e.ref());
    }
}
