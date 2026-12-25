package org.agentmailbox.app.core;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.CRC32;
import java.util.zip.InflaterInputStream;

import static java.nio.charset.StandardCharsets.*;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.Budget.Profile;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.JobState.*;
import static org.agentmailbox.app.core.Mailbox.Key.of;
import static org.agentmailbox.app.core.Remote.*;
import static org.agentmailbox.app.core.Remote.Operation.*;

public final class TransportTest {
    static byte[] dummy(int marker) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes,(byte) marker);
        return bytes;
    }
    static final byte[] A = dummy(1), BOB = dummy(2);
    static final Envelope E;
    static {
        try { E = Envelope.parse(sample("valid")); }
        catch (IOException exc) { throw new ExceptionInInitializerError(exc); }
    }
    static TestDirectory directory() {
        TestDirectory auth = new TestDirectory();
        auth.bind(DEMO,A);
        auth.bind(OTHER,BOB);
        return auth;
    }
    static Request submit(Envelope e) { return new Request(SUBMIT,JSON,e.bytes()); }
    static Request request(Operation op, String id, String extra) {
        return new Request(op,JSON,("{\"job_id\":\"" + id + "\"" + extra + "}").getBytes(UTF_8));
    }
    static final Request POST = submit(E), GET = request(STATUS,E.id,""), IMAGE = request(PREVIEW,E.id,"");
    static Request pinned(Raster r) {
        return request(PREVIEW,E.id,",\"snapshot_hash\":\"" + r.snapshotHash() + "\"");
    }
    static void errorIs(Response response, String code) {
        eq(response.error(),code);
        eq(response.mime(),JSON);
        eq(new String(response.body(),UTF_8),"{\"error\":\"" + code + "\"}");
        eq(response.length() <= MAX_JSON,true);
    }
    static void state(Response response, JobState state) {
        eq(response.error(),null);
        eq(response.mime(),JSON);
        eq(new String(response.body(),UTF_8),"{\"job_id\":\"" + E.id + "\",\"state\":\"" + state + "\"}");
        eq(response.length() <= MAX_JSON,true);
    }
    static void bytes(byte[] a, byte[] b) { eq(Arrays.equals(a,b),true); }

    static void access() throws Exception {
        test("missing, wrong, rotated, reused and independently revoked credentials", () -> {
            var q = queue();
            var auth = directory();
            var api = new Remote(q,auth);
            for (var op : List.of(POST,GET,IMAGE)) {
                errorIs(api.handle(null,op),"UNAUTHENTICATED");
                errorIs(api.handle(dummy(3),op),"UNAUTHENTICATED");
                errorIs(api.handle(new byte[MAX_CREDENTIAL+1],op),"UNAUTHENTICATED");
            }
            expect("CREDENTIAL_IN_USE",() -> auth.bind(OTHER,A));
            auth.bind(DEMO,dummy(4));
            errorIs(api.handle(A,POST),"UNAUTHENTICATED");
            state(api.handle(dummy(4),POST),RECEIVED);
            auth.revoke(DEMO);
            errorIs(api.handle(dummy(4),GET),"UNAUTHENTICATED");
            var m = editable(note());
            m.put("agent_id","other");
            eq(api.handle(BOB,submit(seal(m))).error(),null);
        });
        test("identity spoofing, extra fields, cross-account and revoked capabilities", () -> {
            var q = queue();
            var api = new Remote(q,directory());
            errorIs(api.handle(BOB,POST),"FORBIDDEN");
            eq(q.jobs().size(),0);
            ready(q,E,false);
            for (Request r : List.of(GET,IMAGE)) errorIs(api.handle(BOB,r),"FORBIDDEN");
            errorIs(api.handle(BOB,request(STATUS,E.id,",\"agent_id\":\"demo\"")),"INVALID_FORMAT");
            q.authorize(ADMIN,DEMO,new Grant(Set.of(Right.QUERY_OWN),1,B.hard()));
            state(api.handle(A,GET),WAITING_FOR_PRINTER);
            errorIs(api.handle(A,IMAGE),"FORBIDDEN");
            q.authorize(ADMIN,DEMO,new Grant(Set.of(Right.PREVIEW),1,B.hard()));
            eq(api.handle(A,IMAGE).mime(),PNG);
            errorIs(api.handle(A,GET),"FORBIDDEN");
            q.revoke(ADMIN,DEMO);
            for (var r : List.of(POST,GET,IMAGE)) errorIs(api.handle(A,r),"FORBIDDEN");
        });
        test("public errors are exact constants even for hostile provider exceptions", () -> {
            var q = queue();
            String sensitive = "/private/store/secret\\nCafé\\njava.lang.Exception dummy-credential";
            var api = new Remote(q, secret -> { throw new IllegalStateException(sensitive); });
            errorIs(api.handle(A,POST),"UNAUTHENTICATED");
            var faulty = new Mailbox(new Store.Memory(),CLOCK,B,id -> {
                throw new IllegalStateException(sensitive);
            });
            faulty.tunnel(TunnelState.ONLINE);
            faulty.authorize(ADMIN,DEMO,ALL);
            errorIs(new Remote(faulty,directory()).handle(A,submit(make("card",List.of(image("S"))))),
                    "INTERNAL_ERROR");
            errorIs(new Remote(q,directory()).handle(A,new Request(SUBMIT,JSON,sample("bad-hash"))),"HASH_MISMATCH");
        });
        test("submit retries, valid conflicting content and tunnel independence", () -> {
            var q = queue();
            var api = new Remote(q,directory());
            state(api.handle(A,POST),RECEIVED);
            state(api.handle(A,POST),RECEIVED);
            var m = editable(E);
            m.put("border","fine");
            errorIs(api.handle(A,submit(seal(m))),"ID_CONFLICT");
            eq(q.jobs().size(),1);
            errorIs(api.handle(A,IMAGE),"PREVIEW_NOT_READY");
            q.review(of(E));
            errorIs(api.handle(A,IMAGE),"PREVIEW_NOT_READY");
            q.printer(P);
            q.approve(of(E),R,true);
            q.tunnel(TunnelState.OFFLINE);
            for (Request op : List.of(POST,GET,IMAGE)) errorIs(api.handle(A,op),"TUNNEL_OFFLINE");
            eq(q.printer(),PrinterState.ONLINE);
            q.tunnel(TunnelState.ONLINE);
            state(api.handle(A,POST),READY_TO_PRINT);
            eq(q.resumeOne().isPresent(),false);
        });
        test("no success before commit, ambiguous completion deduplicates on retry", () -> {
            for (boolean before : List.of(false,true)) {
                var raw = new Store.Memory();
                var fault = new InterruptingStore(raw);
                fault.before = before;
                fault.after = !before;
                try (var q = open(fault)) {
                    errorIs(new Remote(q,directory()).handle(A,POST),"UNAVAILABLE");
                }
                try (var q = open(raw)) {
                    eq(q.jobs().size(),before ? 0 : 1);
                    state(new Remote(q,directory()).handle(A,POST),RECEIVED);
                    eq(q.jobs().size(),1);
                }
            }
        });
    }

    static void checkPng(Response response, Raster snapshot) throws Exception {
        eq(response.mime(),PNG);
        eq(response.error(),null);
        eq(response.length(),response.body().length);
        eq(response.length() <= PREVIEW.responseLimit,true);
        var in = new DataInputStream(new ByteArrayInputStream(response.body()));
        eq(in.readLong(),0x89504e470d0a1a0aL);
        var meta = new HashMap<String,String>();
        var data = new ByteArrayOutputStream();
        boolean header = false, physical = false, end = false;
        while (in.available() > 0) {
            int n = in.readInt();
            byte[] type = in.readNBytes(4), body = in.readNBytes(n);
            CRC32 crc = new CRC32();
            crc.update(type);
            crc.update(body);
            eq(in.readInt(),(int)crc.getValue());
            var buf = ByteBuffer.wrap(body);
            switch (new String(type,US_ASCII)) {
                case "IHDR" -> {
                    eq(buf.getInt(),snapshot.width());
                    eq(buf.getInt(),snapshot.rows());
                    bytes(Arrays.copyOfRange(body,8,n),new byte[]{1,0,0,0,0});
                    header = true;
                }
                case "pHYs" -> {
                    eq(buf.getInt(),(int)Math.round(snapshot.dpi()/0.0254));
                    eq(buf.getInt(),(int)Math.round(snapshot.dpi()/0.0254));
                    eq(buf.get(),(byte)1);
                    physical = true;
                }
                case "tEXt" -> {
                    String s = new String(body,US_ASCII);
                    int i = s.indexOf(0);
                    meta.put(s.substring(0,i),s.substring(i+1));
                }
                case "IDAT" -> data.write(body);
                case "IEND" -> { eq(in.available(),0); end = true; }
                default -> throw new AssertionError();
            }
        }
        eq(header && physical && end,true);
        eq(meta,Map.of("job_id",E.id,"content_hash",E.hash,"snapshot_hash",snapshot.snapshotHash(),
                "dpi",""+snapshot.dpi(),"profile_revision",snapshot.profile().revision()));
        byte[] pixels = snapshot.packed();
        try (var z = new InflaterInputStream(new ByteArrayInputStream(data.toByteArray()))) {
            int stride = snapshot.width()/8;
            for (int y=0; y<snapshot.rows(); y++) {
                eq(z.read(),0);
                byte[] line = z.readNBytes(stride);
                for (int x=0;x<stride;x++) if ((byte)~line[x] != pixels[y*stride+x])
                    throw new AssertionError("pixel mismatch");
            }
            eq(z.read(),-1);
        }
    }


    static void rasterTests() throws Exception {
        test("packed raster bounds, defensive copies, metadata and independently computed digest", () -> {
            byte[] original = R.packed();
            Raster copy = new Raster(P,200,original);
            original[0] = 0;
            copy.packed()[0] = 1;
            eq(copy,R);
            eq(R.snapshotHash(),"a09e1d6d55c5a26f69576ee288b04848e7366fb4b27fc6930635b6bc05479688");
            expect("INVALID_GEOMETRY",() -> new Raster(new Profile(15,203,"a"),1,new byte[2]));
            expect("INVALID_GEOMETRY",() -> new Raster(new Profile(4104,203,"a"),1,new byte[513]));
            expect("INVALID_GEOMETRY",() -> new Raster(P,Integer.MAX_VALUE,new byte[0]));
            expect("INVALID_GEOMETRY",() -> new Raster(P,0,new byte[0]));
            expect("INVALID_GEOMETRY",() -> new Raster(new Profile(4096,203,"a"),4097,new byte[0]));
            expect("INVALID_GEOMETRY",() -> new Raster(new Profile(8,1201,"a"),1,new byte[1]));
            expect("INVALID_RASTER",() -> new Raster(P,200,new byte[1]));
            expect("SNAPSHOT_MISMATCH",() -> Raster.verify(R.ref(),original));
            for (Profile p : List.of(new Profile(384,204,"c2-a"), new Profile(384,203,"c2-b"),
                    new Profile(192,203,"c2-a"))) {
                eq(new Raster(p,p.widthDots()==192?400:200,R.packed()).snapshotHash().equals(R.snapshotHash()),false);
            }
        });
        test("deterministic preview, Dispatch bytes, metadata, black/white bit order", () -> {
            var q = queue();
            var api = new Remote(q,directory());
            ready(q,E,false);
            var preview = api.handle(A,IMAGE);
            checkPng(preview,R);
            preview.body()[0] = 0;
            q.printer(P);
            bytes(preview.body(),api.handle(A,pinned(R)).body());
            var dispatch = q.start(of(E),R.ref());
            eq(dispatch.key(),of(E));
            eq(dispatch.snapshot().snapshotHash(),R.snapshotHash());
            bytes(dispatch.snapshot().packed(),R.packed());
            checkPng(preview,dispatch.snapshot());
            errorIs(api.handle(A,IMAGE),"PREVIEW_STALE");
        });
        test("superseded render, stale pin, new profile and cancelled task", () -> {
            var q = queue();
            var api = new Remote(q,directory());
            ready(q,E,true);
            q.invalidate(of(E));
            errorIs(api.handle(A,IMAGE),"PREVIEW_STALE");
            Raster second = raster(P,200,0xbb);
            q.approve(of(E),second,false);
            errorIs(api.handle(A,pinned(R)),"PREVIEW_STALE");
            checkPng(api.handle(A,pinned(second)),second);
            var newProfile = new Profile(P.widthDots(),P.dpi(),"new");
            q.printer(newProfile);
            errorIs(api.handle(A,IMAGE),"PREVIEW_STALE");
            eq(q.local(of(E)).state(),AWAITING_CONFIRMATION);
            eq(q.local(of(E)).auto(),false);
            q.approve(of(E),raster(newProfile,200,0xbb),false);
            q.cancel(of(E));
            errorIs(api.handle(A,IMAGE),"PREVIEW_STALE");
        });
        test("strict media, exact request limits and bounded PNG including largest packed raster", () -> {
            var q = queue();
            var auth = directory();
            var api = new Remote(q,auth);
            for (var op : Operation.values()) {
                errorIs(api.handle(A,new Request(op,"text/plain",new byte[1])),"UNSUPPORTED_MEDIA_TYPE");
                errorIs(api.handle(A,new Request(op,JSON,new byte[op.requestLimit+1])),"REQUEST_LIMIT");
                errorIs(api.handle(A,new Request(op,JSON,null)),"INVALID_REQUEST");
                if (op == PROFILE) {
                    byte[] padded = ("{}" + " ".repeat(op.requestLimit-2)).getBytes(UTF_8);
                    eq(api.handle(A,new Request(op,JSON,padded)).error(),null);
                    continue;
                }
                byte[] payload = op==SUBMIT ? E.bytes() : ("{\"job_id\":\""+E.id+"\"}").getBytes(UTF_8);
                byte[] padded = Arrays.copyOf(payload,op.requestLimit);
                Arrays.fill(padded,payload.length,padded.length,(byte)32);
                Request req = new Request(op,JSON,padded);
                padded[0] = 0;
                if (op == PREVIEW) errorIs(api.handle(A,req),"PREVIEW_NOT_READY");
                else state(api.handle(A,req),RECEIVED);
            }
            var p = new Profile(4096,1200,"x".repeat(64));
            byte[] packed = new byte[Raster.MAX_BYTES];
            new Random(99).nextBytes(packed);
            var max = new Raster(p,4096,packed);
            q.review(of(E));
            q.approve(of(E),max,false);
            var png = api.handle(A,IMAGE);
            checkPng(png,max);
            errorIs(new Remote(q,auth,MAX_JSON).handle(A,IMAGE),"RESPONSE_LIMIT");
            errorIs(new Remote(q,auth,png.length()-1).handle(A,IMAGE),"RESPONSE_LIMIT");
            eq(new Remote(q,auth,png.length()).handle(A,IMAGE).length(),png.length());
        });
    }

    interface DiskCase { void run(Path dir) throws Exception; }
    static void diskCase(DiskCase action) throws Exception {
        Path dir = Files.createTempDirectory("mailbox-preview");
        try { action.run(dir); }
        finally {
            try (var entries = Files.newDirectoryStream(dir)) { for (Path p : entries) Files.delete(p); }
            Files.delete(dir);
        }
    }

    static void recovery() throws Exception {
        test("restart restores exact PNG, ignores orphan temp and stores only one packed original", () ->
            diskCase(dir -> {
                byte[] expected;
                try (var q = open(new FileStore(dir))) {
                    q.printer(P);
                    ready(q,E,true);
                    ready(q,note(),false);
                    expected = new Remote(q,directory()).handle(A,IMAGE).body();
                    Files.write(dir.resolve(R.snapshotHash()+".raster.tmp"),new byte[1]);
                    try (var files = Files.list(dir)) {
                        eq(files.filter(p -> p.toString().endsWith(".raster")).count(),1L);
                    }
                    eq(Files.size(dir.resolve(E.id+".job")) < R.packed().length,true);
                }
                try (var q = open(new FileStore(dir))) {
                    bytes(new Remote(q,directory()).handle(A,IMAGE).body(),expected);
                    q.printer(P);
                    bytes(q.resumeOne().orElseThrow().snapshot().packed(),R.packed());
                }
            }));
        test("missing, truncated, oversized and same-length corrupt snapshots invalidate on restart", () -> {
            for (String mode : List.of("missing","short","long","corrupt")) diskCase(dir -> {
                try (var q = open(new FileStore(dir))) { ready(q,E,true); }
                Path path = dir.resolve(R.snapshotHash()+".raster");
                switch (mode) {
                    case "missing" -> Files.delete(path);
                    case "short" -> Files.write(path,new byte[]{1});
                    case "long" -> Files.write(path,new byte[Raster.MAX_BYTES+1]);
                    case "corrupt" -> Files.write(path,new byte[R.packed().length]);
                }
                try (var q = open(new FileStore(dir))) {
                    eq(q.local(of(E)).state(),AWAITING_CONFIRMATION);
                    eq(q.local(of(E)).approved(),null);
                    eq(q.local(of(E)).auto(),false);
                    q.printer(P);
                    eq(q.resumeOne().isPresent(),false);
                    errorIs(new Remote(q,directory()).handle(A,IMAGE),"PREVIEW_STALE");
                    expect("NOT_READY",() -> q.start(of(E),R));
                    q.approve(of(E),R,false);
                    checkPng(new Remote(q,directory()).handle(A,IMAGE),R);
                }
            });
        });
        test("live loss blocks preview, explicit dispatch and auto resume even with old bytes", () -> {
            for (String mode : List.of("preview","dispatch","resume","status")) diskCase(dir -> {
                try (var q = open(new FileStore(dir))) {
                    ready(q,E,true);
                    q.printer(P);
                    var api = new Remote(q,directory());
                    Files.delete(dir.resolve(R.snapshotHash()+".raster"));
                    switch (mode) {
                        case "preview" -> errorIs(api.handle(A,IMAGE),"PREVIEW_STALE");
                        case "dispatch" -> expect("SNAPSHOT_CHANGED",() -> q.start(of(E),R));
                        case "resume" -> expect("SNAPSHOT_CHANGED",q::resumeOne);
                        case "status" -> state(api.handle(A,GET),AWAITING_CONFIRMATION);
                    }
                    eq(q.local(of(E)).state(),AWAITING_CONFIRMATION);
                    eq(q.local(of(E)).approved(),null);
                }
            });
        });
        test("shared damage invalidates siblings before a repair can revive them", () -> diskCase(dir -> {
            try (var q = open(new FileStore(dir))) {
                var sibling = note();
                ready(q,E,true);
                ready(q,sibling,true);
                Files.delete(dir.resolve(R.snapshotHash()+".raster"));
                q.printer(P);
                for (var e : List.of(E,sibling)) eq(q.local(of(e)).state(),AWAITING_CONFIRMATION);
                q.approve(of(E),R,false);
                eq(q.local(of(sibling)).state(),AWAITING_CONFIRMATION);
                eq(q.resumeOne().isPresent(),false);
                expect("NOT_READY",() -> q.start(of(sibling),R));
            }
        }));
        test("credential or approval revoked while encoding cannot release PNG", () -> {
            for (boolean authLoss : List.of(true,false)) {
                var q = queue();
                ready(q,E,false);
                var calls = new java.util.concurrent.atomic.AtomicInteger();
                var api = new Remote(q,credential -> {
                    if (calls.incrementAndGet() == 2) {
                        if (authLoss) return null;
                        try { q.invalidate(of(E)); }
                        catch (IOException e) { throw new AssertionError(e); }
                    }
                    return TestDirectory.testPrincipal(DEMO);
                });
                errorIs(api.handle(A,IMAGE),authLoss ? "UNAUTHENTICATED" : "PREVIEW_STALE");
            }
        });
        test("orphan original after failed approval cannot authorize a print", () -> diskCase(dir -> {
            var fault = new InterruptingStore(new FileStore(dir));
            try (var q = open(fault)) {
                q.deliver(DEMO,E.bytes());
                q.review(of(E));
                fault.before = true;
                expect("INTERRUPTED",() -> q.approve(of(E),R,true));
            }
            try (var q = open(new FileStore(dir))) {
                eq(q.local(of(E)).state(),AWAITING_CONFIRMATION);
                errorIs(new Remote(q,directory()).handle(A,IMAGE),"PREVIEW_NOT_READY");
                q.printer(P);
                eq(q.resumeOne().isPresent(),false);
            }
        }));
        test("concurrent authenticated retries, status and preview share one approval", () -> {
            var q = queue();
            ready(q,E,true);
            var api = new Remote(q,directory());
            var pool = Executors.newFixedThreadPool(8);
            try {
                List<Callable<Void>> tasks = new ArrayList<>();
                for (int i=0; i<24; i++) {
                    tasks.add(() -> { state(api.handle(A,POST),WAITING_FOR_PRINTER); return null; });
                    tasks.add(() -> { state(api.handle(A,GET),WAITING_FOR_PRINTER); return null; });
                    tasks.add(() -> { checkPng(api.handle(A,IMAGE),R); return null; });
                }
                for (var task : pool.invokeAll(tasks)) task.get();
                eq(q.jobs().size(),1);
                eq(q.local(of(E)).history().size(),3);
            } finally { pool.shutdownNow(); }
        });
    }

    public static void main(String[] args) throws Exception {
        access();
        rasterTests();
        recovery();
        System.out.println("PASS " + count + " transport groups");
        if (args.length == 1) {
            try (var q = queue()) {
                ready(q,E,false);
                Files.write(Path.of(args[0]),new Remote(q,directory()).handle(A,IMAGE).body(),
                        StandardOpenOption.CREATE_NEW);
            }
        }
    }
}
