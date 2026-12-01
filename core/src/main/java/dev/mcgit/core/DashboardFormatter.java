package dev.mcgit.core;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds the localized {@code /mcgit dashboard} report shared by all
 * adapters. Every line is a {@code languages/<locale>.yml} key.
 */
public final class DashboardFormatter {

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .withZone(ZoneId.systemDefault());

    private DashboardFormatter() {
    }

    /** Ordered localized report lines. */
    public static List<String> lines(List<DashboardNode> nodes, Messages m) {
        List<String> out = new ArrayList<>();
        out.add(m.t("dashboard.header"));
        if (nodes.isEmpty()) {
            out.add(m.t("dashboard.empty"));
            return out;
        }
        for (DashboardNode n : nodes) {
            String line = m.t("dashboard.node",
                    "name", n.name(),
                    "branch", n.branch(),
                    "local", n.local() ? m.t("dashboard.local-tag") : "");
            if (n.tip() == null) {
                out.add(line + m.t("dashboard.no-commits"));
            } else {
                out.add(line + m.t("dashboard.tip",
                        "id", n.tip().shortId(),
                        "time", TIME.format(Instant.ofEpochSecond(n.tip().epochSeconds())),
                        "message", n.tip().message()));
            }
        }
        out.add(m.t("dashboard.footer"));
        return out;
    }
}
