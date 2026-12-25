package org.agentmailbox.app.core;

import java.io.IOException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.time.Instant;
import java.util.*;

import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.CredentialDirectory.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Local-only capability held by the phone. All state changes share the Mailbox monitor. */
public final class LocalAdmin {
    public record Account(Agent agent, String displayName, boolean enabled, Grant grant) {
        public Account {
            Objects.requireNonNull(agent);
            Objects.requireNonNull(grant);
            displayName = Normalizer.normalize(displayName, Normalizer.Form.NFC);
            if (displayName.trim().isEmpty() || Json.encode(displayName).getBytes(UTF_8).length > 130
                    || Envelope.chars(displayName) > 64 || !UTF_8.newEncoder().canEncode(displayName)
                    || displayName.codePoints().anyMatch(cp -> Character.isISOControl(cp) || cp == 0x2028 || cp == 0x2029))
                throw new IllegalArgumentException("INVALID_NAME");
        }
        boolean allowsAuto() {
            return enabled && grant.rights().contains(Right.AUTO_PRINT) && grant.rights().contains(Right.SUBMIT);
        }
    }

    /** Public to local management only. No fingerprint or bearer material here. */
    public record Credential(String id, Agent agent, Set<Right> scope, Instant createdAt,
                             Instant expiresAt, Instant lastUsed, Instant revokedAt, boolean publicBearer) {
        public Credential {
            Objects.requireNonNull(agent);
            scope = Collections.unmodifiableSet(new HashSet<>(scope));
            if (!id.matches(Envelope.ID) || scope.isEmpty() || scope.contains(null)
                    || scope.contains(Right.AUTO_PRINT) || (expiresAt!=null && !expiresAt.isAfter(createdAt))
                    || (lastUsed != null && (lastUsed.isBefore(createdAt) || (expiresAt!=null && !lastUsed.isBefore(expiresAt)))))
                throw new IllegalArgumentException("INVALID_CREDENTIAL");
        }
        Credential used(Instant at) { return new Credential(id, agent, scope, createdAt, expiresAt, at, revokedAt, publicBearer); }
        Credential revoke(Instant at) { return new Credential(id, agent, scope, createdAt, expiresAt, lastUsed, at, publicBearer); }
        Principal principal() { return new Principal(agent, id, scope, expiresAt==null ? Instant.MAX : expiresAt, revokedAt != null); }
    }

    /** Transfers ownership exactly once. Caller must erase the returned buffer after display. */
    public static final class Issued implements AutoCloseable {
        private final String id;
        private byte[] secret;
        private Issued(String id, byte[] secret) { this.id = id; this.secret = secret; }
        public String id() { return id; }
        public synchronized byte[] take() {
            if (secret == null) throw new IllegalStateException("ALREADY_CONSUMED");
            byte[] result = secret;
            secret = null;
            return result;
        }
        @Override public synchronized void close() {
            if (secret != null) Arrays.fill(secret, (byte) 0);
            secret = null;
        }
        @Override public String toString() { return "Issued[redacted]"; }
    }

    private final Mailbox host;
    private final Store store;
    private final SecureRandom random = new SecureRandom();
    private CredentialDirectory directory;
    private byte[] committed;

    LocalAdmin(Mailbox host, Store store) {
        this.host = host;
        this.store = store;
    }

    void recover() throws IOException {
        try {
            Optional<byte[]> bytes = store.accounts();
            committed = bytes.orElse(null);
            directory = bytes.isPresent() ? CredentialDirectory.restore(bytes.get()) : new CredentialDirectory();
        } catch (IOException | RuntimeException invalid) {
            // Keep the original bytes for recovery. Local history remains accessible.
            directory = null;
            return;
        }
        finishSweep();
    }

    // An external change, disappearance or failed read cannot be repaired by a last-used write.
    private boolean current() {
        if (directory == null) return false;
        try {
            if (Arrays.equals(committed, store.accounts().orElse(null))) return true;
        } catch (IOException | RuntimeException failure) {
            // Fail closed until a new owner reopens and validates the directory.
        }
        directory = null;
        return false;
    }

    public boolean locked() {
        synchronized (host) { return !current() || directory.sweep; }
    }

    private void ready() {
        host.open();
        if (locked()) throw new IllegalStateException("ADMIN_LOCKED");
    }

    private void commit(CredentialDirectory next) throws IOException {
        if (!current()) throw new IllegalStateException("ADMIN_LOCKED");
        byte[] encoded = next.encodeFile();
        try {
            store.replaceAccounts(encoded);
            committed = encoded;
            directory = next;
        } catch (IOException | RuntimeException uncertain) {
            directory = null;
            throw uncertain;
        }
    }

    private void finishSweep() throws IOException {
        // Unconditional at startup also covers legacy jobs with no persistent account.
        host.clearDisallowedAuto(directory.accounts);
        if (directory.sweep) {
            CredentialDirectory done = directory.copy();
            done.sweep = false;
            commit(done);
        }
    }

    Account enabled(Agent agent) {
        if (locked()) return null;
        Account account = directory.accounts.get(agent.id());
        return account != null && account.enabled() ? account : null;
    }

    public List<Account> accounts() {
        synchronized (host) { ready(); return new ArrayList<>(directory.accounts.values()); }
    }

    public List<Credential> credentials(Agent agent) {
        synchronized (host) {
            ready();
            List<Credential> result = new ArrayList<>();
            for (Entry e : directory.entries.values()) if (agent.equals(e.info().agent())) result.add(e.info());
            return result;
        }
    }

    public void create(Agent agent, String name, Grant grant) throws IOException {
        synchronized (host) {
            ready();
            if (directory.retired.contains(agent.id()) || directory.accounts.containsKey(agent.id())) throw new IllegalArgumentException("ACCOUNT_EXISTS");
            replace(new Account(agent, name, true, grant));
        }
    }

    public void update(Agent agent, String name, Grant grant) throws IOException {
        synchronized (host) {
            ready();
            replace(new Account(agent, name, account(agent).enabled(), grant));
        }
    }

    public void setLocalStickers(Agent agent, boolean allowed) throws IOException {
        synchronized (host) {
            ready();
            Account a = account(agent);
            Grant g = a.grant();
            Set<Right> rights = new HashSet<>(g.rights());
            if (allowed) rights.add(Right.LOCAL_STICKERS);
            else rights.remove(Right.LOCAL_STICKERS);
            replace(new Account(agent, a.displayName(), a.enabled(), new Grant(rights, g.maxPending(), g.budget())));
        }
    }

    public void setEnabled(Agent agent, boolean enabled) throws IOException {
        synchronized (host) {
            ready();
            Account a = account(agent);
            replace(new Account(agent, a.displayName(), enabled, a.grant()));
        }
    }

    public void delete(Agent agent) throws IOException {
        synchronized (host) {
            ready();
            account(agent);
            CredentialDirectory next=directory.copy();
            next.entries.values().removeIf(e -> e.info().agent().equals(agent));
            next.accounts.remove(agent.id());
            next.retired.add(agent.id());
            next.epochs.remove(agent.id());
            next.sweep=true;
            commit(next);
            finishSweep();
        }
    }

    public int sessionEpoch(Agent agent) {
        synchronized (host) {
            ready();
            return enabled(agent)==null ? -1 : directory.epochs.getOrDefault(agent.id(),0);
        }
    }

    private Account account(Agent agent) {
        Account a = directory.accounts.get(agent.id());
        if (a == null) throw new IllegalArgumentException("UNKNOWN_ACCOUNT");
        return a;
    }

    void authorize(Agent agent, Grant policy) throws IOException {
        ready();
        Account old = directory.accounts.get(agent.id());
        replace(new Account(agent, old == null ? agent.id() : old.displayName(), true, policy));
    }

    private void replace(Account a) throws IOException {
        CredentialDirectory next = directory.copy();
        if(next.retired.contains(a.agent().id())) throw new IllegalArgumentException("RETIRED");
        Account old = next.accounts.put(a.agent().id(), a);
        if (a.equals(old)) return;
        if(old!=null && (!a.enabled() || !a.grant().rights().containsAll(old.grant().rights())))
            next.epochs.merge(a.agent().id(),1,Math::addExact);
        next.sweep = !a.allowsAuto();
        commit(next);
        if (next.sweep) finishSweep();
    }

    /** Native connection dialog only. mint rechecks the live account under the journal lock. */
    public Issued issueLocal(Agent agent, boolean stickers, Instant expiresAt) throws IOException {
        Set<Right> rights = EnumSet.of(Right.PROFILE, Right.SUBMIT, Right.PREVIEW, Right.QUERY_OWN);
        if (stickers) rights.add(Right.LOCAL_STICKERS);
        return issue(agent, rights, expiresAt);
    }

    public Issued issue(Agent agent, Set<Right> scope, Instant expiresAt) throws IOException {
        synchronized (host) {
            ready();
            return mint(directory.copy(), agent, scope, expiresAt, false);
        }
    }

    /** Public MCP never infers rights from the account. No effect on the gateway switch. */
    public Issued issuePublic(Agent agent, Set<Right> scope, Instant expiresAt) throws IOException {
        synchronized (host) {
            ready();
            return mint(directory.copy(), agent, scope, expiresAt, true);
        }
    }

    public Issued rotate(Agent agent, String credentialId, Instant expiresAt) throws IOException {
        synchronized (host) {
            ready();
            Entry old = owned(agent, credentialId);
            if (old.info().revokedAt() != null) throw new IllegalArgumentException("REVOKED");
            CredentialDirectory next = directory.copy();
            next.entries.put(credentialId, new Entry(old.info().revoke(host.now()), old.fingerprint()));
            return mint(next, agent, old.info().scope(), expiresAt, old.info().publicBearer());
        }
    }

    private Issued mint(CredentialDirectory next, Agent agent, Set<Right> scope, Instant expiresAt, boolean publicBearer) throws IOException {
        Credential info = new Credential(UUID.randomUUID().toString(), agent, scope, host.now(), expiresAt, null, null, publicBearer);
        Account a = account(agent);
        if (!a.enabled() || !a.grant().rights().containsAll(info.scope())) throw new SecurityException("DENIED");
        byte[] entropy = new byte[32];
        byte[] token = null;
        try {
            random.nextBytes(entropy);
            token = Base64.getUrlEncoder().withoutPadding().encode(entropy);
            if (next.entries.containsKey(info.id()) || next.match(token) != null)
                throw new IllegalStateException("DUPLICATE_CREDENTIAL");
            next.entries.put(info.id(), new Entry(info, fingerprint(token)));
            commit(next);
            Issued result = new Issued(info.id(), token);
            token = null;
            return result;
        } finally {
            Arrays.fill(entropy, (byte) 0);
            if (token != null) Arrays.fill(token, (byte) 0);
        }
    }

    private Entry owned(Agent agent, String credentialId) {
        Entry entry = directory.entries.get(credentialId);
        if (entry == null || !agent.equals(entry.info().agent())) throw new IllegalArgumentException("UNKNOWN_CREDENTIAL");
        return entry;
    }

    public void revoke(Agent agent, String credentialId) throws IOException {
        synchronized (host) {
            ready();
            Entry entry = owned(agent, credentialId);
            if (entry.info().revokedAt() != null) return;
            CredentialDirectory next = directory.copy();
            next.entries.put(credentialId, new Entry(entry.info().revoke(host.now()), entry.fingerprint()));
            commit(next);
        }
    }

    Principal authenticate(byte[] bearer) throws IOException {
        return authenticate(bearer, false);
    }

    Principal authenticate(byte[] bearer, boolean publicBearer) throws IOException {
        ready();
        Entry entry = directory.match(bearer);
        if (entry == null || entry.info().publicBearer() != publicBearer) return null;
        Credential info = entry.info();
        Instant now = host.now();
        if (enabled(info.agent()) == null || !info.principal().active(now) || now.isBefore(info.createdAt())
                || (info.lastUsed() != null && now.isBefore(info.lastUsed()))) return null;
        if (!now.equals(info.lastUsed())) {
            CredentialDirectory next = directory.copy();
            next.entries.put(info.id(), new Entry(info.used(now), entry.fingerprint()));
            commit(next);
        }
        return info.principal();
    }
}
