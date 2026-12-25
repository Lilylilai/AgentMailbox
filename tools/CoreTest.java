package org.agentmailbox.app.core;

import java.io.IOException;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.Budget.*;
import static org.agentmailbox.app.core.JobState.*;
import static org.agentmailbox.app.core.Mailbox.Key;
import static org.agentmailbox.app.core.Mailbox.Key.of;

public final class CoreTest {
    static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    static final Agent DEMO = new Agent("demo"), OTHER = new Agent("other");
    static final Budget B = new Budget();
    static final Grant ALL = new Grant(EnumSet.allOf(Right.class), 20, B.hard());
    static final Profile P = new Profile(384, 203, "c2-a");
    static Raster raster(Profile p, int rows, int first) {
        byte[] bytes = new byte[p.widthDots() / 8 * rows];
        bytes[0] = (byte) first;
        return new Raster(p,rows,bytes);
    }
    static final Raster R = raster(P,200,0xa5);
    static final Administrator ADMIN = Administrator.LOCAL;
    static int count;
    interface Action { void run() throws Exception; }

    static void test(String name, Action action) throws Exception {
        action.run();
        System.out.println("ok " + (++count) + " - " + name);
    }
    static void eq(Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) throw new AssertionError(actual + " != " + expected);
    }
    static void expect(String code, Action action) throws Exception {
        try { action.run(); }
        catch (Exception ex) {
            if (code.equals(ex.getMessage())) return;
            throw new AssertionError("expected " + code, ex);
        }
        throw new AssertionError("missing " + code);
    }
    static byte[] sample(String name) throws IOException {
        return Files.readAllBytes(Path.of("contracts/examples", name + ".json"));
    }
    static Map<String, Object> editable(Envelope e) {
        var m = Json.read(e.bytes());
        m.remove("content_hash");
        return m;
    }
    static Envelope seal(Map<String, Object> m) { return Envelope.seal(Json.encode(m).getBytes(UTF_8)); }
    static Envelope make(String template, List<?> blocks) throws IOException {
        var m = editable(Envelope.parse(sample("valid")));
        m.put("job_id", UUID.randomUUID().toString());
        m.put("blocks", blocks);
        m.put("template_id", template);
        return seal(m);
    }
    static Map<String, String> paragraph(String text) { return Map.of("type", "paragraph", "text", text); }
    static Map<String, String> image(String size) {
        return Map.of("type","sticker","size",size,"asset_id","cat","slot","center");
    }
    static Envelope note() throws IOException { return make("note", List.of(paragraph("纸"))); }
    static Mailbox open(Store store) throws IOException {
        Mailbox q = new Mailbox(store, CLOCK, B, "cat"::equals);
        q.authorize(ADMIN, DEMO, ALL);
        q.authorize(ADMIN, OTHER, ALL);
        q.tunnel(TunnelState.ONLINE);
        return q;
    }
    static Mailbox queue() throws IOException { return open(new Store.Memory()); }
    static void ready(Mailbox q, Envelope e, boolean auto) throws IOException {
        eq(q.deliver(DEMO, e.bytes()), RECEIVED);
        eq(q.review(of(e)).state(), AWAITING_CONFIRMATION);
        eq(q.approve(of(e), R, auto).report().printable(), true);
    }

    static void wire() throws Exception {
        test("independent digest vector, canonical round trip, NFC, CRLF, key order, signature", () -> {
            Envelope e = Envelope.parse(sample("valid"));
            eq(e.hash,"90df6edf9e1017c8ea19ba7635819691c37ea05bce4b6134957813ebd4475f69");
            eq(Arrays.equals(e.bytes(), Envelope.parse(e.bytes()).bytes()), true);
            String changed = new String(sample("valid"), UTF_8).replace("é\\n", "e\u0301\\r\\n")
                    .replaceFirst("\\{", "{\"signature\":\"opaque\",");
            eq(Envelope.parse(changed.getBytes(UTF_8)).hash, e.hash);
            eq(e.blocks.get(0).lines(), List.of("Café", "练习 📚"));
            eq(B.inspect(e,B.hard()).chars(), 8);
            expect("HASH_MISMATCH", () -> Envelope.parse(sample("bad-hash")));
            expect("UNKNOWN_FIELD", () -> Envelope.parse(sample("invalid")));
            expect("UNSUPPORTED_VERSION", () -> Envelope.parse(sample("future")));
        });
        test("bounded strict decoding and normalized duplicate keys", () -> {
            for (String s : List.of("{\"a\":1,\"\\u0061\":2}", "{\"a\":01}", "{\"a\":1.0}",
                    "{\"a\":\"\\ud800\"}", "[]", "{}junk", "[".repeat(50))) {
                expect("INVALID_FORMAT", () -> Envelope.parse(s.getBytes(UTF_8)));
            }
            expect("INVALID_FORMAT", () -> Envelope.parse(new byte[]{(byte) 0xff}));
            expect("PAYLOAD_LIMIT", () -> Envelope.parse(new byte[65537]));
            expect("PAYLOAD_LIMIT", () -> make("letter", List.of(paragraph("x".repeat(8193)))));
            expect("PAYLOAD_LIMIT", () -> make("note", List.of(paragraph("\n".repeat(512)))));
            expect("PAYLOAD_LIMIT", () -> make("card", Collections.nCopies(17, image("S"))));
            var m = editable(note());
            m.put("source","manual");
            expect("INVALID_FORMAT", () -> seal(m));
            m.remove("source");
            m.put("expires_at",m.get("created_at"));
            expect("INVALID_FORMAT", () -> seal(m));
        });
        test("all semantic block kinds and ordered verse lines survive", () -> {
            List<Object> blocks = new ArrayList<>();
            for (String k : List.of("heading","salutation","paragraph","closing","signature","date"))
                blocks.add(Map.of("type",k,"text","  莉 "));
            blocks.add(Map.of("type","verse","lines",List.of(" 一","","二 ")));
            blocks.add(image("M"));
            blocks.add(Map.of("type","divider"));
            blocks.add(Map.of("type","spacer"));
            Envelope e = Envelope.parse(make("letter",blocks).bytes());
            eq(e.blocks.size(),10);
            eq(e.blocks.get(6).lines(), List.of(" 一","","二 "));
            eq(e.blocks.get(7).size(),Envelope.Size.M);
        });
    }

    static void budgets() throws Exception {
        test("template and system bounds, static excess persists", () -> {
            var q = queue();
            var boundary = Envelope.parse(sample("boundary"));
            eq(B.inspect(boundary,B.hard()).over(),false);
            var big = make("note", List.of(paragraph("字".repeat(201))));
            eq(q.paste(big.bytes()).state(),OVER_BUDGET);
            eq(q.review(of(big)).state(),OVER_BUDGET);
            expect("NOT_READY", () -> q.start(of(big),R));
            eq(B.inspect(make("letter", List.of(paragraph("a".repeat(600)),paragraph("b".repeat(401)))),
                    B.hard()).splitAfter(), List.of(1));
            eq(B.inspect(make("note",List.of(paragraph("\n".repeat(80)))),B.hard()).issues(),Set.of(Issue.LINES));
        });
        test("short poem with too many lines, stanza-only cuts", () -> {
            Envelope poem = Envelope.parse(sample("over-budget"));
            var report = B.inspect(poem,B.hard());
            eq(report.issues(), Set.of(Issue.VERSE_LINES));
            eq(report.splitAfter(), List.of(1));
            eq(report.chars(),61);
            eq(queue().paste(poem.bytes()).state(),OVER_BUDGET);
            var sixty = make("poem",List.of(Map.of("type","heading","text","雨"),
                    Map.of("type","verse","lines",Collections.nCopies(60,"雨"))));
            eq(B.inspect(sixty,B.hard()).over(),false);
        });
        test("images, hero cap, border, paper width and estimate distinct from raster", () -> {
            var card = make("card",List.of(image("hero"),image("hero"),image("L"),paragraph("图")));
            eq(B.inspect(card,B.hard()).issues(), Set.of(Issue.IMAGES,Issue.HERO));
            eq(B.inspect(card,B.hard()).splitAfter(),List.of());
            Envelope text = make("note",List.of(paragraph("雨".repeat(192))));
            var narrow = new Profile(168,203,"narrow");
            eq(B.estimate(text,B.hard(),narrow).over(),true);
            eq(B.estimate(text,B.hard(),P).over(),false);
            eq(B.estimate(text,B.hard(),P).printable(),false);
            Envelope plain = make("note",List.of(paragraph("字".repeat(196)),image("hero"),image("S")));
            var data = editable(plain);
            data.put("border","tile");
            eq(B.estimate(plain,B.hard(),P).over(),false);
            eq(B.estimate(seal(data),B.hard(),P).over(),true);
            eq(B.finalCheck(plain,B.hard(),R).printable(),true);
        });
        test("exact raster boundary, warning and hard refusal", () -> {
            var e = make("letter",List.of(paragraph("莉")));
            var p = new Profile(384,254,"exact");
            for (int rows : List.of(1999,2000,3000,3001)) {
                var r = B.finalCheck(e,B.hard(),raster(p,rows,0));
                eq(r.longPaper(),rows >= 2000);
                eq(r.printable(),rows <= 3000);
            }
            var q = queue();
            q.paste(e.bytes());
            q.review(of(e));
            eq(q.approve(of(e),raster(p,3001,0),false).job().state(),OVER_BUDGET);
            expect("NOT_READY", () -> q.start(of(e),R));
        });
    }

    static void channels() throws Exception {
        test("all four channel combinations keep local draft, import, approval and editing", () -> {
            for (var tunnel : TunnelState.values()) for (var printer : PrinterState.values()) {
                var q = queue();
                q.tunnel(tunnel);
                boolean online = printer == PrinterState.ONLINE;
                q.printer(online ? P : null);
                eq(q.printer(),printer);
                eq(q.tunnel(),tunnel);
                var e = note();
                eq(q.draft(e).state(),DRAFT);
                eq(q.submitDraft(of(e)).state(),RECEIVED);
                var local = note();
                eq(q.paste(local.bytes()).owner(),null);
                q.review(of(local));
                q.approve(of(local),R,false);
                if (online) eq(q.start(of(local),R).key(),of(local));
                else eq(q.local(of(local)).state(),WAITING_FOR_PRINTER);
                var remote = note();
                if (tunnel == TunnelState.ONLINE) eq(q.deliver(DEMO,remote.bytes()),RECEIVED);
                else expect("TUNNEL_OFFLINE", () -> q.deliver(DEMO,remote.bytes()));
            }
        });
        test("manual cannot authenticate, merge channels once, no approval upgrade", () -> {
            var q = queue();
            var e = note();
            eq(q.paste(e.bytes()).owner(),null);
            expect("DENIED", () -> q.query(DEMO,e.id));
            q.review(of(e));
            expect("DENIED", () -> q.approve(of(e),R,true));
            q.approve(of(e),R,false);
            eq(q.deliver(DEMO,e.bytes()),WAITING_FOR_PRINTER);
            eq(q.deliver(DEMO,e.bytes()),WAITING_FOR_PRINTER);
            eq(q.jobs().size(),1);
            eq(q.local(of(e)).sources().size(),2);
            eq(q.local(of(e)).auto(),false);
            q.printer(P);
            eq(q.resumeOne().isPresent(),false);
            eq(q.local(of(e)).state(),READY_TO_PRINT);
            var m = editable(e);
            m.put("blocks",List.of(paragraph("different")));
            expect("ID_CONFLICT", () -> q.paste(seal(m).bytes()));
        });
        test("identity, own access, individual revocation, pending cap and preview", () -> {
            var q = queue();
            var e = note();
            expect("IDENTITY_MISMATCH", () -> q.deliver(OTHER,e.bytes()));
            ready(q,e,true);
            eq(q.preview(DEMO,e.id).orElseThrow(),R);
            expect("DENIED", () -> q.preview(OTHER,e.id));
            expect("DENIED", () -> q.query(OTHER,e.id));
            q.authorize(ADMIN,DEMO,new Grant(Set.of(Right.SUBMIT),1,B.hard()));
            expect("DENIED", () -> q.preview(DEMO,e.id));
            expect("DENIED", () -> q.query(DEMO,e.id));
            expect("PENDING_LIMIT", () -> q.deliver(DEMO,note().bytes()));
            eq(q.deliver(DEMO,e.bytes()),WAITING_FOR_PRINTER);
            q.revoke(ADMIN,DEMO);
            q.printer(P);
            eq(q.resumeOne().isPresent(),false);
            expect("DENIED", () -> q.start(of(e),R));
            var m = editable(note());
            m.put("agent_id","other");
            eq(q.deliver(OTHER,seal(m).bytes()),RECEIVED);
        });
        test("missing assets, sticker permission and reduced account budget before send", () -> {
            var q = queue();
            var e = make("card",List.of(image("S")));
            var missing = new Mailbox(new Store.Memory(),CLOCK,B,id -> false);
            expect("ASSET_MISSING", () -> missing.paste(e.bytes()));
            q.authorize(ADMIN,DEMO,new Grant(Set.of(Right.SUBMIT),2,B.hard()));
            expect("DENIED", () -> q.deliver(DEMO,e.bytes()));
            q.authorize(ADMIN,DEMO,ALL);
            ready(q,e,true);
            q.printer(P);
            q.authorize(ADMIN,DEMO,new Grant(ALL.rights(),2,new Limits(100,10,2,10)));
            expect("OVER_BUDGET", () -> q.start(of(e),R));
            eq(q.local(of(e)).state(),OVER_BUDGET);
        });
        test("reconnection releases at most one previously authorized job, never drains", () -> {
            var q = queue();
            var a = note(); var b = note(); var c = note();
            ready(q,a,true);
            ready(q,b,true);
            ready(q,c,false);
            q.tunnel(TunnelState.OFFLINE);
            q.printer(P);
            eq(q.jobs().stream().filter(j -> j.state() == READY_TO_PRINT).count(),3L);
            var first = q.resumeOne().orElseThrow();
            eq(first.key().equals(of(c)),false);
            q.deviceAck(first.key());
            q.printer(P);
            eq(q.resumeOne().isPresent(),false);
            eq(q.jobs().stream().filter(j -> j.state() == READY_TO_PRINT).count(),2L);
        });
        test("configuration or raster revision changes invalidate approval", () -> {
            var q = queue();
            var e = note();
            ready(q,e,true);
            q.printer(new Profile(576,203,"new"));
            eq(q.local(of(e)).state(),AWAITING_CONFIRMATION);
            eq(q.local(of(e)).approved(),null);
            eq(q.resumeOne().isPresent(),false);
            expect("PROFILE_CHANGED", () -> q.approve(of(e),R,true));
            q.printer(P);
            q.approve(of(e),R,true);
            eq(q.resumeOne().isPresent(),false);
            expect("SNAPSHOT_CHANGED", () -> q.start(of(e),raster(P,200,0xb5)));
            eq(q.local(of(e)).state(),AWAITING_CONFIRMATION);
        });
    }

    static void safety() throws Exception {
        test("invalid transitions including ACK as paper and all post-send retries", () -> {
            for (JobState state : JobState.values()) if (state != READY_TO_PRINT)
                expect("ILLEGAL_TRANSITION", () -> state.next(JobState.Event.SEND));
            eq(SENDING.next(JobState.Event.ACK), DEVICE_ACCEPTED);
            for (JobState state : List.of(FAILED,CANCELLED,EXPIRED,PRINT_CONFIRMED))
                for (var event : JobState.Event.values()) expect("ILLEGAL_TRANSITION", () -> state.next(event));
            expect("ILLEGAL_TRANSITION", () -> SENDING.next(JobState.Event.FAIL));
            expect("ILLEGAL_TRANSITION", () -> RECEIVED.next(JobState.Event.PAPER));
        });
        test("concurrent delivery, exclusive send, stale hashes and repeated receipts", () -> {
            var q = queue();
            var e = note();
            var pool = Executors.newFixedThreadPool(8);
            try {
                List<Callable<JobState>> deliveries = Collections.nCopies(40, () -> q.deliver(DEMO,e.bytes()));
                for (var result : pool.invokeAll(deliveries)) eq(result.get(),RECEIVED);
                eq(q.jobs().size(),1);
                q.printer(P);
                q.review(of(e));
                q.approve(of(e),R,false);
                var stale = new Key(e.id,"b".repeat(64));
                expect("ID_CONFLICT", () -> q.start(stale,R));
                AtomicInteger starts = new AtomicInteger();
                List<Callable<Void>> claims = Collections.nCopies(32, () -> {
                    try { q.start(of(e),R); starts.incrementAndGet(); }
                    catch (IllegalStateException denied) { eq(denied.getMessage(),"NOT_READY"); }
                    return null;
                });
                for (var result : pool.invokeAll(claims)) result.get();
                eq(starts.get(),1);
                var other = note();
                ready(q,other,false);
                expect("PRINTER_BUSY", () -> q.start(of(other),R));
                expect("ID_CONFLICT", () -> q.deviceAck(stale));
                eq(q.deviceAck(of(e)).state(),DEVICE_ACCEPTED);
                eq(q.deviceAck(of(e)).state(),DEVICE_ACCEPTED);
                eq(q.deliver(DEMO,e.bytes()),DEVICE_ACCEPTED);
                q.confirmPaper(of(e));
                eq(q.deviceAck(of(e)).state(),DEVICE_ACCEPTED);
                eq(q.confirmPaper(of(e)).state(),DEVICE_ACCEPTED);
                eq(q.deliver(DEMO,e.bytes()),DEVICE_ACCEPTED);
                eq(q.local(of(e)).history().size(),6);
            } finally { pool.shutdownNow(); }
        });
        test("disconnect while sending, stale receipt and replay across transports", () -> {
            var q = queue();
            var e = note();
            q.printer(P);
            ready(q,e,true);
            q.start(of(e),R);
            q.printer(null);
            eq(q.paste(e.bytes()).state(),UNCERTAIN);
            eq(q.deviceAck(of(e)).state(),UNCERTAIN);
            q.printer(P);
            eq(q.resumeOne().isPresent(),false);
            expect("NOT_READY", () -> q.start(of(e),R));
        });
        test("split UUIDs, reprint only the selected child, siblings unchanged", () -> {
            var q = queue();
            var parent = note();
            List<Envelope> children = new ArrayList<>();
            for (int n = 1; n <= 2; n++) {
                var m = editable(note());
                m.put("parent_job_id",parent.id);
                m.put("split",Map.of("index",n,"count",2));
                m.put("blocks",List.of(paragraph("第"+n+"张")));
                var child = seal(m);
                children.add(child);
                ready(q,child,false);
            }
            q.printer(P);
            var selected = children.get(1);
            q.start(of(selected),R);
            q.deviceAck(of(selected));
            q.confirmPaper(of(selected));
            var copy = selected.reprint(NOW,NOW.plusSeconds(90));
            eq(copy.id.equals(selected.id),false);
            eq(copy.reprintOf,selected.id);
            eq(copy.part,selected.part);
            eq(copy.blocks,selected.blocks);
            eq(q.paste(copy.bytes()).state(),RECEIVED);
            eq(q.local(of(children.get(0))).state(),READY_TO_PRINT);
            eq(q.local(of(selected)).state(),DEVICE_ACCEPTED);
            eq(q.jobs().size(),3);
        });
    }


    static class InterruptingStore implements Store {
        final Store actual;
        boolean before, after;
        InterruptingStore(Store actual) { this.actual = actual; }
        public Set<String> ids() throws IOException { return actual.ids(); }
        public Set<String> quarantined() throws IOException { return actual.quarantined(); }
        public byte[] read(String id) throws IOException { return actual.read(id); }
        public Optional<byte[]> accounts() throws IOException { return actual.accounts(); }
        public void replaceAccounts(byte[] data) throws IOException { actual.replaceAccounts(data); }
        public void putSnapshot(Raster r) throws IOException { actual.putSnapshot(r); }
        public Optional<Raster> snapshot(Raster.Ref ref) throws IOException { return actual.snapshot(ref); }
        public void quarantine(String id) throws IOException { actual.quarantine(id); }
        public void replace(String id, byte[] bytes) throws IOException {
            if (before) throw new IOException("INTERRUPTED");
            actual.replace(id,bytes);
            if (after) throw new IOException("INTERRUPTED");
        }
        public void close() throws IOException { actual.close(); }
    }
    static void disk() throws Exception {
        test("restart before sending, during sending, after ACK and after paper", () -> {
            for (int point = 0; point < 4; point++) {
                Store.Memory store = new Store.Memory();
                var e = note();
                try (var q = open(store)) {
                    q.printer(P);
                    ready(q,e,true);
                    if (point >= 1) q.start(of(e),R);
                    if (point >= 2) q.deviceAck(of(e));
                    if (point >= 3) q.confirmPaper(of(e));
                }
                try (var q = open(store)) {
                    var expected = List.of(WAITING_FOR_PRINTER,UNCERTAIN,DEVICE_ACCEPTED,DEVICE_ACCEPTED).get(point);
                    eq(q.deliver(DEMO,e.bytes()),expected);
                    eq(q.local(of(e)).observation()!=null,point==3);
                    eq(q.local(of(e)).acknowledged(),point>=2);
                    if(point>=2) eq(q.local(of(e)).stage(),"COMPLETION_UNVERIFIED");
                    q.printer(P);
                    eq(q.resumeOne().isPresent(),point == 0);
                    if (point != 0) expect("NOT_READY", () -> q.start(of(e),R));
                    if (point == 1) {
                        eq(q.deviceAck(of(e)).state(),UNCERTAIN);
                        var seen=q.observePaper(of(e),"亲眼看见");
                        eq(seen.state(),UNCERTAIN);
                        eq(seen.observation().note(),"亲眼看见");
                        eq(seen.acknowledged(),false);
                        eq(seen.stage(),"UNCERTAIN");
                    }
                    if (point == 2) eq(q.lost(of(e)).state(),UNCERTAIN);
                }
            }
        });
        test("cancelled, expired, failed, draft and uncertain records survive a rebuild", () -> {
            var store = new Store.Memory();
            var a = note(); var b = note(); var c = note(); var d = note(); var draft = note();
            try (var q = open(store)) {
                q.paste(a.bytes());
                q.cancel(of(a));
                q.paste(b.bytes());
                q.paste(c.bytes());
                q.failBeforeSend(of(c));
                q.printer(P);
                ready(q,d,false);
                q.start(of(d),R);
                q.lost(of(d));
                q.draft(draft);
            }
            try (var q = open(store)) { eq(q.local(of(draft)).state(),DRAFT); }
            try (var q = new Mailbox(store,Clock.fixed(b.expiresAt,ZoneOffset.UTC),B,id -> true)) {
                eq(q.paste(a.bytes()).state(),CANCELLED);
                eq(q.paste(b.bytes()).state(),EXPIRED);
                eq(q.paste(c.bytes()).state(),FAILED);
                eq(q.paste(d.bytes()).state(),UNCERTAIN);
                eq(q.jobs().size(),5);
            }
        });
        test("disk ownership, stale temp, interrupted replace, quarantine and durable ID block", () -> {
            Path dir = Files.createTempDirectory("mailbox-test");
            try {
                var e = note(); var good = note();
                var faulty = new InterruptingStore(new FileStore(dir));
                try (var q = open(faulty)) {
                    try (var second = new FileStore(dir)) { throw new AssertionError("second writer"); }
                    catch (OverlappingFileLockException expected) { /* locked */ }
                    q.printer(P);
                    ready(q,e,false);
                    q.paste(good.bytes());
                    Files.writeString(dir.resolve(e.id+".tmp"),"torn");
                    faulty.before = true;
                    expect("INTERRUPTED", () -> q.start(of(e),R));
                    expect("STORE_CLOSED", q::jobs);
                }
                var late = new InterruptingStore(new FileStore(dir));
                try (var q = open(late)) {
                    eq(q.local(of(e)).state(),WAITING_FOR_PRINTER);
                    q.printer(P);
                    late.after = true;
                    expect("INTERRUPTED", () -> q.start(of(e),R));
                }
                try (var q = open(new FileStore(dir))) {
                    eq(q.local(of(e)).state(),UNCERTAIN);
                    eq(q.local(of(good)).state(),RECEIVED);
                }
                Path file = dir.resolve(e.id+".job");
                Files.writeString(file,Files.readString(file).replace("SEND","FAKE"));
                for (int n = 0; n < 2; n++) try (var q = open(new FileStore(dir))) {
                    eq(q.quarantined(),Set.of(e.id));
                    eq(Files.exists(dir.resolve(e.id+".bad")),true);
                    expect("ID_QUARANTINED", () -> q.paste(e.bytes()));
                    eq(q.jobs().size(),1);
                    eq(q.local(of(good)).state(),RECEIVED);
                }
            } finally {
                try (var files = Files.newDirectoryStream(dir)) { for (var file : files) Files.delete(file); }
                Files.delete(dir);
            }
        });
    }
    public static void main(String[] args) throws Exception {
        wire();
        budgets();
        channels();
        safety();
        disk();
        System.out.println("PASS " + count + " groups");
    }
}
