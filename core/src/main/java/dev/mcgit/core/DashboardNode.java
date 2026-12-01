package dev.mcgit.core;

/**
 * One row of the {@code /mcgit dashboard} report: a configured network node
 * (or the local server) with the tip commit of its backup branch.
 *
 * @param name    display name (config or derived from the branch)
 * @param branch  the node's backup branch in the shared repo
 * @param local   true for the server running this command
 * @param tip     tip commit of the branch, or null when it has no commits yet
 */
public record DashboardNode(String name, String branch, boolean local,
                            CommitInfo tip) {

    public static DashboardNode empty(String name, String branch, boolean local) {
        return new DashboardNode(name, branch, local, null);
    }
}
