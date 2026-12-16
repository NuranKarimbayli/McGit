package dev.mcgit.core;

import java.util.List;

/**
 * Result of {@code /mcgit network}: whether coordination is enabled, whether
 * the shared database answered, and the registered nodes.
 *
 * @param enabled            {@code network.enabled} was true and a service runs
 * @param reachable          the database query succeeded
 * @param error              sanitized failure detail when unreachable
 * @param staleAfterSeconds  configured offline threshold (for status display)
 * @param localNode          this server's registry name (for the local tag)
 * @param nodes              registered nodes, name-ordered
 */
public record NetworkReport(boolean enabled, boolean reachable, String error,
                            long staleAfterSeconds, String localNode,
                            List<NetworkNode> nodes) {

    public static NetworkReport disabled() {
        return new NetworkReport(false, false, null, 0, null, List.of());
    }

    public static NetworkReport unreachable(String error, long staleAfterSeconds,
                                            String localNode) {
        return new NetworkReport(true, false, error, staleAfterSeconds,
                localNode, List.of());
    }

    public static NetworkReport of(long staleAfterSeconds, String localNode,
                                   List<NetworkNode> nodes) {
        return new NetworkReport(true, true, null, staleAfterSeconds,
                localNode, nodes == null ? List.of() : nodes);
    }
}
