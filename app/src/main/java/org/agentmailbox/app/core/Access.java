package org.agentmailbox.app.core;

import java.util.*;
import static org.agentmailbox.app.core.Budget.Limits;

/** Local policy input. Only the trusted host can construct an authenticated session. */
public final class Access {
    private Access() {}
    public enum Administrator { LOCAL }
    public enum Right { SUBMIT, QUERY_OWN, PREVIEW, PROFILE, LOCAL_STICKERS, AUTO_PRINT }
    public enum TunnelState { OFFLINE, ONLINE }
    public enum PrinterState { OFFLINE, ONLINE }

    public record Agent(String id) {
        public Agent {
            if (!id.matches(Envelope.TOKEN)) throw new IllegalArgumentException("INVALID_AGENT");
        }
    }
    public record Grant(Set<Right> rights, int maxPending, Limits budget) {
        public Grant {
            rights = Collections.unmodifiableSet(new HashSet<>(rights));
            if (rights.contains(null) || maxPending < 0) throw new IllegalArgumentException();
            Objects.requireNonNull(budget);
        }
        void require(Right right) {
            if (!rights.contains(right)) throw new SecurityException("DENIED");
        }
    }
    /** Trusted request identity. Never parsed from a remote body. */
    public record Principal(Agent agent, String credentialId, Set<Right> scope,
                            java.time.Instant expiresAt, boolean revoked) {
        public Principal {
            Objects.requireNonNull(agent);
            Objects.requireNonNull(credentialId);
            Objects.requireNonNull(expiresAt);
            scope = Collections.unmodifiableSet(new HashSet<>(scope));
        }
        boolean active(java.time.Instant now) { return !revoked && now.isBefore(expiresAt); }
        void require(Right right) {
            if (!scope.contains(right)) throw new SecurityException("DENIED");
        }
    }
    public interface Assets { boolean exists(String id); }
}
