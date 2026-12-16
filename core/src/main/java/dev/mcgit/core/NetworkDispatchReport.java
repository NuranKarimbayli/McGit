package dev.mcgit.core;

import java.util.List;

/**
 * Result of a remote dispatch ({@code /mcgit backup --node/--all}): whether
 * the queue accepted work and the per-target outcome.
 *
 * @param enabled     coordination is configured on (service exists)
 * @param reachable   the database answered the enqueue
 * @param error       sanitized failure detail when unreachable
 * @param localNode   this server's registry name
 * @param entries     one row per target node, in target order
 */
public record NetworkDispatchReport(boolean enabled, boolean reachable,
                                    String error, String localNode,
                                    List<Entry> entries) {

    /** Per-node enqueue outcome. */
    public record Entry(String node, boolean ok, String detail) {
    }

    public static NetworkDispatchReport disabled() {
        return new NetworkDispatchReport(false, false, null, null, List.of());
    }

    public static NetworkDispatchReport unreachable(String error,
                                                    String localNode) {
        return new NetworkDispatchReport(true, false, error, localNode,
                List.of());
    }

    public static NetworkDispatchReport of(String localNode,
                                           List<Entry> entries) {
        return new NetworkDispatchReport(true, true, null, localNode,
                entries == null ? List.of() : entries);
    }
}
