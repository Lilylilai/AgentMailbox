package org.agentmailbox.app.core;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.Access.Right.*;
import static org.agentmailbox.app.core.Budget.*;
import static org.agentmailbox.app.core.Job.Source.*;
import static org.agentmailbox.app.core.JobState.*;
import static org.agentmailbox.app.core.JobState.Event.*;

/**
 * Single writer for a local mailbox. Bind only Remote to external clients.
 * All other calls are local. Never send any bytes until a new Dispatch has been returned.
 */
public final class Mailbox implements AutoCloseable {
    public record Key(String id, String hash) {
        public static Key of(Envelope e) { return new Key(e.id, e.hash); }
    }
    public record Dispatch(Key key, Raster snapshot) {}
    public record Preview(Key key, Raster snapshot) {}
    public record Decision(Job job, Report report) {}

    private final Store store;
    private final Album album;
    public Album album() { return Objects.requireNonNull(album); }

    public synchronized void removeImage(Access.Administrator admin, String id) throws IOException {
        open();
        if (admin != Access.Administrator.LOCAL) throw new SecurityException("DENIED");
        Album.Entry e=album().entries(jobs()).stream().filter(a->a.id().equals(id)).findFirst().orElseThrow(IllegalArgumentException::new);
        if(e.job().state()==SENDING || e.job().state().pending()) throw new IllegalStateException("ACTIVE_JOB");
        album.remove(e,jobs());
        if(store instanceof FileStore files) files.discardFrozen(e.job().id());
    }
    private final Clock clock;
    private final Budget budget;
    private final Assets assets;
    private final Map<String, Job> index = new HashMap<>();
    private final LocalAdmin admin;
    private final Set<String> blocked;
    private TunnelState tunnel = TunnelState.OFFLINE;
    private Profile connected;
    private final Set<String> resumable = new HashSet<>();
    private boolean closed;

    public Mailbox(Store store, Clock clock, Budget budget, Assets assets) throws IOException {
        this.store = store;
        this.album = store instanceof FileStore f ? new Album(f) : null;
        this.clock = clock;
        this.budget = budget;
        this.assets = assets;
        this.admin = new LocalAdmin(this, store);
        try {
            blocked = new HashSet<>(store.quarantined());
            for (String id : store.ids()) {
                if (blocked.contains(id)) continue;
                Job j;
                try { j = Job.restore(id, store.read(id)); }
                catch (IllegalArgumentException | IllegalStateException | java.time.DateTimeException bad) {
                    store.quarantine(id);
                    blocked.add(id);
                    continue;
                }
                index.put(id, j);
                if (j.state() == SENDING) save(j.step(LOST, now()));
                else if (approved(j)) {
                    if (!loadApproved(j).isPresent()) continue;
                    if (j.state() == READY_TO_PRINT) save(j.step(DISCONNECT, now()));
                }
            }
            expire();
            admin.recover();
        } catch (IOException | RuntimeException failure) {
            store.close();
            throw failure;
        }
    }

    Instant now() { return clock.instant(); }
    void open() {
        if (closed) throw new IllegalStateException("STORE_CLOSED");
    }

    private Job save(Job j) throws IOException {
        open();
        byte[] record = j.encodeRecord();
        try { store.replace(j.id(), record); }
        catch (IOException | RuntimeException failure) {
            closed = true; // The rename may already have happened. Require a fresh scan.
            throw failure;
        }
        index.put(j.id(), j);
        if (j.state() != READY_TO_PRINT) resumable.remove(j.id());
        return j;
    }

    private Job find(String id) {
        open();
        if (blocked.contains(id)) throw new IllegalStateException("ID_QUARANTINED");
        return index.get(id);
    }
    private Job require(Key key) {
        Job job = find(key.id);
        if (job == null) throw new IllegalArgumentException("UNKNOWN_JOB");
        if (!job.envelope().hash.equals(key.hash)) throw new IllegalArgumentException("ID_CONFLICT");
        return job;
    }
    public synchronized Job local(Key key) { return require(key); }
    public synchronized Set<String> quarantined() { return Collections.unmodifiableSet(blocked); }
    public synchronized List<Job> jobs() {
        open();
        List<Job> jobs = new ArrayList<>(index.values());
        jobs.sort(Comparator.comparing(Job::received).thenComparing(Job::id));
        return jobs;
    }
    public synchronized LocalAdmin admin(Administrator local) {
        Objects.requireNonNull(local);
        open();
        return admin;
    }

    synchronized Principal authenticate(byte[] bearer) throws IOException {
        return admin.authenticate(bearer);
    }

    // Compatibility for local host code. Never bind to a client.
    synchronized void authorize(Administrator local, Agent agent, Grant policy) throws IOException {
        admin(local).authorize(agent, policy);
    }
    synchronized void revoke(Administrator local, Agent agent) throws IOException {
        admin(local).setEnabled(agent, false);
    }

    void clearDisallowedAuto(Map<String, LocalAdmin.Account> accounts) throws IOException {
        for (Job j : jobs()) {
            if (!approved(j) || !j.auto()) continue;
            LocalAdmin.Account owner = accounts.get(j.owner());
            if (owner == null || !owner.allowsAuto()) {
                resumable.remove(j.id());
                save(j.step(DROP_AUTO, now()));
            }
        }
    }

    private Grant grant(Agent agent) {
        open();
        LocalAdmin.Account account = admin.enabled(agent);
        if (account == null) throw new SecurityException("DENIED");
        return account.grant();
    }

    synchronized String displayName(Agent agent) { return displayName(agent, false); }
    synchronized String displayName(Agent agent, boolean local) {
        if (!local && tunnel != TunnelState.ONLINE) throw new IllegalStateException("TUNNEL_OFFLINE");
        LocalAdmin.Account account = admin.enabled(agent);
        if (account == null) throw new SecurityException("DENIED");
        account.grant().require(Right.PROFILE);
        return account.displayName();
    }

    private Grant remote(Agent agent, Right right, boolean local) {
        if (!local && tunnel != TunnelState.ONLINE) throw new IllegalStateException("TUNNEL_OFFLINE");
        Grant g = grant(agent);
        g.require(right);
        return g;
    }
    private Job own(Agent agent, String id, Right right) {
        return own(agent,id,right,false);
    }
    private Job own(Agent agent, String id, Right right, boolean local) {
        remote(agent, right, local);
        Job job = find(id);
        if (job == null || !agent.id().equals(job.owner())) throw new SecurityException("DENIED");
        return job;
    }
    private static boolean approved(Job j) {
        return j.state() == READY_TO_PRINT || j.state() == WAITING_FOR_PRINTER;
    }

    // Always reload the original. A lost file must invalidate even a caller holding the old bytes.
    private Optional<Raster> loadApproved(Job j) throws IOException {
        if (!approved(j)) return Optional.empty();
        if (connected != null && !connected.equals(j.approved().profile())) {
            save(j.step(INVALIDATE, now()));
            return Optional.empty();
        }
        Optional<Raster> original = store.snapshot(j.approved()).filter(r -> r.ref().equals(j.approved()));
        if (!original.isPresent()) invalidateMissing(j.approved());
        return original;
    }

    // A later repair by another job must never revive an earlier authorization.
    private void invalidateMissing(Raster.Ref ref) throws IOException {
        for (Job other : new ArrayList<>(index.values()))
            if (approved(other) && ref.equals(other.approved())) save(other.step(INVALIDATE, now()));
    }

    /** Host calls this as soon as a render is superseded, before starting a replacement. */
    public synchronized Job invalidate(Key key) throws IOException {
        return save(require(key).step(INVALIDATE, now()));
    }

    synchronized JobState query(Agent agent, String id) throws IOException {
        return query(agent,id,false);
    }
    synchronized JobState query(Agent agent, String id, boolean local) throws IOException {
        Job job = expireOne(own(agent, id, QUERY_OWN, local));
        if (approved(job)) loadApproved(job);
        return index.get(id).state();
    }

    synchronized Job status(Agent agent,String id) throws IOException {
        return asOfNow(own(agent,id,QUERY_OWN,true));
    }
    private Job asOfNow(Job job) {
        Instant time=now();
        return job.state().pending() && !time.isBefore(job.envelope().expiresAt) ? job.step(EXPIRE,time) : job;
    }
    synchronized List<Job> ownJobs(Agent agent) {
        open();
        List<Job> result=new ArrayList<>();
        for(Job j:index.values()) if(agent.id().equals(j.owner())) result.add(asOfNow(j));
        return result;
    }
    synchronized Job priorLetter(Agent agent,String id) {
        Job j=find(id);
        if(j!=null && !agent.id().equals(j.owner())) throw new SecurityException();
        return j==null ? null : asOfNow(j);
    }
    synchronized Optional<Raster> preview(Agent agent, String id) throws IOException {
        return loadApproved(expireOne(own(agent, id, PREVIEW)));
    }

    synchronized Preview previewFor(Agent agent, String id, String expectedHash) throws IOException {
        Job j = expireOne(own(agent, id, PREVIEW));
        if (!approved(j)) {
            boolean stale = expectedHash != null || j.history().stream().anyMatch(c -> c.raster() != null);
            throw new IllegalStateException(stale ? "PREVIEW_STALE" : "PREVIEW_NOT_READY");
        }
        Raster r = loadApproved(j).orElseThrow(() -> new IllegalStateException("PREVIEW_STALE"));
        if (expectedHash != null && !expectedHash.equals(r.snapshotHash()))
            throw new IllegalStateException("PREVIEW_STALE");
        if (album != null) album.archive(j,r,now(),"");
        return new Preview(Key.of(j.envelope()), r);
    }

    // The local endpoint does not depend on a tunnel. Never expire, invalidate, migrate or
    // otherwise change a job during a read. A local plate needs a separate explicit grant.
    synchronized Job readablePlate(Agent viewer, String id, String hash, Remote.LocalShares shares) {
        remote(viewer, PREVIEW, true);
        Job job = find(id);
        if (job == null) throw new IllegalArgumentException("NOT_FOUND");
        Raster.Ref ref = job.approved();
        if (job.owner() == null) {
            if (ref == null || !shares.mayRead(viewer.id(), id+"_"+ref.snapshotHash()))
                throw new SecurityException("DENIED");
        } else if (!viewer.id().equals(job.owner()) ||
                (ref != null && !shares.ownerAllowed(id+"_"+ref.snapshotHash()))) throw new SecurityException("DENIED");
        if (ref == null) {
            boolean stale = hash != null || job.history().stream().anyMatch(c -> c.raster()!=null);
            throw new IllegalStateException(stale ? "PREVIEW_STALE" : "PREVIEW_NOT_READY");
        }
        if (hash != null && !ref.snapshotHash().equals(hash)) throw new IllegalStateException("PREVIEW_STALE");
        return job;
    }

    synchronized byte[] plateBytes(Job job) {
        try {
            Raster r = store.snapshot(job.approved()).orElseThrow(() -> new IOException("MISSING"));
            album().verify(job, r);
            return album.png(job.id()+"_"+r.snapshotHash());
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("PREVIEW_STALE");
        }
    }

    public synchronized TunnelState tunnel() { return tunnel; }
    public synchronized void tunnel(TunnelState state) { tunnel = Objects.requireNonNull(state); }
    public synchronized PrinterState printer() { return connected == null ? PrinterState.OFFLINE : PrinterState.ONLINE; }

    /** An edge only rechecks snapshots. It never emits a Dispatch. */
    public synchronized void printer(Profile profileOrNull) throws IOException {
        boolean reconnect = connected == null && profileOrNull != null;
        connected = profileOrNull;
        if (connected == null) resumable.clear();
        expire();
        for (Job entry : jobs()) {
            Job job = index.get(entry.id()); // A shared damaged snapshot can invalidate several entries.
            if (job.state() == SENDING && !job.approved().profile().equals(connected)) {
                save(job.step(LOST, now()));
                continue;
            }
            if (job.state() != READY_TO_PRINT && job.state() != WAITING_FOR_PRINTER) continue;
            if (connected == null) {
                if (job.state() == READY_TO_PRINT) save(job.step(DISCONNECT, now()));
            } else if (!loadApproved(job).isPresent()) continue;
            else if (job.state() == WAITING_FOR_PRINTER) {
                save(job.step(CONNECT, now()));
                if (reconnect && job.auto()) resumable.add(job.id());
            }
        }
    }

    public synchronized void expire() throws IOException {
        for (Job j : jobs()) expireOne(j);
    }
    private Job expireOne(Job j) throws IOException {
        if (j.state().pending() && !now().isBefore(j.envelope().expiresAt)) return save(j.step(EXPIRE, now()));
        return j;
    }
    private void checkAssets(Envelope e, Grant g) {
        for (Envelope.Block block : e.blocks) if (block.asset() != null) {
            if (g != null) g.require(LOCAL_STICKERS);
            if (!assets.exists(block.asset())) throw new IllegalArgumentException("ASSET_MISSING");
        }
    }
    private Grant current(Job j) {
        if (j.owner() == null) return null;
        Grant g = grant(new Agent(j.owner()));
        g.require(Right.SUBMIT);
        return g;
    }
    private Limits limits(Grant g) { return g == null ? budget.hard() : g.budget(); }

    public record Receipt(String jobId, JobState state) {}

    synchronized JobState deliver(Agent agent, byte[] wire) throws IOException {
        return submit(agent, wire).state();
    }

    synchronized Receipt submit(Agent agent, byte[] wire) throws IOException {
        return submit(agent, wire, grant(agent).rights());
    }
    synchronized Receipt submit(Agent agent, byte[] wire, Set<Right> scope) throws IOException {
        return submit(agent,wire,scope,false);
    }
    synchronized Receipt submit(Agent agent, byte[] wire, Set<Right> scope, boolean local) throws IOException {
        return submit(agent, wire, scope, local ? Submission.LOCAL : Submission.REMOTE);
    }

    enum Submission { REMOTE, LOCAL, OAUTH, PUBLIC_BEARER }
    synchronized Receipt submit(Agent agent, byte[] wire, Set<Right> scope, Submission source) throws IOException {
        return submit(agent,wire,scope,source,null);
    }
    synchronized boolean needsRender(Principal p,byte[] wire,Submission source) {
        Envelope e=Envelope.parse(wire);
        Grant policy=policy(p.agent(),e,p.scope(),source);
        return find(e.id)==null && e.expiresAt.isAfter(now()) && !budget.inspect(e,limits(policy)).over();
    }
    private Grant policy(Agent agent,Envelope e,Set<Right> scope,Submission source) {
        Grant account = remote(agent, Right.SUBMIT, source != Submission.REMOTE);
        Set<Right> allowed = new HashSet<>(account.rights());
        allowed.retainAll(scope);
        // OAuth delegates submission. Only this operation may inherit the account's
        // local asset capability. Bearer credentials retain their explicit ceiling.
        if (source == Submission.OAUTH && allowed.contains(Right.SUBMIT)
                && account.rights().contains(LOCAL_STICKERS)) allowed.add(LOCAL_STICKERS);
        Grant policy = new Grant(allowed, account.maxPending(), account.budget());
        policy.require(Right.SUBMIT);
        if (!agent.id().equals(e.claimedAgent)) throw new SecurityException("IDENTITY_MISMATCH");
        if (e.blocks.stream().anyMatch(b -> b.asset() != null)) policy.require(LOCAL_STICKERS);
        return policy;
    }
    synchronized Receipt submit(Agent agent,byte[] wire,Set<Right> scope,Submission source,Remote.Prepared prepared) throws IOException {
        Envelope e=Envelope.parse(wire);
        Grant policy=policy(agent,e,scope,source);
        return new Receipt(e.id,accept(e,TUNNEL,policy,prepared).state());
    }
    public synchronized Job paste(byte[] wire) throws IOException {
        return accept(Envelope.parse(wire), MANUAL, null);
    }
    /** Each edited revision is saved under a fresh UUID. Drafts have no dispatch path. */
    public synchronized Job draft(Envelope e) throws IOException { return accept(e, LOCAL, null); }
    public synchronized Job submitDraft(Key key) throws IOException {
        Job j = expireOne(require(key));
        checkAssets(j.envelope(), null);
        return save(classify(j.step(Event.SUBMIT, now()), null));
    }
    private Job classify(Job j, Grant g) {
        if (!now().isBefore(j.envelope().expiresAt)) return j.step(EXPIRE, now());
        if (budget.inspect(j.envelope(), limits(g)).over()) return j.step(EXCESS, now());
        return j;
    }
    private Job accept(Envelope e, Job.Source source, Grant g) throws IOException {
        return accept(e,source,g,null);
    }
    private Job accept(Envelope e,Job.Source source,Grant g,Remote.Prepared prepared) throws IOException {
        Job old = find(e.id);
        if (old != null) {
            Job same = expireOne(require(Key.of(e)));
            if (approved(same) && !loadApproved(same).isPresent()) same = index.get(e.id);
            if (same.sources().contains(source) || source == LOCAL) return same;
            if (same.sources().contains(LOCAL)) {
                if (source == MANUAL) return same;
                throw new SecurityException("PRIVATE_DRAFT");
            }
            if (g != null && e.blocks.stream().anyMatch(b -> b.asset() != null)) g.require(LOCAL_STICKERS);
            Job merged = same.merge(source, now());
            return save(merged);
        }
        if (source != LOCAL) checkAssets(e, g);
        if (g != null) {
            expire();
            long pending = index.values().stream().filter(j -> e.claimedAgent.equals(j.owner())
                    && (j.state().pending() || j.state() == SENDING)).count();
            if (pending >= g.maxPending()) throw new IllegalStateException("PENDING_LIMIT");
        }
        Job j = Job.first(e, source, now());
        if(prepared!=null) {
            ((FileStore)store).freeze(e.id,prepared.data());
            j=j.pin("PIN_"+Album.sha(prepared.data()),now());
        }
        Job saved=save(source == LOCAL ? j : classify(j, g));
        if(prepared!=null && saved.state()==RECEIVED) prepared.committed().run();
        return saved;
    }

    public synchronized Job review(Key key) throws IOException {
        Job j = expireOne(require(key));
        if (j.state() != RECEIVED && j.state() != OVER_BUDGET) throw new IllegalStateException("ILLEGAL_TRANSITION");
        Grant g = current(j);
        checkAssets(j.envelope(), g);
        if (budget.inspect(j.envelope(), limits(g)).over())
            return j.state() == OVER_BUDGET ? j : save(j.step(EXCESS, now()));
        return save(j.step(REVIEW, now()));
    }

    /** Local human approval of a specific snapshot, not an agent preview acknowledgement. */
    public synchronized Decision approve(Key key, Raster raster, boolean allowResume) throws IOException {
        return approve(key,raster,allowResume,"");
    }
    public synchronized Decision approve(Key key, Raster raster, boolean allowResume, String layout) throws IOException {
        return approveInternal(key,raster,allowResume,layout,false);
    }
    /** A fresh phone policy decision is never a permission to resume on reconnect. */
    public synchronized Decision approveDirect(Administrator actor,Key key,Raster raster,String layout) throws IOException {
        if(actor!=Administrator.LOCAL || connected==null || require(key).owner()==null)
            throw new SecurityException("DENIED");
        return approveInternal(key,raster,false,layout,true);
    }
    private Decision approveInternal(Key key,Raster raster,boolean allowResume,String layout,boolean direct) throws IOException {
        Job j = expireOne(require(key));
        if (j.state() != AWAITING_CONFIRMATION) throw new IllegalStateException("ILLEGAL_TRANSITION");
        if (connected != null && !connected.equals(raster.profile())) throw new IllegalStateException("PROFILE_CHANGED");
        Grant g = current(j);
        checkAssets(j.envelope(), g);
        if (allowResume) {
            if (g == null) throw new SecurityException("DENIED");
            g.require(AUTO_PRINT);
        }
        Report report = budget.finalCheck(j.envelope(), limits(g), raster);
        if (report.printable()) {
            if (!store.snapshot(raster.ref()).isPresent()) {
                invalidateMissing(raster.ref());
                store.putSnapshot(raster);
            }
            if (!store.snapshot(raster.ref()).filter(raster::equals).isPresent())
                throw new IOException("SNAPSHOT_WRITE");
            if (album != null) album.archive(j,raster,now(),layout);
        }
        Job result = report.printable()
                ? j.step(direct ? APPROVE_DIRECT : connected == null ? APPROVE_OFFLINE : APPROVE_ONLINE, now(), raster.ref(), allowResume)
                : j.step(EXCESS, now());
        return new Decision(save(result), report);
    }

    public synchronized Job cancel(Key key) throws IOException { return save(require(key).step(CANCEL, now())); }
    public synchronized Job failBeforeSend(Key key) throws IOException { return save(require(key).step(FAIL, now())); }

    public synchronized Dispatch start(Key key, Raster snapshot) throws IOException {
        return claim(key, snapshot.ref(), false);
    }
    public synchronized Dispatch start(Key key, Raster.Ref expected) throws IOException {
        return claim(key, expected, false);
    }
    private Dispatch claim(Key key, Raster.Ref expected, boolean auto) throws IOException {
        Job j = expireOne(require(key));
        if (j.state() != READY_TO_PRINT || connected == null) throw new IllegalStateException("NOT_READY");
        Raster raster = loadApproved(j).orElseThrow(() -> new IllegalStateException("SNAPSHOT_CHANGED"));
        if (!raster.ref().equals(expected)) {
            save(j.step(INVALIDATE, now()));
            throw new IllegalStateException("SNAPSHOT_CHANGED");
        }
        Grant g = current(j);
        if (auto) {
            if (!j.auto() || g == null) throw new SecurityException("DENIED");
            g.require(AUTO_PRINT);
        }
        checkAssets(j.envelope(), g);
        if (!budget.finalCheck(j.envelope(), limits(g), raster).printable()) {
            save(j.step(EXCESS, now()));
            throw new IllegalStateException("OVER_BUDGET");
        }
        if (index.values().stream().anyMatch(other -> other.state() == SENDING))
            throw new IllegalStateException("PRINTER_BUSY");
        if (album != null) album.archive(j,raster,now(),"");
        save(j.step(SEND, now()));
        return new Dispatch(key, raster);
    }

    /** At most one opt-in dispatch per offline -> online edge. No drain loop. */
    public synchronized Optional<Dispatch> resumeOne() throws IOException {
        if (resumable.isEmpty() || connected == null) return Optional.empty();
        Set<String> candidates = new HashSet<>(resumable);
        resumable.clear();
        expire();
        for (Job j : jobs()) {
            if (!candidates.contains(j.id()) || j.state() != READY_TO_PRINT || !j.auto() || j.owner() == null) continue;
            LocalAdmin.Account account = admin.enabled(new Agent(j.owner()));
            if (account == null || !account.allowsAuto()) continue;
            return Optional.of(claim(Key.of(j.envelope()), j.approved(), true));
        }
        return Optional.empty();
    }

    /** A late ACK cannot upgrade uncertainty or paper confirmation. */
    public synchronized Job deviceAck(Key key) throws IOException {
        Job j = require(key);
        return switch (j.state()) {
            case DEVICE_ACCEPTED, UNCERTAIN, PRINT_CONFIRMED -> j;
            default -> save(j.step(ACK, now()));
        };
    }
    public synchronized Job lost(Key key) throws IOException {
        Job j = require(key);
        return j.state() == UNCERTAIN || j.state() == PRINT_CONFIRMED ? j : save(j.step(LOST, now()));
    }
    public synchronized Job confirmPaper(Key key) throws IOException {
        return observePaper(key,"");
    }
    public synchronized Job observePaper(Key key,String note) throws IOException {
        Job j=require(key);
        return j.observation()!=null ? j : save(j.seen(note,now()));
    }
    public synchronized void close() throws IOException {
        closed = true;
        store.close();
    }
}
