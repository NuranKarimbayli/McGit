package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link CommandRouter} — grouped routing + commit message parsing. */
class CommandRouterTest {

    private static CommandRouter.Route parse(String... args) {
        return CommandRouter.parse(args);
    }

    // ---- top-level routing ----

    @Test
    void emptyArgsRouteToHelp() {
        assertEquals(CommandRouter.Action.HELP, parse().action());
        assertEquals(CommandRouter.Action.HELP, parse("help").action());
    }

    @Test
    void flatSubcommandsRoute() {
        assertEquals(CommandRouter.Action.BACKUP, parse("backup").action());
        assertNull(parse("backup").arg());
        // Path-scoped backup: everything after "backup" is the path.
        CommandRouter.Route scoped = parse("backup", "plugins/Essentials");
        assertEquals(CommandRouter.Action.BACKUP, scoped.action());
        assertEquals("plugins/Essentials", scoped.arg());
        assertEquals("backup", scoped.sub());
        assertEquals(CommandRouter.Action.STATUS, parse("status").action());
        assertEquals(CommandRouter.Action.LOG, parse("log", "5").action());
        assertEquals("5", parse("log", "5").arg());
        assertNull(parse("log").arg());
        assertEquals(CommandRouter.Action.LAST, parse("last").action());
        assertEquals(CommandRouter.Action.DIFF, parse("diff").action());
        assertEquals(CommandRouter.Action.RELOAD, parse("reload").action());
        assertEquals(CommandRouter.Action.NETWORK, parse("network").action());
        assertEquals("network", parse("network").sub());
        assertNull(parse("network").arg());
    }

    @Test
    void unknownSubcommandCarriesToken() {
        CommandRouter.Route r = parse("bogus");
        assertEquals(CommandRouter.Action.UNKNOWN, r.action());
        assertEquals("bogus", r.unknown());
        assertEquals("bogus", r.sub());
    }

    // ---- tree group ----

    @Test
    void treeGroupRoutesChildren() {
        CommandRouter.Route tag = parse("tree", "tag", "pre-update");
        assertEquals(CommandRouter.Action.TAG, tag.action());
        assertEquals("tag", tag.sub()); // canonical name → mcgit.tag node
        assertEquals("pre-update", tag.arg());

        CommandRouter.Route restore = parse("tree", "restore", "v1");
        assertEquals(CommandRouter.Action.RESTORE, restore.action());
        assertEquals("restore", restore.sub());
        assertEquals("v1", restore.arg());
    }

    @Test
    void bareTreeShowsGroupHelp() {
        assertEquals(CommandRouter.Action.TREE_HELP, parse("tree").action());
    }

    @Test
    void unknownTreeChildIsUnknown() {
        CommandRouter.Route r = parse("tree", "bogus");
        assertEquals(CommandRouter.Action.UNKNOWN, r.action());
        assertEquals("bogus", r.unknown());
    }

    @Test
    void missingTreeChildArgIsNull() {
        assertNull(parse("tree", "tag").arg());
        assertNull(parse("tree", "restore").arg());
    }

    @Test
    void topLevelTagRestoreStillAccepted() {
        assertEquals(CommandRouter.Action.TAG, parse("tag", "x").action());
        assertEquals(CommandRouter.Action.RESTORE, parse("restore", "x").action());
        assertEquals("tag", parse("tag", "x").sub());
    }

    // ---- commit message parsing ----

    @Test
    void commitWithoutMessageUsesDefault() {
        CommandRouter.Route r = parse("commit");
        assertEquals(CommandRouter.Action.COMMIT, r.action());
        assertNull(r.message());
        assertEquals("commit", r.sub());
    }

    @Test
    void commitMFlagParsesMessage() {
        // args arrive pre-split; quotes survive as literal characters
        CommandRouter.Route r = parse("commit", "-m", "\"deploy fix\"");
        assertEquals(CommandRouter.Action.COMMIT, r.action());
        assertEquals("deploy fix", r.message());
    }

    @Test
    void commitMFlagUnquotedWords() {
        CommandRouter.Route r = parse("commit", "-m", "deploy", "fix");
        assertEquals("deploy fix", r.message());
    }

    @Test
    void commitQuotedMessageWithoutFlag() {
        CommandRouter.Route r = parse("commit", "\"hotfix now\"");
        assertEquals("hotfix now", r.message());
        CommandRouter.Route r2 = parse("commit", "plain", "words");
        assertEquals("plain words", r2.message());
    }

    @Test
    void commitSingleQuotesStripped() {
        CommandRouter.Route r = parse("commit", "-m", "'single quoted'");
        assertEquals("single quoted", r.message());
    }

    @Test
    void commitMWithoutMessageIsUsageError() {
        assertEquals(CommandRouter.Action.COMMIT_USAGE, parse("commit", "-m").action());
        assertEquals(CommandRouter.Action.COMMIT_USAGE,
                parse("commit", "-m", "   ").action());
        assertEquals(CommandRouter.Action.COMMIT_USAGE,
                parse("commit", "--bogus").action());
    }

    // ---- hierarchical suggestions ----

    @Test
    void topLevelSuggestions() {
        assertEquals(CommandHelp.TOP_LEVEL, CommandRouter.suggest(new String[]{}));
        assertEquals(List.of("commit"), CommandRouter.suggest(new String[]{"c"}));
        assertEquals(List.of("last", "lang"), CommandRouter.suggest(new String[]{"la"}));
        assertEquals(List.of("lang"), CommandRouter.suggest(new String[]{"lan"}));
        assertEquals(List.of("diff", "doctor", "dashboard"),
                CommandRouter.suggest(new String[]{"d"}));
    }

    @Test
    void treeSuggestionsOnlyAtDepthTwo() {
        assertEquals(CommandHelp.TREE_SUBCOMMANDS,
                CommandRouter.suggest(new String[]{"tree", ""}));
        assertEquals(List.of("tag"), CommandRouter.suggest(new String[]{"tree", "t"}));
        assertEquals(List.of("restore"), CommandRouter.suggest(new String[]{"tree", "r"}));
        assertTrue(CommandRouter.suggest(new String[]{"tree", "tag", "x"}).isEmpty());
        assertTrue(CommandRouter.suggest(new String[]{"status", "x"}).isEmpty());
    }

    @Test
    void treeSuggestionsAreCaseInsensitive() {
        // "TREE"/"TrEe" head and mixed-case partials must still complete —
        // aliases (/git, /mg) share this exact path on every adapter.
        assertEquals(CommandHelp.TREE_SUBCOMMANDS,
                CommandRouter.suggest(new String[]{"TREE", ""}));
        assertEquals(List.of("tag"),
                CommandRouter.suggest(new String[]{"tree", "T"}));
        assertEquals(List.of("tree"),
                CommandRouter.suggest(new String[]{"Tr"}));
    }

    @Test
    void langRoutesWithOptionalLocale() {
        CommandRouter.Route r = parse("lang", "tr_tr");
        assertEquals(CommandRouter.Action.LANG, r.action());
        assertEquals("lang", r.sub());
        assertEquals("tr_tr", r.arg());
        // No-arg form shows current + available languages.
        assertNull(parse("lang").arg());
        assertEquals(CommandRouter.Action.LANG, parse("lang").action());
    }

    @Test
    void ignoresRoutesWithOptionalPathFilter() {
        CommandRouter.Route r = parse("ignores");
        assertEquals(CommandRouter.Action.IGNORES, r.action());
        assertEquals("ignores", r.sub());
        assertNull(r.arg());
        // Multi-word paths are re-joined like backup's path argument.
        CommandRouter.Route f = parse("ignores", "plugins", "x");
        assertEquals(CommandRouter.Action.IGNORES, f.action());
        assertEquals("plugins x", f.arg());
        assertEquals(CommandRouter.Action.IGNORES, parse("IGNORES").action());
    }

    @Test
    void ignoresTopLevelSuggestion() {
        assertEquals(List.of("ignores"), CommandRouter.suggest(new String[]{"i"}));
        assertEquals(List.of("ignores"), CommandRouter.suggest(new String[]{"ig"}));
    }

    // ---- --dry-run flag ----

    @Test
    void dryRunFlagParsesOnBackup() {
        CommandRouter.Route r = parse("backup", "--dry-run");
        assertEquals(CommandRouter.Action.BACKUP, r.action());
        assertTrue(r.dryRun());
        assertNull(r.arg());

        CommandRouter.Route scoped = parse("backup", "plugins/x", "--dry-run");
        assertEquals(CommandRouter.Action.BACKUP, scoped.action());
        assertTrue(scoped.dryRun());
        assertEquals("plugins/x", scoped.arg());
    }

    @Test
    void dryRunFlagParsesOnCommit() {
        CommandRouter.Route r = parse("commit", "-m", "msg", "--dry-run");
        assertEquals(CommandRouter.Action.COMMIT, r.action());
        assertTrue(r.dryRun());
        assertEquals("msg", r.message());

        CommandRouter.Route bare = parse("commit", "--dry-run");
        assertEquals(CommandRouter.Action.COMMIT, bare.action());
        assertTrue(bare.dryRun());
        assertNull(bare.message());
    }

    @Test
    void dryRunFlagIsCaseInsensitiveAndStrippedFromPathArg() {
        CommandRouter.Route r = parse("backup", "plugins/x", "--DRY-RUN");
        assertTrue(r.dryRun());
        assertEquals("plugins/x", r.arg(),
                "the flag must not leak into the path argument");
    }

    @Test
    void dryRunFlagIsMeaninglessElsewhere() {
        assertFalse(parse("status").dryRun());
        assertFalse(parse("diff").dryRun());
        assertFalse(parse("commit", "--bogus").dryRun());
    }

    // ---- remote dispatch flags (Phase 2) ----

    @Test
    void backupNodeFlagParsesRemoteTarget() {
        CommandRouter.Route r = parse("backup", "--node", "lobby");
        assertEquals(CommandRouter.Action.BACKUP, r.action());
        assertEquals("lobby", r.remote());
        assertNull(r.arg());
        assertFalse(r.dryRun());

        CommandRouter.Route scoped = parse("backup", "--node", "survival",
                "plugins/x");
        assertEquals("survival", scoped.remote());
        assertEquals("plugins/x", scoped.arg());

        CommandRouter.Route inline = parse("backup", "--node=lobby");
        assertEquals("lobby", inline.remote());
    }

    @Test
    void backupAllFlagTargetsEveryNode() {
        CommandRouter.Route r = parse("backup", "--all");
        assertEquals(CommandRouter.Action.BACKUP, r.action());
        assertEquals(CommandRouter.REMOTE_ALL, r.remote());

        CommandRouter.Route scoped = parse("backup", "plugins/x", "--all");
        assertEquals(CommandRouter.REMOTE_ALL, scoped.remote());
        assertEquals("plugins/x", scoped.arg());
    }

    @Test
    void remoteFlagsRejectConflictsAndMissingValues() {
        assertEquals(CommandRouter.Action.BACKUP_USAGE,
                parse("backup", "--all", "--node", "x").action());
        assertEquals(CommandRouter.Action.BACKUP_USAGE,
                parse("backup", "--node").action());
        assertEquals(CommandRouter.Action.BACKUP_USAGE,
                parse("backup", "--node=").action());
        assertEquals(CommandRouter.Action.BACKUP_USAGE,
                parse("backup", "--node", "--all").action());
    }

    @Test
    void dryRunCannotCombineWithRemote() {
        CommandRouter.Route r = parse("backup", "--dry-run", "--node", "x");
        assertEquals(CommandRouter.Action.BACKUP_USAGE, r.action());
        assertTrue(r.dryRun(), "usage error should still flag dry-run intent");

        CommandRouter.Route r2 = parse("backup", "--all", "--dry-run");
        assertEquals(CommandRouter.Action.BACKUP_USAGE, r2.action());
    }

    @Test
    void localBackupHasNullRemote() {
        assertNull(parse("backup").remote());
        assertNull(parse("backup", "plugins/x").remote());
        assertNull(parse("backup", "--dry-run").remote());
        assertNull(parse("commit").remote());
        assertNull(parse("status").remote());
    }

    @Test
    void dryRunFlagOnlyHonoredAtArgumentBoundary() {
        // Flag first after the subcommand.
        CommandRouter.Route first = parse("backup", "--dry-run", "plugins/x");
        assertTrue(first.dryRun());
        assertEquals("plugins/x", first.arg());

        // Flag in the middle of a commit message is message text, not a flag —
        // otherwise 'commit -m "fix --dry-run bug"' would silently dry-run.
        CommandRouter.Route mid = parse("commit", "-m", "\"fix", "--dry-run", "bug\"");
        assertFalse(mid.dryRun());
        assertEquals("fix --dry-run bug", mid.message());
    }

    @Test
    void permissionMappingCoversNewSubcommands() {
        assertEquals(McGitPermissions.BACKUP, McGitPermissions.requiredNode("commit"));
        assertEquals(McGitPermissions.TAG, McGitPermissions.requiredNode("tag"));
        assertEquals(McGitPermissions.RESTORE, McGitPermissions.requiredNode("restore"));
        assertEquals(McGitPermissions.DASHBOARD, McGitPermissions.requiredNode("dashboard"));
        assertEquals(McGitPermissions.NETWORK, McGitPermissions.requiredNode("network"));
        assertEquals(McGitPermissions.IGNORES, McGitPermissions.requiredNode("ignores"));
        assertEquals(McGitPermissions.LANG, McGitPermissions.requiredNode("lang"));
        assertEquals(McGitPermissions.LANG, McGitPermissions.requiredNode("LANG".toLowerCase()));
        assertNull(McGitPermissions.requiredNode("tree"));
        assertNull(McGitPermissions.requiredNode("help"));
    }
}
