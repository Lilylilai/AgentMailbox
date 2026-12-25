package org.agentmailbox.app.core;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.agentmailbox.app.core.Access.Agent;

/** Retains the in-memory rotation fixture for regression tests only. */
final class TestDirectory implements Remote.Authenticator {
    private final Map<Agent, byte[]> fingerprints = new HashMap<>();

    public synchronized void bind(Agent agent, byte[] credential) {
        Objects.requireNonNull(agent);
        if (credential == null || credential.length < 32 || credential.length > Remote.MAX_CREDENTIAL)
            throw new IllegalArgumentException("INVALID_CREDENTIAL");
        byte[] fingerprint = digest(credential);
        for (Map.Entry<Agent, byte[]> entry : fingerprints.entrySet()) {
            if (!agent.equals(entry.getKey()) && MessageDigest.isEqual(entry.getValue(), fingerprint))
                throw new IllegalArgumentException("CREDENTIAL_IN_USE");
        }
        fingerprints.put(agent, fingerprint);
    }

    public synchronized void revoke(Agent agent) { fingerprints.remove(agent); }

    static Access.Principal testPrincipal(Agent agent) {
        return new Access.Principal(agent,agent.id(),java.util.EnumSet.allOf(Access.Right.class),
                java.time.Instant.MAX,false);
    }

    @Override public synchronized Access.Principal authenticate(byte[] credential) {
        if (credential == null || credential.length < 32 || credential.length > Remote.MAX_CREDENTIAL) return null;
        byte[] fingerprint = digest(credential);
        for (Map.Entry<Agent, byte[]> entry : fingerprints.entrySet())
            if (MessageDigest.isEqual(entry.getValue(), fingerprint)) return testPrincipal(entry.getKey());
        return null;
    }

    private static byte[] digest(byte[] credential) {
        try { return MessageDigest.getInstance("SHA-256").digest(credential); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
