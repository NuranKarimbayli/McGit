package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Builds the localized {@code /mcgit network} report shared by all adapters.
 * Every line is a {@code languages/<locale>.yml} key. Phase 1 is read-only:
 * nodes, heartbeat freshness, and last reported backup outcome.
 */
public final class NetworkFormatter {

    private NetworkFormatter() {
    }

    /** Ordered localized report lines. */
    public static List<String> lines(NetworkReport report, Messages m) {
        List<String> out = new ArrayList<>();
        if (!report.enabled()) {
            out.add(m.t("network.disabled"));
            return out;
        }
        out.add(m.t("network.header"));
        if (!report.reachable()) {
            out.add(m.t("network.unreachable",
                    "error", report.error() == null ? "unknown" : report.error()));
            return out;
        }
        if (report.nodes().isEmpty()) {
            out.add(m.t("network.empty"));
            return out;
        }
        for (NetworkNode n : report.nodes()) {
            boolean local = n.node().equals(report.localNode());
            String state = n.isOnline(report.staleAfterSeconds())
                    ? m.t("network.online", "age", age(n.heartbeatAgeSeconds()))
                    : m.t("network.offline", "age", age(n.heartbeatAgeSeconds()));
            String line = m.t("network.node",
                    "name", n.node(),
                    "local", local ? m.t("network.local-tag") : "",
                    "meta", meta(n),
                    "state", state);
            out.add(line + backupSuffix(n, m));
        }
        out.add(m.t("network.footer"));
        return out;
    }

    /** Ordered localized lines for a {@code backup --node/--all} dispatch. */
    public static List<String> dispatchLines(NetworkDispatchReport report,
                                             Messages m) {
        List<String> out = new ArrayList<>();
        if (!report.enabled()) {
            out.add(m.t("network.disabled"));
            return out;
        }
        out.add(m.t("network.dispatch-header"));
        if (!report.reachable()) {
            out.add(m.t("network.unreachable",
                    "error", report.error() == null ? "unknown" : report.error()));
            return out;
        }
        if (report.entries().isEmpty()) {
            out.add(m.t("network.dispatch-empty"));
            return out;
        }
        for (NetworkDispatchReport.Entry e : report.entries()) {
            String local = e.node().equals(report.localNode())
                    ? m.t("network.local-tag") : "";
            out.add(m.t(e.ok() ? "network.dispatch-ok" : "network.dispatch-fail",
                    "name", e.node(), "local", local, "detail", e.detail()));
        }
        out.add(m.t("network.dispatch-footer"));
        return out;
    }

    /** {@code " [bukkit 1.0.0 · servers/lobby]"} — blank parts collapse cleanly. */
    private static String meta(NetworkNode n) {
        StringBuilder sb = new StringBuilder(" &8[");
        boolean first = true;
        if (n.platform() != null && !n.platform().isBlank()) {
            sb.append(n.platform());
            first = false;
        }
        if (n.version() != null && !n.version().isBlank()) {
            if (!first) {
                sb.append(' ');
            }
            sb.append(n.version());
            first = false;
        }
        if (n.branch() != null && !n.branch().isBlank()) {
            if (!first) {
                sb.append(" · ");
            }
            sb.append(n.branch());
        }
        sb.append(']');
        return sb.toString();
    }

    private static String backupSuffix(NetworkNode n, Messages m) {
        if (n.lastBackupStatus() == null) {
            return m.t("network.last-backup-none");
        }
        String status = n.lastBackupStatus().toLowerCase(Locale.ROOT);
        if (n.lastBackupAtEpoch() == null) {
            return m.t("network.last-backup", "status", status, "age", "—");
        }
        // last_backup_at is node-reported epoch seconds; compare against the
        // heartbeat row's db clock captured in the same query result set is
        // not possible here, so age is computed vs heartbeat db-now.
        long age = Math.max(0, n.dbNowEpoch() - n.lastBackupAtEpoch());
        return m.t("network.last-backup", "status", status, "age", age(age));
    }

    /** Compact relative age: {@code 5s}, {@code 3m}, {@code 2h}, {@code 1d}. */
    static String age(long seconds) {
        if (seconds < 60) {
            return seconds + "s";
        }
        if (seconds < 3600) {
            return (seconds / 60) + "m";
        }
        if (seconds < 86400) {
            return (seconds / 3600) + "h";
        }
        return (seconds / 86400) + "d";
    }
}
