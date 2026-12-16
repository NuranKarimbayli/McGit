package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link NetworkFormatter} line building (all locales share en_us keys in tests). */
class NetworkFormatterTest {

    private static Messages messages() {
        Map<String, String> table = Map.ofEntries(
                Map.entry("network.disabled", "DISABLED"),
                Map.entry("network.header", "HEADER"),
                Map.entry("network.unreachable", "UNREACHABLE {error}"),
                Map.entry("network.empty", "EMPTY"),
                Map.entry("network.node", "NODE {name}{local}{meta} {state}"),
                Map.entry("network.local-tag", " LOCAL"),
                Map.entry("network.online", "ONLINE {age}"),
                Map.entry("network.offline", "OFFLINE {age}"),
                Map.entry("network.last-backup", " LB {status} {age}"),
                Map.entry("network.last-backup-none", " LBNONE"),
                Map.entry("network.footer", "FOOTER"),
                Map.entry("network.dispatch-header", "DHEADER"),
                Map.entry("network.dispatch-ok", "NODEOK {name}{local} {detail}"),
                Map.entry("network.dispatch-fail", "NODEFAIL {name}{local} {detail}"),
                Map.entry("network.dispatch-empty", "DEMPTY"),
                Map.entry("network.dispatch-footer", "DFOOTER")
        );
        return Messages.of(table);
    }

    private static NetworkNode node(String name, long heartbeatAge,
                                    String backupStatus, Long backupAgeVsDbNow) {
        // dbNowEpoch fixed at 1_000_000; heartbeat = dbNow - age.
        long dbNow = 1_000_000L;
        Long backupAt = backupAgeVsDbNow != null ? dbNow - backupAgeVsDbNow : null;
        return new NetworkNode(name, "bukkit", "1.0.0", "servers/" + name,
                dbNow - heartbeatAge, dbNow, backupStatus, backupAt);
    }

    @Test
    void disabledReportRendersSingleLine() {
        List<String> lines = NetworkFormatter.lines(NetworkReport.disabled(), messages());
        assertEquals(List.of("DISABLED"), lines);
    }

    @Test
    void unreachableReportShowsError() {
        List<String> lines = NetworkFormatter.lines(
                NetworkReport.unreachable("connection refused", 30, "lobby"), messages());
        assertEquals(List.of("HEADER", "UNREACHABLE connection refused"), lines);
    }

    @Test
    void emptyRegistryShowsEmptyLine() {
        List<String> lines = NetworkFormatter.lines(
                NetworkReport.of(30, "lobby", List.of()), messages());
        assertEquals(List.of("HEADER", "EMPTY"), lines);
    }

    @Test
    void onlineAndOfflineNodesRenderWithLocalTag() {
        NetworkNode local = node("lobby", 3, "SUCCESS", 60L);
        NetworkNode remote = node("survival", 120, null, null);
        List<String> lines = NetworkFormatter.lines(
                NetworkReport.of(30, "lobby", List.of(local, remote)), messages());

        assertEquals(4, lines.size()); // header + 2 nodes + footer
        assertTrue(lines.get(1).contains("NODE lobby LOCAL"), lines.get(1));
        assertTrue(lines.get(1).contains("ONLINE"), lines.get(1));
        assertTrue(lines.get(1).contains("LB success"), lines.get(1));
        assertTrue(lines.get(2).contains("NODE survival"), lines.get(2));
        assertFalse(lines.get(2).contains("LOCAL"), lines.get(2));
        assertTrue(lines.get(2).contains("OFFLINE"), lines.get(2));
        assertTrue(lines.get(2).contains("LBNONE"), lines.get(2));
        assertEquals("FOOTER", lines.get(3));
    }

    @Test
    void ageFormattingIsCompact() {
        assertEquals("5s", NetworkFormatter.age(5));
        assertEquals("59s", NetworkFormatter.age(59));
        assertEquals("2m", NetworkFormatter.age(120));
        assertEquals("3h", NetworkFormatter.age(10_800));
        assertEquals("1d", NetworkFormatter.age(90_000));
    }

    @Test
    void dispatchReportRendersPerNodeOutcomes() {
        Messages m = messages();
        NetworkDispatchReport disabled = NetworkDispatchReport.disabled();
        assertEquals(List.of("DISABLED"),
                NetworkFormatter.dispatchLines(disabled, m));

        NetworkDispatchReport report = NetworkDispatchReport.of("lobby",
                List.of(
                        new NetworkDispatchReport.Entry("lobby", true,
                                "queued #7"),
                        new NetworkDispatchReport.Entry("survival", false,
                                "queue full"),
                        new NetworkDispatchReport.Entry("ghost", false,
                                "unknown node")));
        List<String> lines = NetworkFormatter.dispatchLines(report, m);
        assertEquals(5, lines.size()); // header + 3 entries + footer
        assertTrue(lines.get(1).contains("NODEOK lobby"), lines.get(1));
        assertTrue(lines.get(2).contains("NODEFAIL survival"), lines.get(2));
        assertTrue(lines.get(3).contains("NODEFAIL ghost"), lines.get(3));
    }

    @Test
    void nodeOnlineThresholdUsesStaleSeconds() {
        NetworkNode fresh = new NetworkNode("a", null, null, null,
                100, 110, null, null);
        NetworkNode stale = new NetworkNode("b", null, null, null,
                100, 200, null, null);
        assertTrue(fresh.isOnline(30));
        assertFalse(stale.isOnline(30));
        // DB clock vs DB clock: negative age clamps to 0 -> still online.
        NetworkNode skewed = new NetworkNode("c", null, null, null,
                200, 100, null, null);
        assertTrue(skewed.isOnline(30));
    }
}
