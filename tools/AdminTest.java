package org.agentmailbox.app.core;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.CoreTest.*;
import static org.agentmailbox.app.core.JobState.*;
import static org.agentmailbox.app.core.Mailbox.Key.of;
import static org.agentmailbox.app.core.Remote.*;
import static org.agentmailbox.app.core.TransportTest.*;

/** All bearers are generated at runtime. Never print request bodies, credentials or raw storage. */
public final class AdminTest {
    static final Request ME = new Request(Operation.PROFILE,JSON,"{}".getBytes(UTF_8));
    static final Instant END = NOW.plusSeconds(3600);
    static final Set<Right> RIGHTS = Set.of(Right.PROFILE, Right.SUBMIT, Right.QUERY_OWN,
            Right.LOCAL_STICKERS, Right.PREVIEW);

    static Mailbox reopen(Store store, Instant now) throws IOException {
        var q = new Mailbox(store,Clock.fixed(now,ZoneOffset.UTC),B,"cat"::equals);
        q.tunnel(TunnelState.ONLINE);
        return q;
    }
    static Mailbox fresh(Store store) throws IOException {
        var q = reopen(store,NOW);
        q.admin(ADMIN).create(DEMO,"测试端",ALL);
        return q;
    }
    static byte[] issue(Mailbox q, Right... scope) throws IOException {
        return q.admin(ADMIN).issue(DEMO,scope.length == 0 ? RIGHTS : Set.of(scope),END).take();
    }
    static void profile(Response r, String name) {
        eq(r.error(),null);
        eq(r.mime(),JSON);
        eq(Json.read(r.body()).equals(Map.of("agent_id",DEMO.id(),"display_name",name)),true);
    }
    static boolean contains(byte[] data, byte[] secret) {
        outer: for (int i=0; i+secret.length<=data.length; i++) {
            for (int j=0; j<secret.length; j++) if (data[i+j]!=secret[j]) continue outer;
            return true;
        }
        return false;
    }
    static void lifecycle() throws Exception {
        test("one-shot issuance, private profile, no raw secret on disk, name and grant survive restart", () ->
            diskCase(dir -> {
                byte[] token;
                String id;
                var grant = new Grant(RIGHTS,3,new Budget.Limits(90,15,1,80));
                try (var q = fresh(new FileStore(dir))) {
                    var admin = q.admin(ADMIN);
                    expect("ACCOUNT_EXISTS",() -> admin.create(DEMO,"again",ALL));
                    admin.create(OTHER,"Other",ALL);
                    var issued = admin.issue(DEMO,RIGHTS,END);
                    id = issued.id();
                    token = issued.take();
                    eq(token.length,43);
                    expect("ALREADY_CONSUMED",issued::take);
                    eq(issued.toString(),"Issued[redacted]");
                    var unopened = admin.issue(DEMO,Set.of(Right.PROFILE),END);
                    unopened.close();
                    expect("ALREADY_CONSUMED",unopened::take);
                    var api = new Remote(q);
                    profile(api.handle(token,ME),"测试端");
                    errorIs(api.handle(token,request(Operation.PROFILE,"x","")),"INVALID_FORMAT");
                    admin.update(DEMO,"新名字",grant);
                    profile(api.handle(token,ME),"新名字");
                    state(api.handle(token,POST),RECEIVED);
                    for (var path : dir.toFile().listFiles())
                        eq(contains(Files.readAllBytes(path.toPath()),token),false);
                    var raw = Files.readString(dir.resolve("accounts.json"));
                    eq(raw.contains("mailbox:bearer:v1:sha256:"),true);
                }
                try (var q = reopen(new FileStore(dir),NOW.plusSeconds(2))) {
                    var admin = q.admin(ADMIN);
                    var a = admin.accounts().stream().filter(v -> v.agent().equals(DEMO)).findFirst().orElseThrow();
                    eq(a.grant(),grant);
                    eq(a.enabled(),true);
                    profile(new Remote(q).handle(token,ME),"新名字");
                    var c = admin.credentials(DEMO).stream().filter(v -> v.id().equals(id)).findFirst().orElseThrow();
                    eq(c.createdAt(),NOW);
                    eq(c.expiresAt(),END);
                    eq(c.lastUsed(),NOW.plusSeconds(2));
                    eq(c.scope(),RIGHTS);
                    eq(c.revokedAt(),null);
                    eq(contains(c.toString().getBytes(UTF_8),token),false);
                }
                try (var q = reopen(new FileStore(dir),END)) {
                    errorIs(new Remote(q).handle(token,ME),"UNAUTHENTICATED");
                    eq(q.admin(ADMIN).credentials(DEMO).stream().filter(v -> v.id().equals(id))
                            .findFirst().orElseThrow().lastUsed(),NOW.plusSeconds(2));
                }
            }));
        test("rotation, single revocation and account isolation persist", () -> {
            var store = new Store.Memory();
            byte[] old, replacement, sibling;
            String id;
            try (var q = fresh(store)) {
                var admin = q.admin(ADMIN);
                var api = new Remote(q);
                var first = admin.issue(DEMO,Set.of(Right.PROFILE),END);
                old = first.take();
                sibling = issue(q);
                eq(Arrays.equals(old,sibling),false);
                expect("UNKNOWN_CREDENTIAL",() -> admin.revoke(OTHER,first.id()));
                var next = admin.rotate(DEMO,first.id(),END);
                replacement = next.take();
                id = next.id();
                eq(Arrays.equals(old,replacement),false);
                errorIs(api.handle(old,ME),"UNAUTHENTICATED");
                errorIs(api.handle(replacement,POST),"FORBIDDEN");
                profile(api.handle(replacement,ME),"测试端");
            }
            try (var q = reopen(store,NOW)) {
                var api = new Remote(q);
                errorIs(api.handle(old,ME),"UNAUTHENTICATED");
                profile(api.handle(replacement,ME),"测试端");
                q.admin(ADMIN).revoke(DEMO,id);
                errorIs(api.handle(replacement,ME),"UNAUTHENTICATED");
                state(api.handle(sibling,POST),RECEIVED);
            }
            try (var q = reopen(store,NOW)) {
                var api = new Remote(q);
                errorIs(api.handle(replacement,ME),"UNAUTHENTICATED");
                state(api.handle(sibling,GET),RECEIVED);
            }
        });
        test("effective scopes cover stickers, profile, current account and least privilege", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = new Remote(q);
                var full = issue(q);
                var narrow = issue(q,Right.SUBMIT);
                var card = submit(make("card",List.of(image("S"))));
                errorIs(api.handle(narrow,card),"FORBIDDEN");
                eq(api.handle(full,card).error(),null);
                errorIs(api.handle(narrow,card),"FORBIDDEN");
                errorIs(api.handle(narrow,ME),"FORBIDDEN");
                state(api.handle(narrow,POST),RECEIVED);
                errorIs(api.handle(narrow,GET),"FORBIDDEN");
                q.admin(ADMIN).update(DEMO,"name",new Grant(Set.of(Right.QUERY_OWN),1,B.hard()));
                errorIs(api.handle(full,ME),"FORBIDDEN");
                errorIs(api.handle(full,POST),"FORBIDDEN");
                state(api.handle(full,GET),RECEIVED);
                expect("DENIED",() -> issue(q,Right.SUBMIT));
                errorIs(api.handle(narrow,GET),"FORBIDDEN");
            }
        });
        test("PNG final gate rechecks credential ID, scope, expiry and actual rotation", () -> {
            try (var q = fresh(new Store.Memory())) {
                var admin = q.admin(ADMIN);
                ready(q,E,false);
                for (String mode : List.of("id","scope","expiry","revoked","rotate")) {
                    var issued = admin.issue(DEMO,RIGHTS,END);
                    byte[] token = issued.take();
                    var calls = new AtomicInteger();
                    var api = new Remote(q, bytes -> {
                        if (calls.incrementAndGet() == 1) return q.authenticate(bytes);
                        if (mode.equals("rotate")) {
                            admin.rotate(DEMO,issued.id(),END).close();
                            return q.authenticate(bytes);
                        }
                        return new Principal(DEMO,mode.equals("id") ? "different" : issued.id(),
                                mode.equals("scope") ? Set.of(Right.SUBMIT) : RIGHTS,
                                mode.equals("expiry") ? NOW : END,mode.equals("revoked"));
                    });
                    errorIs(api.handle(token,IMAGE),mode.equals("scope") ? "FORBIDDEN" : "UNAUTHENTICATED");
                }
                checkPng(new Remote(q).handle(issue(q,Right.PREVIEW),IMAGE),R);
            }
        });
    }

    static void idempotency() throws Exception {
        test("same account two tokens race at cap one, scoped reads stay isolated across restart", () ->
            diskCase(dir -> {
                byte[] first, second;
                try (var q = fresh(new FileStore(dir))) {
                    var api = new Remote(q);
                    q.admin(ADMIN).update(DEMO,"name",new Grant(ALL.rights(),1,B.hard()));
                    first = issue(q,Right.SUBMIT);
                    second = issue(q,Right.SUBMIT,Right.QUERY_OWN);
                    var tasks = new ArrayList<Callable<Void>>();
                    for (int i=0;i<24;i++) {
                        tasks.add(() -> { state(api.handle(first,POST),RECEIVED); return null; });
                        tasks.add(() -> { state(api.handle(second,POST),RECEIVED); return null; });
                        tasks.add(() -> { errorIs(api.handle(first,GET),"FORBIDDEN"); return null; });
                    }
                    var pool = Executors.newFixedThreadPool(8);
                    try { for (var f : pool.invokeAll(tasks)) f.get(); }
                    finally { pool.shutdownNow(); }
                    eq(q.jobs().size(),1);
                    eq(q.local(of(E)).history().size(),1);
                    errorIs(api.handle(second,submit(note())),"PENDING_LIMIT");
                    state(api.handle(second,GET),RECEIVED);
                }
                try (var q = reopen(new FileStore(dir),NOW.plusSeconds(10))) {
                    var api = new Remote(q);
                    state(api.handle(second,POST),RECEIVED);
                    state(api.handle(first,POST),RECEIVED);
                    var changed = editable(E);
                    changed.put("border","tile");
                    errorIs(api.handle(first,submit(seal(changed))),"ID_CONFLICT");
                    eq(q.jobs().size(),1);
                    eq(q.local(of(E)).history().size(),1);
                }
            }));
        test("manual first, different token retry and mid-send crash", () -> {
            var store = new Store.Memory();
            byte[] token;
            try (var q = fresh(store)) {
                var api = new Remote(q);
                token = issue(q);
                eq(q.paste(E.bytes()).owner(),null);
                errorIs(api.handle(token,GET),"FORBIDDEN");
                state(api.handle(token,POST),RECEIVED);
                eq(q.local(of(E)).sources().size(),2);
                q.printer(P);
                q.review(of(E));
                q.approve(of(E),R,true);
                q.start(of(E),R);
                state(api.handle(issue(q),POST),SENDING);
            }
            try (var q = reopen(store,NOW)) {
                var api = new Remote(q);
                state(api.handle(token,POST),UNCERTAIN);
                q.printer(P);
                eq(q.resumeOne().isPresent(),false);
                eq(q.jobs().size(),1);
            }
        });
        test("lost acknowledgement after atomic replacement retries against the same record", () ->
            diskCase(dir -> {
                var fault = new InterruptingStore(new FileStore(dir));
                byte[] token;
                try (var q = fresh(fault)) {
                    token = issue(q);
                    fault.after = true;
                    errorIs(new Remote(q).handle(token,POST),"UNAVAILABLE");
                }
                try (var q = reopen(new FileStore(dir),NOW)) {
                    eq(q.jobs().size(),1);
                    state(new Remote(q).handle(token,POST),RECEIVED);
                    eq(q.local(of(E)).history().size(),1);
                }
            }));
    }


    static final class Failure extends InterruptingStore {
        int taskWrites, accountWrites;
        int failTask, failAccounts;
        boolean afterAccounts;

        Failure(Store actual) { super(actual); }
        @Override public void replace(String id, byte[] bytes) throws IOException {
            if (++taskWrites == failTask) throw new IOException("SWEEP_INTERRUPTED");
            super.replace(id,bytes);
        }
        @Override public void replaceAccounts(byte[] bytes) throws IOException {
            boolean fail = ++accountWrites == failAccounts;
            if (fail && !afterAccounts) throw new IOException("ADMIN_INTERRUPTED");
            super.replaceAccounts(bytes);
            if (fail) throw new IOException("ADMIN_INTERRUPTED");
        }
    }

    static void failureTests() throws Exception {
        test("disable or drop AUTO_PRINT, re-enable, reconnect and restart never revive old permits", () -> {
            for (boolean disable : List.of(true,false)) diskCase(dir -> {
                byte[] token;
                try (var q = fresh(new FileStore(dir))) {
                    var api = new Remote(q);
                    token = issue(q);
                    ready(q,E,true);
                    q.printer(P);
                    if (disable) {
                        q.revoke(ADMIN,DEMO);
                        errorIs(api.handle(token,GET),"UNAUTHENTICATED");
                    } else q.admin(ADMIN).update(DEMO,"name",new Grant(RIGHTS,4,B.hard()));
                    eq(q.local(of(E)).auto(),false);
                    eq(q.resumeOne().isPresent(),false);
                    eq(q.local(of(E)).state(),READY_TO_PRINT);
                }
                try (var q = reopen(new FileStore(dir),NOW)) {
                    if (disable) {
                        errorIs(new Remote(q).handle(token,GET),"UNAUTHENTICATED");
                        q.admin(ADMIN).setEnabled(DEMO,true);
                    } else q.admin(ADMIN).update(DEMO,"name",ALL);
                    state(new Remote(q).handle(token,GET),WAITING_FOR_PRINTER);
                    q.printer(P);
                    eq(q.resumeOne().isPresent(),false);
                    eq(q.local(of(E)).auto(),false);
                    eq(q.local(of(E)).approved(),R.ref());
                }
                try (var q = reopen(new FileStore(dir),NOW)) {
                    q.printer(P);
                    eq(q.resumeOne().isPresent(),false);
                    eq(q.local(of(E)).history().stream().filter(e -> e.action().equals("DROP_AUTO")).count(),1L);
                    q.invalidate(of(E));
                    q.approve(of(E),R,true);
                    q.printer(null);
                    q.printer(P);
                    eq(q.resumeOne().orElseThrow().key(),of(E));
                }
            });
        });
        test("partial sweep persists a barrier, rescan preserves other agents and manual history", () ->
            diskCase(dir -> {
                var fault = new Failure(new FileStore(dir));
                var second = note();
                var data = editable(note());
                data.put("agent_id",OTHER.id());
                var unrelated = seal(data);
                try (var q = fresh(fault)) {
                    q.admin(ADMIN).create(OTHER,"Other",ALL);
                    ready(q,E,true);
                    ready(q,second,true);
                    q.deliver(OTHER,unrelated.bytes());
                    q.review(of(unrelated));
                    q.approve(of(unrelated),R,true);
                    var admin = q.admin(ADMIN);
                    fault.failTask = fault.taskWrites + 2;
                    expect("SWEEP_INTERRUPTED",() -> admin.setEnabled(DEMO,false));
                    eq(admin.locked(),true);
                    expect("STORE_CLOSED",() -> admin.setEnabled(DEMO,true));
                }
                eq(Json.read(Files.readAllBytes(dir.resolve("accounts.json"))).get("sweep"),1);
                try (var q = reopen(new FileStore(dir),NOW)) {
                    eq(q.admin(ADMIN).locked(),false);
                    q.admin(ADMIN).setEnabled(DEMO,true);
                    for (var e : List.of(E,second)) {
                        eq(q.local(of(e)).auto(),false);
                        eq(q.local(of(e)).history().stream().filter(h -> h.action().equals("DROP_AUTO")).count(),1L);
                    }
                    eq(q.local(of(unrelated)).auto(),true);
                    q.printer(P);
                    eq(q.resumeOne().orElseThrow().key(),of(unrelated));
                }
                eq(Json.read(Files.readAllBytes(dir.resolve("accounts.json"))).get("sweep"),0);
            }));
        test("uncertain admin rename and failed sweep completion recover from durable policy", () -> {
            for (boolean after : List.of(true,false)) {
                var store = new Store.Memory();
                var f = new Failure(store);
                try (var q = fresh(f)) {
                    ready(q,E,true);
                    f.failAccounts = f.accountWrites + (after ? 1 : 2);
                    f.afterAccounts = after;
                    expect("ADMIN_INTERRUPTED",() -> q.admin(ADMIN).setEnabled(DEMO,false));
                    eq(q.admin(ADMIN).locked(),true);
                    expect("ADMIN_LOCKED",() -> q.admin(ADMIN).setEnabled(DEMO,true));
                    q.printer(P);
                    eq(q.resumeOne().isPresent(),false);
                }
                try (var q = reopen(store,NOW)) {
                    eq(q.admin(ADMIN).accounts().get(0).enabled(),false);
                    eq(q.local(of(E)).auto(),false);
                    q.admin(ADMIN).setEnabled(DEMO,true);
                    q.printer(P);
                    eq(q.resumeOne().isPresent(),false);
                }
            }
        });
        test("corrupt, truncated, unknown version and unknown fields lock management, preserve jobs", () -> {
            for (String mode : List.of("checksum","truncate","version","field")) diskCase(dir -> {
                byte[] token;
                Path file = dir.resolve("accounts.json");
                byte[] bad;
                try (var q = fresh(new FileStore(dir))) {
                    token = issue(q);
                    ready(q,E,true);
                    var record = Json.read(Files.readAllBytes(file));
                    record.remove("checksum");
                    if (mode.equals("version")) record.put("version",2);
                    if (mode.equals("field")) record.put("new_policy",1);
                    record.put("checksum",mode.equals("checksum") ? "0".repeat(64) : Json.digest(Json.encode(record)));
                    bad = mode.equals("truncate") ? new byte[0] : Json.encode(record).getBytes(UTF_8);
                    Files.write(file,bad);
                    errorIs(new Remote(q).handle(token,ME),"UNAUTHENTICATED");
                    eq(q.admin(ADMIN).locked(),true);
                    eq(q.local(of(E)).state(),WAITING_FOR_PRINTER);
                }
                try (var q = reopen(new FileStore(dir),NOW)) {
                    var admin = q.admin(ADMIN);
                    eq(admin.locked(),true);
                    expect("ADMIN_LOCKED",() -> admin.create(OTHER,"other",ALL));
                    errorIs(new Remote(q).handle(token,GET),"UNAUTHENTICATED");
                    eq(q.jobs().size(),1);
                    q.printer(P);
                    eq(q.resumeOne().isPresent(),false);
                    expect("DENIED",() -> q.start(of(E),R));
                    bytes(Files.readAllBytes(file),bad);
                }
            });
        });
        test("legacy queue without accounts cannot inherit old auto authority", () -> diskCase(dir -> {
            try (var q = fresh(new FileStore(dir))) { ready(q,E,true); }
            Files.delete(dir.resolve("accounts.json"));
            try (var q = reopen(new FileStore(dir),NOW)) {
                eq(q.admin(ADMIN).accounts().size(),0);
                eq(q.local(of(E)).auto(),false);
                q.admin(ADMIN).create(DEMO,"restored",ALL);
                q.printer(P);
                eq(q.resumeOne().isPresent(),false);
                state(new Remote(q).handle(issue(q),POST),READY_TO_PRINT);
            }
        }));
        test("last-used write failure prevents acceptance and rotation is one atomic operation", () -> {
            var storage = new Store.Memory();
            byte[] first, second;
            String id;
            try (var q = fresh(storage)) {
                var admin = q.admin(ADMIN);
                var issued = admin.issue(DEMO,RIGHTS,END);
                first = issued.take();
                id = issued.id();
                second = issue(q);
            }
            var fault = new Failure(storage);
            try (var q = reopen(fault,NOW)) {
                fault.failAccounts = 1;
                errorIs(new Remote(q).handle(first,POST),"UNAVAILABLE");
                eq(q.jobs().size(),0);
                eq(q.admin(ADMIN).locked(),true);
            }
            for (boolean after : List.of(false,true)) {
                var failed = new Failure(storage);
                try (var q = reopen(failed,NOW)) {
                    failed.failAccounts = 1;
                    failed.afterAccounts = after;
                    expect("ADMIN_INTERRUPTED",() -> q.admin(ADMIN).rotate(DEMO,id,END));
                    eq(q.admin(ADMIN).locked(),true);
                }
                try (var q = reopen(storage,NOW)) {
                    var api = new Remote(q);
                    if (after) errorIs(api.handle(first,ME),"UNAUTHENTICATED");
                    else profile(api.handle(first,ME),"测试端");
                    profile(api.handle(second,ME),"测试端");
                    eq(q.admin(ADMIN).credentials(DEMO).size(),after ? 3 : 2);
                }
            }
        });
        test("profile rejects forged target, account disable blocks all keys, revocation survives enable", () -> {
            try (var q = fresh(new Store.Memory())) {
                var api = new Remote(q);
                var admin = q.admin(ADMIN);
                var issued = admin.issue(DEMO,RIGHTS,END);
                var a = issued.take();
                var b = issue(q);
                var forged = new Request(Operation.PROFILE,JSON,"{\"agent_id\":\"other\"}".getBytes(UTF_8));
                errorIs(api.handle(a,forged),"INVALID_FORMAT");
                admin.setEnabled(DEMO,false);
                for (var token : List.of(a,b)) errorIs(api.handle(token,ME),"UNAUTHENTICATED");
                expect("DENIED",() -> issue(q));
                admin.revoke(DEMO,issued.id());
                admin.setEnabled(DEMO,true);
                errorIs(api.handle(a,ME),"UNAUTHENTICATED");
                profile(api.handle(b,ME),"测试端");
            }
        });
        test("bad job blocks that ID only, other history remains queryable", () -> diskCase(dir -> {
            byte[] token;
            var other = note();
            try (var q = fresh(new FileStore(dir))) {
                token = issue(q);
                var api = new Remote(q);
                state(api.handle(token,POST),RECEIVED);
                eq(api.handle(token,submit(other)).error(),null);
            }
            Files.write(dir.resolve(other.id+".job"),new byte[]{1,2,3});
            try (var q = reopen(new FileStore(dir),NOW)) {
                var api = new Remote(q);
                errorIs(api.handle(token,submit(other)),"UNAVAILABLE");
                state(api.handle(token,GET),RECEIVED);
                eq(q.quarantined(),Set.of(other.id));
                eq(q.jobs().size(),1);
            }
        }));
    }

    public static void main(String[] args) throws Exception {
        lifecycle();
        idempotency();
        failureTests();
        System.out.println("PASS " + count + " admin groups");
    }
}
