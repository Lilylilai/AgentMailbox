package org.agentmailbox.app.core;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

import static org.agentmailbox.app.core.Access.*;
import static org.agentmailbox.app.core.Json.*;
import static org.agentmailbox.app.core.LocalAdmin.*;
import static java.nio.charset.StandardCharsets.*;

/** Private v1 codec. A new candidate is persisted before replacing the live directory. */
final class CredentialDirectory {
    static final int MAX_BYTES = 1024 * 1024;
    private static final String PREFIX = "mailbox:bearer:v1:sha256:";
    final Map<String, Account> accounts = new TreeMap<>();
    final Map<String, Entry> entries = new TreeMap<>();
    final Set<String> retired = new TreeSet<>();
    final Map<String,Integer> epochs = new TreeMap<>();
    boolean sweep;

    record Entry(Credential info, String fingerprint) {
        Entry {
            check(fingerprint.matches(PREFIX + "[a-f0-9]{64}"));
        }
        @Override public String toString() { return "CredentialEntry[redacted]"; }
    }

    CredentialDirectory copy() {
        CredentialDirectory next = new CredentialDirectory();
        next.accounts.putAll(accounts);
        next.entries.putAll(entries);
        next.retired.addAll(retired);
        next.epochs.putAll(epochs);
        next.sweep = sweep;
        return next;
    }

    static String fingerprint(byte[] token) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(PREFIX.getBytes(US_ASCII));
            md.update((byte) 0);
            StringBuilder result = new StringBuilder(PREFIX);
            for (byte b : md.digest(token)) result.append(Integer.toHexString(256 + (b & 255)).substring(1));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    Entry match(byte[] token) {
        if (token == null || token.length != 43) return null;
        byte[] fp = fingerprint(token).getBytes(US_ASCII);
        for (Entry entry : entries.values())
            if (MessageDigest.isEqual(fp, entry.fingerprint.getBytes(US_ASCII))) return entry;
        return null;
    }

    private static List<String> rights(Set<Right> set) {
        List<String> names = new ArrayList<>();
        for (Right r : set) names.add(r.name());
        Collections.sort(names);
        return names;
    }

    private static Set<Right> parseRights(Object raw) {
        EnumSet<Right> rights = EnumSet.noneOf(Right.class);
        for (Object name : array(raw)) check(rights.add(Right.valueOf(str(name))));
        return rights;
    }

    private static Instant time(Object value) {
        String s = str(value);
        return s.isEmpty() ? null : Instant.parse(s);
    }

    private static boolean flag(Object value) {
        int n = number(value);
        check(n == 0 || n == 1);
        return n == 1;
    }

    byte[] encodeFile() {
        // Bound item counts independently of file size. Even fully timestamped entries fit.
        if (accounts.size() > 128 || entries.size() > 1024) throw new IllegalStateException("ACCOUNT_LIMIT");
        Map<String,Object> root = new TreeMap<>();
        root.put("version", 1);
        if (!retired.isEmpty()) root.put("retired",new ArrayList<>(retired));
        if (!epochs.isEmpty()) root.put("epochs",epochs);
        root.put("sweep", sweep ? 1 : 0);
        List<Object> agents = new ArrayList<>(), keys = new ArrayList<>();
        for (Account a : accounts.values()) {
            Map<String,Object> item = new TreeMap<>();
            item.put("agent_id", a.agent().id());
            item.put("display_name", a.displayName());
            item.put("enabled", a.enabled() ? 1 : 0);
            item.put("rights", rights(a.grant().rights()));
            item.put("max_pending", a.grant().maxPending());
            Budget.Limits b = a.grant().budget();
            item.put("limits", Arrays.asList(b.chars(), b.lines(), b.images(), b.mm()));
            agents.add(item);
        }
        for (Entry entry : entries.values()) {
            Credential c = entry.info;
            Map<String,Object> item = new TreeMap<>();
            item.put("credential_id", c.id());
            item.put("agent_id", c.agent().id());
            item.put("scope", rights(c.scope()));
            // Preserve the exact v1 bytes of legacy local records.
            if (c.publicBearer()) item.put("audience", "named_mcp");
            item.put("created_at", c.createdAt().toString());
            item.put("expires_at", Objects.toString(c.expiresAt(),"until_revoked"));
            item.put("last_used", Objects.toString(c.lastUsed(), ""));
            item.put("revoked_at", Objects.toString(c.revokedAt(), ""));
            item.put("fingerprint", entry.fingerprint);
            keys.add(item);
        }
        root.put("accounts", agents);
        root.put("credentials", keys);
        root.put("checksum", digest(encode(root)));
        byte[] result = encode(root).getBytes(UTF_8);
        if (result.length > MAX_BYTES) throw new IllegalStateException("ACCOUNT_LIMIT");
        return result;
    }

    static CredentialDirectory restore(byte[] raw) {
        check(raw.length <= MAX_BYTES);
        Map<String,Object> root = read(raw);
        String sum = str(root.remove("checksum"));
        check(number(root.get("version")) == 1 && digest(encode(root)).equals(sum));
        CredentialDirectory result = new CredentialDirectory();
        result.sweep = flag(root.get("sweep"));
        if(root.containsKey("retired")) for(Object key:array(root.get("retired")))
            check(result.retired.add(new Agent(str(key)).id()));
        if(root.containsKey("epochs")) object(root.get("epochs")).forEach((k,v)->result.epochs.put(k,number(v)));
        for (Object obj : array(root.get("accounts"))) {
            Map<String,Object> m = object(obj);
            Agent agent = new Agent(str(m.get("agent_id")));
            List<?> l = array(m.get("limits"));
            check(l.size() == 4);
            Budget.Limits budget = new Budget.Limits(number(l.get(0)), number(l.get(1)), number(l.get(2)), number(l.get(3)));
            Grant g = new Grant(parseRights(m.get("rights")), number(m.get("max_pending")), budget);
            Account a = new Account(agent, str(m.get("display_name")), flag(m.get("enabled")), g);
            check(!result.retired.contains(agent.id()) && result.accounts.put(agent.id(), a) == null);
        }
        Set<String> fingerprints = new HashSet<>();
        for (Object obj : array(root.get("credentials"))) {
            Map<String,Object> m = object(obj);
            Agent agent = new Agent(str(m.get("agent_id")));
            check(result.accounts.containsKey(agent.id()));
            Credential info = new Credential(str(m.get("credential_id")), agent, parseRights(m.get("scope")),
                    time(m.get("created_at")), "until_revoked".equals(m.get("expires_at")) ? null : Objects.requireNonNull(time(m.get("expires_at"))), time(m.get("last_used")), time(m.get("revoked_at")),
                    "named_mcp".equals(m.get("audience")));
            Entry entry = new Entry(info, str(m.get("fingerprint")));
            check(fingerprints.add(entry.fingerprint));
            check(result.entries.put(info.id(),entry) == null);
        }
        // Strict canonical round-trip rejects unknown fields, noncanonical and partial records.
        check(Arrays.equals(raw,result.encodeFile()));
        return result;
    }
}
