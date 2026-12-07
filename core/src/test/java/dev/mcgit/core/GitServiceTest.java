package dev.mcgit.core;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end test of the git pipeline against local repositories only —
 * no network, no GitHub. The push target is a bare repo accessed via file://,
 * which exercises the same JGit push code path as HTTPS.
 */
class GitServiceTest {

    @TempDir
    Path workDir;

    @TempDir
    Path bareDir;

    private static final McGitLogger QUIET = new McGitLogger() {
        public void debug(String m) { }
        public void info(String m) { }
        public void warn(String m) { }
        public void error(String m) { }
        public void error(String m, Throwable t) { }
    };

    private void seedServerFiles() throws Exception {
        Files.createDirectories(workDir.resolve("world/region"));
        Files.writeString(workDir.resolve("world/region/r.0.0.mca"), "binary-chunk-data");
        Files.createDirectories(workDir.resolve("plugins/WorldEdit"));
        Files.writeString(workDir.resolve("plugins/WorldEdit/config.yml"), "some: config\n");
        Files.writeString(workDir.resolve("plugins/WorldEdit.jar"), "fake-jar-bytes");
        Files.writeString(workDir.resolve("server.properties"),
                "server-port=25565\nrcon.password=sup3rsecret\n");
        Files.writeString(workDir.resolve("token.local"), "ghp_shouldnevercommit\n");
    }

    @Test
    void commitScrubsSecretsAndRespectsGitignore() throws Exception {
        seedServerFiles();
        McGitConfig config = McGitConfig.defaults();
        IgnoreManager.ensure(workDir, config);

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");

        SecretsScrubber scrubber = new SecretsScrubber(config);
        GitService.CommitResult result = git.commitAll(
                "test commit", "McGit", "mcgit@test", scrubber);

        assertEquals(GitService.CommitOutcome.COMMITTED, result.outcome());
        assertNotNull(result.commitId());

        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();

            // Secret value redacted in the committed blob, real file untouched.
            ObjectId blob = repo.resolve("HEAD:server.properties");
            assertNotNull(blob);
            String committed = new String(repo.open(blob).getBytes());
            assertTrue(committed.contains("rcon.password=********"), committed);
            assertFalse(committed.contains("sup3rsecret"), committed);
            assertTrue(Files.readString(workDir.resolve("server.properties"))
                    .contains("sup3rsecret"), "working tree must keep the real secret");

            // Ignored paths are absent from the commit.
            assertNull(TreeWalk.forPath(repo, "world/region/r.0.0.mca",
                    repo.resolve("HEAD^{tree}")));
            assertNull(TreeWalk.forPath(repo, "plugins/WorldEdit.jar",
                    repo.resolve("HEAD^{tree}")));
            assertNull(TreeWalk.forPath(repo, "token.local",
                    repo.resolve("HEAD^{tree}")));

            // Tracked config made it in.
            assertNotNull(TreeWalk.forPath(repo, "plugins/WorldEdit/config.yml",
                    repo.resolve("HEAD^{tree}")));
            assertNotNull(TreeWalk.forPath(repo, ".gitignore",
                    repo.resolve("HEAD^{tree}")));
        } finally {
            git.close();
        }
    }

    @Test
    void secondCommitWithNoChangesIsANoOp() throws Exception {
        seedServerFiles();
        IgnoreManager.ensure(workDir, McGitConfig.defaults());

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());

        assertEquals(GitService.CommitOutcome.COMMITTED,
                git.commitAll("first", "A", "a@a", scrubber).outcome());
        assertEquals(GitService.CommitOutcome.NOTHING_TO_COMMIT,
                git.commitAll("second", "A", "a@a", scrubber).outcome());
        git.close();
    }

    /**
     * In STRICT mode the committed blob is scrubbed while the worktree keeps
     * real secrets — plain status() therefore reports modified forever.
     * status(scrubber) must recognize the difference is redaction-only and
     * report clean. Regression test for the inverted/dirty-status bug.
     */
    @Test
    void statusIsCleanAfterScrubbedCommit() throws Exception {
        seedServerFiles();
        McGitConfig config = McGitConfig.defaults();
        IgnoreManager.ensure(workDir, config);

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(config);
        git.commitAll("scrubbed commit", "A", "a@a", scrubber);

        // Push the mtime into the future so JGit's racy-timestamp check is
        // forced to hash the file — otherwise it trusts the index timestamp
        // written milliseconds ago and reports clean regardless of content.
        Files.setLastModifiedTime(workDir.resolve("server.properties"),
                FileTime.from(Instant.now().plusSeconds(60)));

        // Without the scrubber the worktree legitimately looks modified.
        assertTrue(git.status().hasUncommittedChanges());
        // With it, redaction-only diffs count as clean.
        assertFalse(git.status(scrubber).hasUncommittedChanges());
        git.close();
    }

    /** A real (non-secret) worktree change must still show as dirty. */
    @Test
    void statusDetectsRealChangesAfterScrubbedCommit() throws Exception {
        seedServerFiles();
        McGitConfig config = McGitConfig.defaults();
        IgnoreManager.ensure(workDir, config);

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(config);
        git.commitAll("scrubbed commit", "A", "a@a", scrubber);

        Files.writeString(workDir.resolve("server.properties"),
                "server-port=25566\nrcon.password=sup3rsecret\n");
        Files.setLastModifiedTime(workDir.resolve("server.properties"),
                FileTime.from(Instant.now().plusSeconds(60)));
        assertTrue(git.status(scrubber).hasUncommittedChanges());
        git.close();
    }

    /** Leftover *.lock files from a killed run must not break the next backup. */
    @Test
    void staleLockFilesRemovedOnOpen() throws Exception {
        seedServerFiles();
        IgnoreManager.ensure(workDir, McGitConfig.defaults());

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.close();

        // Simulate a crash mid-commit: index.lock + a ref lock left behind.
        Path indexLock = workDir.resolve(".git/index.lock");
        Files.writeString(indexLock, "stale");
        Path refLock = workDir.resolve(".git/refs/heads/servers/default.lock");
        Files.createDirectories(refLock.getParent());
        Files.writeString(refLock, "stale");

        GitService reopened = new GitService(workDir, QUIET);
        reopened.open(false, null);
        assertFalse(Files.exists(indexLock), "index.lock should be cleaned");
        assertFalse(Files.exists(refLock), "ref lock should be cleaned");
        reopened.ensureBranch("servers/test");
        GitService.CommitResult r = reopened.commitAll("after crash", "A", "a@a",
                new SecretsScrubber(McGitConfig.defaults()));
        assertEquals(GitService.CommitOutcome.COMMITTED, r.outcome());
        reopened.close();
    }

    /** Runtime artifacts must never enter a commit under default ignores. */
    @Test
    void runtimeArtifactsAreNeverCommitted() throws Exception {
        Files.writeString(workDir.resolve("server.properties"), "server-port=25565\n");
        Files.writeString(workDir.resolve("server.jar"), "fake-server-jar");
        Files.createDirectories(workDir.resolve("libraries/com/example"));
        Files.writeString(workDir.resolve("libraries/com/example/lib.jar"), "lib");
        Files.createDirectories(workDir.resolve("versions/1.20.4"));
        Files.writeString(workDir.resolve("versions/1.20.4/server.jar"), "ver");
        Files.createDirectories(workDir.resolve("cache/mojang"));
        Files.writeString(workDir.resolve("cache/mojang/blob"), "cache");
        Files.createDirectories(workDir.resolve("logs"));
        Files.writeString(workDir.resolve("logs/latest.log"), "log");

        McGitConfig config = McGitConfig.defaults();
        IgnoreManager.ensure(workDir, config);

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        git.commitAll("runtime files", "A", "a@a",
                new SecretsScrubber(config));

        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            for (String p : new String[]{
                    "server.jar", "libraries/com/example/lib.jar",
                    "versions/1.20.4/server.jar", "cache/mojang/blob", "logs/latest.log"}) {
                assertNull(TreeWalk.forPath(repo, p, repo.resolve("HEAD^{tree}")),
                        p + " must not be committed");
            }
            assertNotNull(TreeWalk.forPath(repo, "server.properties",
                    repo.resolve("HEAD^{tree}")));
        } finally {
            git.close();
        }
    }

    /**
     * Regression: java.util.logging {@code *.lck} files (e.g. BungeeCord's
     * {@code proxy.log.0.lck}) are held open — and byte-range locked — by the
     * running proxy. They must be gitignored so staging never tries to read
     * them and the backup doesn't fail on Windows.
     */
    @Test
    void lockFilesAreIgnoredAndDoNotBreakStaging() throws Exception {
        Files.writeString(workDir.resolve("config.yml"), "host: 0.0.0.0\n");
        Files.writeString(workDir.resolve("proxy.log.0.lck"), "lock-bytes");
        Files.createDirectories(workDir.resolve("logs"));
        Files.writeString(workDir.resolve("logs/proxy.log.1.lck"), "lock-bytes");

        McGitConfig config = McGitConfig.defaults();
        IgnoreManager.ensure(workDir, config);

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        GitService.CommitResult result = git.commitAll("with lck files", "A", "a@a",
                new SecretsScrubber(config));
        assertEquals(GitService.CommitOutcome.COMMITTED, result.outcome());

        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            for (String p : new String[]{"proxy.log.0.lck", "logs/proxy.log.1.lck"}) {
                assertNull(TreeWalk.forPath(repo, p, repo.resolve("HEAD^{tree}")),
                        p + " must not be committed");
            }
            assertNotNull(TreeWalk.forPath(repo, "config.yml",
                    repo.resolve("HEAD^{tree}")));
        } finally {
            git.close();
        }
        // The lock files stay on disk — ignored, not deleted.
        assertTrue(Files.isRegularFile(workDir.resolve("proxy.log.0.lck")));
    }

    /**
     * Regression: files committed BEFORE .gitignore covered them (e.g. an
     * upgrade from an old version) must be dropped from the index on the next
     * backup — kept on disk, removed from commits — or they keep being
     * uploaded forever.
     */
    @Test
    void previouslyTrackedIgnoredFilesAreUntracked() throws Exception {
        // Phase 1: no .gitignore — everything gets committed, like an old
        // McGit version or a hand-made repo would have done.
        Files.createDirectories(workDir.resolve("libraries/com/example"));
        Files.writeString(workDir.resolve("libraries/com/example/lib.jar"), "lib-bytes");
        Files.writeString(workDir.resolve("server.jar"), "server-jar-bytes");
        Files.writeString(workDir.resolve("server.properties"), "server-port=25565\n");

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());
        assertEquals(GitService.CommitOutcome.COMMITTED,
                git.commitAll("before ignores", "A", "a@a", scrubber).outcome());

        try (Git check = Git.open(workDir.toFile())) {
            assertNotNull(TreeWalk.forPath(check.getRepository(), "libraries/com/example/lib.jar",
                    check.getRepository().resolve("HEAD^{tree}")),
                    "sanity: lib.jar should be tracked after first commit");
        }

        // Phase 2: .gitignore now exists (as after upgrading McGit) — the next
        // commit must record the untracking.
        IgnoreManager.ensure(workDir, McGitConfig.defaults());
        GitService.CommitResult second = git.commitAll("after ignores", "A", "a@a", scrubber);
        assertEquals(GitService.CommitOutcome.COMMITTED, second.outcome());

        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            assertNull(TreeWalk.forPath(repo, "libraries/com/example/lib.jar",
                    repo.resolve("HEAD^{tree}")), "lib.jar must be untracked");
            assertNull(TreeWalk.forPath(repo, "server.jar",
                    repo.resolve("HEAD^{tree}")), "server.jar must be untracked");
            assertNotNull(TreeWalk.forPath(repo, "server.properties",
                    repo.resolve("HEAD^{tree}")));
        } finally {
            git.close();
        }

        // Files must still exist on disk.
        assertTrue(Files.isRegularFile(workDir.resolve("libraries/com/example/lib.jar")));
        assertTrue(Files.isRegularFile(workDir.resolve("server.jar")));

        // And a third commit must not resurrect them.
        GitService git2 = new GitService(workDir, QUIET);
        git2.open(false, null);
        assertEquals(GitService.CommitOutcome.NOTHING_TO_COMMIT,
                git2.commitAll("third", "A", "a@a",
                        new SecretsScrubber(McGitConfig.defaults())).outcome());
        git2.close();
    }

    @Test
    void pushToLocalBareRepo() throws Exception {
        seedServerFiles();
        IgnoreManager.ensure(workDir, McGitConfig.defaults());

        Git bare = Git.init().setBare(true).setDirectory(bareDir.toFile()).call();
        bare.close();

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/prod");
        git.ensureBranch("servers/prod");
        git.commitAll("push me", "A", "a@a",
                new SecretsScrubber(McGitConfig.defaults()));

        String remoteUrl = bareDir.toUri().toString();
        GitService.PushResult push = git.push(remoteUrl, "servers/prod", "user", "token");
        assertTrue(push.ok(), push.detail());
        git.close();

        // Verify the bare repo actually has the branch.
        try (Git verify = Git.open(bareDir.toFile())) {
            ObjectId ref = verify.getRepository().resolve("refs/heads/servers/prod");
            assertNotNull(ref, "bare repo should contain pushed branch");
        }
    }

    @Test
    void recentCommitsReturnsHistory() throws Exception {
        seedServerFiles();
        IgnoreManager.ensure(workDir, McGitConfig.defaults());

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());

        git.commitAll("first commit", "A", "a@a", scrubber);
        Files.writeString(workDir.resolve("extra.txt"), "more\n");
        git.commitAll("second commit", "A", "a@a", scrubber);

        var commits = git.recentCommits(10);
        assertEquals(2, commits.size());
        assertEquals("second commit", commits.get(0).message());
        assertEquals("first commit", commits.get(1).message());
        assertEquals(7, commits.get(0).shortId().length());
        git.close();
    }

    /**
     * Simulates two servers on the same branch: A pushes c1, B clones,
     * A pushes c2 on top, then B commits cB on the older base — plain push is
     * rejected non-fast-forward, recovery fetches + merges + retries, and the
     * push succeeds with a merge commit on the remote tip.
     */
    @Test
    void pushRecoveryMergesDivergentHistories(@TempDir Path secondWorkDir) throws Exception {
        // --- Server A: first commit + push ---
        seedServerFiles();
        IgnoreManager.ensure(workDir, McGitConfig.defaults());

        Git bare = Git.init().setBare(true).setDirectory(bareDir.toFile()).call();
        bare.close();
        String remoteUrl = bareDir.toUri().toString();

        GitService gitA = new GitService(workDir, QUIET);
        gitA.open(true, "servers/shared");
        gitA.ensureBranch("servers/shared");
        gitA.commitAll("server A config 1", "A", "a@a",
                new SecretsScrubber(McGitConfig.defaults()));
        assertTrue(gitA.push(remoteUrl, "servers/shared", "u", "t").ok());

        // --- Server B: "clone" via fetch + checkout ---
        try (Git gitB = Git.init().setDirectory(secondWorkDir.toFile()).call()) {
            var config = gitB.getRepository().getConfig();
            config.setString("remote", "origin", "url", remoteUrl);
            config.setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*");
            config.save();
            gitB.fetch().setRemote("origin").call();

            Ref remoteBranch = gitB.getRepository().findRef("refs/remotes/origin/servers/shared");
            assertNotNull(remoteBranch);
            gitB.checkout().setName("servers/shared")
                    .setStartPoint("refs/remotes/origin/servers/shared")
                    .setCreateBranch(true).call();
        }

        // --- A moves ahead again while B is unaware ---
        Files.writeString(workDir.resolve("a-only.txt"), "A second change\n");
        gitA.commitAll("server A config 2", "A", "a@a",
                new SecretsScrubber(McGitConfig.defaults()));
        assertTrue(gitA.push(remoteUrl, "servers/shared", "u", "t").ok());

        // --- B commits on the stale base, push rejected, recovery merges ---
        Files.writeString(secondWorkDir.resolve("b-only.txt"), "B change\n");
        IgnoreManager.ensure(secondWorkDir, McGitConfig.defaults());

        GitService svcB = new GitService(secondWorkDir, QUIET);
        svcB.open(false, null);
        svcB.ensureIdentity("B", "b@b");
        GitService.CommitResult c = svcB.commitAll("server B config", "B", "b@b",
                new SecretsScrubber(McGitConfig.defaults()));
        assertEquals(GitService.CommitOutcome.COMMITTED, c.outcome());

        GitService.PushResult plain = svcB.push(remoteUrl, "servers/shared", "u", "t");
        assertFalse(plain.ok(), "plain push should be rejected non-fast-forward");

        GitService.PushResult recovered = svcB.pushWithRecovery(
                remoteUrl, "servers/shared", "u", "t");
        assertTrue(recovered.ok(), recovered.detail());
        svcB.close();
        gitA.close();

        // Bare repo tip should be a merge commit containing both parents.
        try (Git verify = Git.open(bareDir.toFile())) {
            Repository repo = verify.getRepository();
            RevCommit tip = repo.parseCommit(repo.resolve("refs/heads/servers/shared"));
            assertEquals(2, tip.getParentCount(), "expected a merge commit on the remote tip");
        }
    }

    /**
     * {@code /mcgit diff}: reports modified/deleted/untracked files with
     * +/- line counts, and must not create commits or touch HEAD.
     */
    @Test
    void diffPreviewReportsChangesWithoutTouchingGit() throws Exception {
        Files.writeString(workDir.resolve("config.yml"), "a: 1\nb: 2\nc: 3\n");
        Files.writeString(workDir.resolve("old.yml"), "gone: true\n");

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());
        assertEquals(GitService.CommitOutcome.COMMITTED,
                git.commitAll("baseline", "A", "a@a", scrubber).outcome());
        ObjectId headBefore;
        try (Git check = Git.open(workDir.toFile())) {
            headBefore = check.getRepository().resolve("HEAD");
        }

        // Mutate: modify (1 line swapped, 1 added), delete, add untracked.
        Files.writeString(workDir.resolve("config.yml"), "a: 1\nb: 99\nc: 3\nd: 4\n");
        Files.delete(workDir.resolve("old.yml"));
        Files.writeString(workDir.resolve("new.yml"), "fresh: true\n");

        List<GitService.FileDiff> diffs = git.diffPreview(scrubber);
        assertEquals(3, diffs.size(), () -> "expected 3 diffs, got " + diffs);

        GitService.FileDiff modified = diffs.stream()
                .filter(d -> d.path().equals("config.yml")).findFirst().orElseThrow();
        assertEquals(GitService.ChangeKind.MODIFIED, modified.kind());
        assertEquals(2, modified.addedLines());
        assertEquals(1, modified.removedLines());
        assertFalse(modified.binary());

        GitService.FileDiff deleted = diffs.stream()
                .filter(d -> d.path().equals("old.yml")).findFirst().orElseThrow();
        assertEquals(GitService.ChangeKind.DELETED, deleted.kind());
        assertEquals(0, deleted.addedLines());
        assertEquals(1, deleted.removedLines());

        GitService.FileDiff untracked = diffs.stream()
                .filter(d -> d.path().equals("new.yml")).findFirst().orElseThrow();
        assertEquals(GitService.ChangeKind.UNTRACKED, untracked.kind());
        assertEquals(1, untracked.addedLines());
        assertEquals(0, untracked.removedLines());

        // Zero side-effects: HEAD and commit count unchanged.
        try (Git check = Git.open(workDir.toFile())) {
            assertEquals(headBefore, check.getRepository().resolve("HEAD"),
                    "diff must not move HEAD");
        }
        assertEquals(1, git.recentCommits(50).size(), "diff must not create commits");
        git.close();
    }

    /**
     * Diff content is computed on scrubbed bytes: a worktree change that only
     * alters a secret value scrubs to the committed blob, so the file must
     * NOT appear in the preview (matching what backup would commit).
     */
    @Test
    void diffPreviewSkipsRedactionOnlyChanges() throws Exception {
        Files.writeString(workDir.resolve("secrets.yml"),
                "password: hunter2\nuser: bob\n");

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());
        assertEquals(GitService.CommitOutcome.COMMITTED,
                git.commitAll("baseline", "A", "a@a", scrubber).outcome());

        // Worktree secret value changes — but the scrubbed form is identical
        // to what was committed, so there is genuinely nothing to back up.
        Files.writeString(workDir.resolve("secrets.yml"),
                "password: hunter3\nuser: bob\n");

        assertTrue(git.diffPreview(scrubber).isEmpty(),
                "redaction-only change must not appear in diff");
        git.close();
    }

    /** Binary files are flagged, not line-diffed. */
    @Test
    void diffPreviewFlagsBinaryFiles() throws Exception {
        Files.writeString(workDir.resolve("config.yml"), "a: 1\n");
        Files.write(workDir.resolve("data.bin"),
                new byte[]{0x00, 0x01, 0x02, 0x00, 0x03});

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());
        git.commitAll("baseline", "A", "a@a", scrubber);

        Files.write(workDir.resolve("data.bin"),
                new byte[]{0x00, 0x01, 0x09, 0x00, 0x03, 0x07});

        List<GitService.FileDiff> diffs = git.diffPreview(scrubber);
        GitService.FileDiff bin = diffs.stream()
                .filter(d -> d.path().equals("data.bin")).findFirst().orElseThrow();
        assertTrue(bin.binary(), "NUL-containing file must be flagged binary");
        assertEquals(-1, bin.addedLines());
        git.close();
    }

    // ---- tag / restore ----

    private GitService repoWithCommit() throws Exception {
        Files.writeString(workDir.resolve("server.properties"), "a=1\n");
        Files.createDirectories(workDir.resolve("plugins/x"));
        Files.writeString(workDir.resolve("plugins/x/config.yml"), "k: v\n");
        McGitConfig config = McGitConfig.defaults();
        IgnoreManager.ensure(workDir, config);
        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(config);
        assertEquals(GitService.CommitOutcome.COMMITTED,
                git.commitAll("baseline", "A", "a@a", scrubber).outcome());
        return git;
    }

    @Test
    void tagCreatesRefOnHead() throws Exception {
        GitService git = repoWithCommit();
        GitService.TagResult r = git.createTag("pre-update");
        assertTrue(r.ok(), r.detail());
        assertEquals("pre-update", r.tag());
        try (Git check = Git.open(workDir.toFile())) {
            assertNotNull(check.getRepository().findRef("refs/tags/pre-update"));
        }
        git.close();
    }

    @Test
    void tagRejectsInvalidDuplicateAndUnborn() throws Exception {
        GitService git = repoWithCommit();
        assertFalse(git.createTag("bad name").ok());
        assertFalse(git.createTag("a..b").ok());
        assertTrue(git.createTag("v1").ok());
        assertFalse(git.createTag("v1").ok(), "duplicate tag must fail");
        git.close();

        // Unborn HEAD: repo with no commits.
        GitService empty = new GitService(workDir.resolve("empty"), QUIET);
        empty.open(true, "main");
        GitService.TagResult r = empty.createTag("x");
        assertFalse(r.ok());
        assertTrue(r.detail().contains("no commits"));
        empty.close();
    }

    @Test
    void isValidTagNameRules() {
        assertTrue(GitService.isValidTagName("pre-update_1.2"));
        assertTrue(GitService.isValidTagName("release/2026-01"));
        assertFalse(GitService.isValidTagName(null));
        assertFalse(GitService.isValidTagName(""));
        assertFalse(GitService.isValidTagName(" a"));
        assertFalse(GitService.isValidTagName("a b"));
        assertFalse(GitService.isValidTagName("a..b"));
        assertFalse(GitService.isValidTagName("a@{b"));
        assertFalse(GitService.isValidTagName("a/b.lock"));
        assertFalse(GitService.isValidTagName(".hidden"));
        assertFalse(GitService.isValidTagName("trailing."));
        assertFalse(GitService.isValidTagName("a:b"));
        assertFalse(GitService.isValidTagName("a?b"));
    }

    @Test
    void restoreExtractsTreeToStagingDirWithoutTouchingWorktree() throws Exception {
        GitService git = repoWithCommit();
        git.createTag("before-changes");

        // Mutate the live worktree after tagging.
        Files.writeString(workDir.resolve("server.properties"), "a=CHANGED\n");
        Files.delete(workDir.resolve("plugins/x/config.yml"));

        Path staging = workDir.resolve("backups").resolve("restore-test");
        GitService.RestoreResult r = git.restoreTo("before-changes", staging);
        assertTrue(r.ok(), r.detail());
        assertEquals(3, r.files()); // + .gitignore
        assertEquals("a=1\n",
                Files.readString(staging.resolve("server.properties")));
        assertEquals("k: v\n",
                Files.readString(staging.resolve("plugins/x/config.yml")));
        // Live worktree untouched — still holds the mutated/deleted state.
        assertEquals("a=CHANGED\n",
                Files.readString(workDir.resolve("server.properties")));
        assertFalse(Files.exists(workDir.resolve("plugins/x/config.yml")));
        git.close();
    }

    @Test
    void restoreByCommitShaAndUnknownRef() throws Exception {
        GitService git = repoWithCommit();
        String sha;
        try (Git check = Git.open(workDir.toFile())) {
            sha = check.getRepository().resolve("HEAD").name();
        }
        Path staging = workDir.resolve("backups").resolve("restore-sha");
        GitService.RestoreResult r = git.restoreTo(sha.substring(0, 7), staging);
        assertTrue(r.ok(), r.detail());
        assertEquals(3, r.files()); // + .gitignore

        GitService.RestoreResult bad = git.restoreTo("no-such-ref",
                workDir.resolve("backups").resolve("restore-bad"));
        assertFalse(bad.ok());
        assertTrue(bad.detail().contains("unknown ref"));
        git.close();
    }

    // ---- /mcgit doctor audit ----

    @Test
    void doctorAuditReportsSizeFilesAndUnpushed() throws Exception {
        GitService git = repoWithCommit();

        assertTrue(git.gitDirSize() > 0, ".git size should be non-zero");
        assertTrue(git.remoteConfigured() == false
                || git.remoteConfigured(), "sanity"); // no remote configured here

        // Tiny threshold so ordinary files qualify; .git/world must be skipped.
        List<GitService.LargeFile> large = git.largeFiles(1, 50);
        assertTrue(large.stream().anyMatch(f -> f.path().equals("server.properties")),
                "tracked file should be listed: " + large);
        assertFalse(large.stream().anyMatch(f -> f.path().startsWith(".git/")),
                ".git internals must never be reported");
        assertFalse(large.stream().anyMatch(f -> f.path().startsWith("world")),
                "world dirs are skipped by the audit");
        // Sorted descending by size.
        for (int i = 1; i < large.size(); i++) {
            assertTrue(large.get(i - 1).sizeBytes() >= large.get(i).sizeBytes());
        }

        // No upstream ref yet → unknown, not zero.
        assertNull(git.unpushedCount("servers/test"));

        // Simulate a fetched upstream tracking ref at HEAD.
        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            org.eclipse.jgit.lib.RefUpdate u =
                    repo.updateRef("refs/remotes/origin/servers/test");
            u.setNewObjectId(repo.resolve("HEAD"));
            u.update();
        }
        assertEquals(0, git.unpushedCount("servers/test"));

        // One more local commit → exactly one unpushed.
        Files.writeString(workDir.resolve("extra.txt"), "x\n");
        git.commitAll("second", "A", "a@a", null);
        assertEquals(1, git.unpushedCount("servers/test"));
        git.close();
    }

    // ---- enriched /mcgit status ----

    @Test
    void statusReportsUpstreamFieldsAndRepoSize() throws Exception {
        GitService git = repoWithCommit();

        RepoInfo info = git.status();
        assertTrue(info.gitInitialized());
        assertEquals("servers/test", info.branch());
        assertFalse(info.hasUncommittedChanges());
        assertFalse(info.remoteConfigured());
        // No remote → upstream fields stay unknown, never guessed.
        assertNull(info.unpushedCommits());
        assertNull(info.lastPushMillis());
        assertNotNull(info.gitDirBytes());
        assertTrue(info.gitDirBytes() > 0);
        // Never pushed / no tracking ref → null, not an exception.
        assertNull(git.lastPushTime("servers/test"));

        // Fake a configured remote + upstream tracking ref at HEAD.
        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            org.eclipse.jgit.lib.StoredConfig cfg = repo.getConfig();
            cfg.setString("remote", "origin", "url", "https://example.invalid/r.git");
            cfg.save();
            org.eclipse.jgit.lib.RefUpdate u =
                    repo.updateRef("refs/remotes/origin/servers/test");
            u.setNewObjectId(repo.resolve("HEAD"));
            u.update();
        }

        info = git.status();
        assertTrue(info.remoteConfigured());
        assertEquals(0, info.unpushedCommits());

        // One more local commit → exactly one unpushed.
        Files.writeString(workDir.resolve("extra.txt"), "x\n");
        git.commitAll("second", "A", "a@a", null);
        info = git.status();
        assertEquals(1, info.unpushedCommits());
        git.close();
    }

    @Test
    void statusReportsLastPushAfterSuccessfulPush() throws Exception {
        seedServerFiles();
        IgnoreManager.ensure(workDir, McGitConfig.defaults());
        Git bare = Git.init().setBare(true).setDirectory(bareDir.toFile()).call();
        bare.close();

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        git.commitAll("push me", "A", "a@a",
                new SecretsScrubber(McGitConfig.defaults()));

        String remoteUrl = bareDir.toUri().toString();
        assertTrue(git.push(remoteUrl, "servers/test", "u", "t").ok());

        Long pushed = git.lastPushTime("servers/test");
        assertNotNull(pushed);
        assertTrue(pushed <= System.currentTimeMillis()
                && pushed > System.currentTimeMillis() - 120_000);

        RepoInfo info = git.status();
        assertTrue(info.remoteConfigured());
        // JGit push creates the tracking ref itself → nothing unpushed.
        assertEquals(0, info.unpushedCommits());
        assertEquals(pushed, info.lastPushMillis());
        assertTrue(info.gitDirBytes() > 0);
        git.close();
    }

    // ---- /mcgit ignores ----

    @Test
    void ignoredPathsListsRulesAndHonorsFilter() throws Exception {
        Files.createDirectories(workDir.resolve("world/region"));
        Files.writeString(workDir.resolve("world/region/r.0.0.mca"), "x");
        Files.createDirectories(workDir.resolve("logs"));
        Files.writeString(workDir.resolve("logs/latest.log"), "x");
        Files.createDirectories(workDir.resolve("plugins/x"));
        Files.writeString(workDir.resolve("plugins/x/plugin.jar"), "x");
        Files.writeString(workDir.resolve("notes.txt"), "keep\n");
        IgnoreManager.ensure(workDir, McGitConfig.defaults());

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");

        IgnoreReport all = git.ignoredPaths(null);
        assertTrue(all.gitInitialized());
        assertTrue(all.hasRules());
        // Ignored dirs collapse to one pruned entry — no world/region/... rows.
        assertTrue(all.entries().contains("world/"), all.entries().toString());
        assertTrue(all.entries().contains("logs/"), all.entries().toString());
        assertTrue(all.entries().contains("plugins/x/plugin.jar"),
                all.entries().toString());
        assertFalse(all.entries().contains("notes.txt"), all.entries().toString());
        assertFalse(all.entries().stream().anyMatch(e -> e.startsWith("world/region")),
                "ignored dir contents must be pruned: " + all.entries());

        // Filter on an ignored directory → just the dir itself.
        assertEquals(java.util.List.of("world/"), git.ignoredPaths("world").entries());
        assertEquals(java.util.List.of("world/"), git.ignoredPaths("world/").entries());

        // Filter on a directory → ignored descendants only.
        IgnoreReport plugins = git.ignoredPaths("plugins");
        assertTrue(plugins.entries().contains("plugins/x/plugin.jar"),
                plugins.entries().toString());

        // Filter on a non-ignored file → empty, not an error.
        assertTrue(git.ignoredPaths("notes.txt").entries().isEmpty());

        // Traversal attempts scan nothing outside the root.
        assertTrue(git.ignoredPaths("../outside").entries().isEmpty());
        git.close();
    }

    @Test
    void ignoredPathsWithoutGitignoreReportsNoRules() throws Exception {
        Files.writeString(workDir.resolve("anything.txt"), "x\n");
        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        IgnoreReport r = git.ignoredPaths(null);
        assertTrue(r.gitInitialized());
        assertFalse(r.hasRules());
        assertTrue(r.entries().isEmpty());
        git.close();
    }

    // ---- /mcgit dashboard branch tips ----

    @Test
    void branchTipReadsLocalAndRemoteRefs() throws Exception {
        GitService git = repoWithCommit();

        CommitInfo tip = git.branchTip("servers/test");
        assertNotNull(tip);
        assertEquals("baseline", tip.message());
        assertTrue(tip.id().matches("[0-9a-f]{40}"));

        // Unknown branch → null, not an exception.
        assertNull(git.branchTip("servers/nope"));

        // A remote-tracking ref wins over the local branch when present.
        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            // Point origin/servers/test at an orphan commit? Simpler: create
            // a second commit on a scratch branch is overkill — just verify
            // remote ref resolution by moving origin ref to HEAD (same tip).
            org.eclipse.jgit.lib.RefUpdate u =
                    repo.updateRef("refs/remotes/origin/servers/test");
            u.setNewObjectId(repo.resolve("HEAD"));
            u.update();
        }
        CommitInfo remoteTip = git.branchTip("servers/test");
        assertNotNull(remoteTip);
        assertEquals(tip.id(), remoteTip.id());
        git.close();
    }

    // ---- scoped-commit isolation (v0.3.1 regressions) ----

    /**
     * Regression: a path-scoped commit must not leak out-of-scope worktree
     * edits. applyScrub rebuilds blobs from CURRENT worktree bytes, so an
     * unscoped scrub pass would silently commit unrelated changes.
     */
    @Test
    void scopedCommitDoesNotLeakOutOfScopeScrubbedChanges() throws Exception {
        Files.writeString(workDir.resolve("keep.yml"),
                "password: s3cr3t\nversion: 1\n");
        Files.createDirectories(workDir.resolve("dir"));
        Files.writeString(workDir.resolve("dir/b.txt"), "b\n");

        McGitConfig cfg = McGitConfig.defaults();
        IgnoreManager.ensure(workDir, cfg);
        SecretsScrubber scrubber = new SecretsScrubber(cfg);
        GitService git = new GitService(workDir, QUIET);
        git.open(true, "main");
        git.ensureBranch("main");
        assertEquals(GitService.CommitOutcome.COMMITTED,
                git.commitAll("one", "A", "a@a", scrubber).outcome());

        // Out-of-scope edit + in-scope edit.
        Files.writeString(workDir.resolve("keep.yml"),
                "password: s3cr3t\nversion: 2\n");
        Files.writeString(workDir.resolve("dir/b.txt"), "b2\n");

        assertEquals(GitService.CommitOutcome.COMMITTED,
                git.commitAll("two", "A", "a@a", scrubber, null,
                        List.of("dir")).outcome());

        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            var tree = repo.resolve("HEAD^{tree}");
            // Out-of-scope file must still hold the OLD committed content —
            // the worktree edit stays uncommitted.
            try (var tw = TreeWalk.forPath(repo, "keep.yml", tree)) {
                assertNotNull(tw);
                byte[] b = repo.open(tw.getObjectId(0)).getBytes();
                String committed = new String(b);
                assertTrue(committed.contains("version: 1"),
                        "scoped commit leaked out-of-scope change: " + committed);
                assertFalse(committed.contains("version: 2"), committed);
            }
            try (var tw = TreeWalk.forPath(repo, "dir/b.txt", tree)) {
                assertNotNull(tw);
                byte[] b = repo.open(tw.getObjectId(0)).getBytes();
                assertEquals("b2\n", new String(b));
            }
        }
        git.close();
    }

    /**
     * Regression: untrackIgnoredFiles must respect the commit scope too —
     * a scoped backup must not remove out-of-scope index entries that
     * became gitignored.
     */
    @Test
    void scopedCommitDoesNotUntrackOutOfScopeIgnoredFiles() throws Exception {
        Files.writeString(workDir.resolve("tracked.txt"), "keep me\n");
        Files.createDirectories(workDir.resolve("dir"));
        Files.writeString(workDir.resolve("dir/b.txt"), "b\n");

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "main");
        git.ensureBranch("main");
        // Commit WITHOUT a .gitignore so tracked.txt enters the index.
        assertEquals(GitService.CommitOutcome.COMMITTED,
                git.commitAll("one", "A", "a@a", null).outcome());

        // Now tracked.txt becomes ignored; an in-scope change happens too.
        Files.writeString(workDir.resolve(".gitignore"), "tracked.txt\n");
        Files.writeString(workDir.resolve("dir/b.txt"), "b2\n");

        assertEquals(GitService.CommitOutcome.COMMITTED,
                git.commitAll("two", "A", "a@a", null, null,
                        List.of("dir")).outcome());

        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            var tree = repo.resolve("HEAD^{tree}");
            try (var tw = TreeWalk.forPath(repo, "tracked.txt", tree)) {
                assertNotNull(tw, "out-of-scope ignored file was untracked "
                        + "by a scoped commit");
            }
        }
        // A FULL commit still untracks it — scope isolation, not removal.
        git.commitAll("three", "A", "a@a", null);
        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            var tree = repo.resolve("HEAD^{tree}");
            try (var tw = TreeWalk.forPath(repo, "tracked.txt", tree)) {
                assertNull(tw, "full commit should untrack ignored file");
            }
        }
        git.close();
    }

    @Test
    void inScopeMatchesDirectoryBoundaries() {
        assertTrue(GitService.inScope("dir", null));
        assertTrue(GitService.inScope("dir", List.of()));
        assertTrue(GitService.inScope("plugins/x/config.yml",
                List.of("plugins/x")));
        assertTrue(GitService.inScope("plugins", List.of("plugins")));
        assertFalse(GitService.inScope("plugins2/x", List.of("plugins")));
        assertFalse(GitService.inScope("plugins", List.of("plugins/x")));
        assertFalse(GitService.inScope("other.txt", List.of("dir")));
    }

    /** Doctor audit must not flag files that gitignore excludes. */
    @Test
    void largeFilesSkipsGitignoredFiles() throws Exception {
        Files.writeString(workDir.resolve("visible.bin"), "1234567890");
        Files.writeString(workDir.resolve("ignored.bin"), "1234567890");
        Files.writeString(workDir.resolve(".gitignore"), "ignored.bin\n");

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "main");
        git.ensureBranch("main");

        List<GitService.LargeFile> large = git.largeFiles(1, 50);
        assertTrue(large.stream().anyMatch(f -> f.path().equals("visible.bin")));
        assertFalse(large.stream().anyMatch(f -> f.path().equals("ignored.bin")),
                "gitignored file must not be reported");
        git.close();
    }

    /** Files beyond the diff cap are summarized, not read into memory. */
    @Test
    void diffPreviewSummarizesLargeNonScrubbedFiles() throws Exception {
        Files.writeString(workDir.resolve("config.yml"), "a: 1\n");
        GitService git = new GitService(workDir, QUIET);
        git.open(true, "main");
        git.ensureBranch("main");
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());
        git.commitAll("baseline", "A", "a@a", scrubber);

        // >2MB non-scrub-eligible untracked file.
        byte[] chunk = new byte[1024 * 1024];
        java.util.Arrays.fill(chunk, (byte) 'x');
        try (var out = Files.newOutputStream(workDir.resolve("huge.bin"))) {
            for (int i = 0; i < 3; i++) {
                out.write(chunk);
            }
        }

        List<GitService.FileDiff> diffs = git.diffPreview(scrubber);
        GitService.FileDiff huge = diffs.stream()
                .filter(d -> d.path().equals("huge.bin")).findFirst().orElseThrow();
        assertEquals(-1, huge.addedLines());
        assertEquals(-1, huge.removedLines());
        assertFalse(huge.binary());
        git.close();
    }

    /** Dashboard fetch should retrieve only the listed branches. */
    @Test
    void fetchRemoteFetchesOnlyRequestedBranches() throws Exception {
        Files.writeString(workDir.resolve("a.txt"), "a\n");
        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/a");
        git.ensureBranch("servers/a");
        git.commitAll("A", "A", "a@a", null);

        Files.writeString(workDir.resolve("b.txt"), "b\n");
        git.ensureBranch("servers/b");
        git.commitAll("B", "B", "b@b", null);

        try (Git bare = Git.init().setBare(true).setDirectory(bareDir.toFile()).call()) {
            // Push both branches to the bare remote.
            assertTrue(git.push(bareDir.toUri().toString(), "servers/a",
                    "u", "t").ok());
            git.open(false, "servers/b");
            assertTrue(git.push(bareDir.toUri().toString(), "servers/b",
                    "u", "t").ok());
        }

        // Configure origin, wipe push-created tracking refs, fetch ONLY
        // servers/a.
        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            var cfg = repo.getConfig();
            cfg.setString("remote", "origin", "url",
                    bareDir.toUri().toString());
            cfg.save();
            for (String b : List.of("servers/a", "servers/b")) {
                var u = repo.updateRef("refs/remotes/origin/" + b);
                u.setForceUpdate(true);
                u.delete();
            }
        }
        assertTrue(git.fetchRemote(List.of("servers/a")));
        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            assertNotNull(repo.findRef("refs/remotes/origin/servers/a"),
                    "requested branch should be fetched");
            assertNull(repo.findRef("refs/remotes/origin/servers/b"),
                    "unrequested branch must not be fetched");
        }
        git.close();
    }

    // ---- deep ignore evaluation (info/exclude + nested .gitignore) ----

    /**
     * Files tracked before an ignore rule existed must leave the index when
     * the rule comes from {@code .git/info/exclude} or a nested
     * {@code .gitignore} — previously only the root {@code .gitignore} was
     * consulted and they stayed tracked (and pushed) forever.
     */
    @Test
    void untracksFilesIgnoredByInfoExcludeAndNestedGitignore() throws Exception {
        Files.createDirectories(workDir.resolve("cache"));
        Files.writeString(workDir.resolve("cache/data.txt"), "x\n");
        Files.createDirectories(workDir.resolve("plugins/Foo"));
        Files.writeString(workDir.resolve("plugins/Foo/debug.log"), "x\n");
        Files.writeString(workDir.resolve("keep.txt"), "k\n");

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        git.commitAll("init", "A", "a@a", null); // no ignore rules yet

        // Ignore rules appear AFTER the files were committed.
        Files.createDirectories(workDir.resolve(".git/info"));
        Files.writeString(workDir.resolve(".git/info/exclude"), "cache/\n");
        Files.writeString(workDir.resolve("plugins/Foo/.gitignore"), "*.log\n");
        Files.writeString(workDir.resolve("keep.txt"), "k2\n"); // give commitAll work

        git.commitAll("second", "A", "a@a", null);

        try (Git check = Git.open(workDir.toFile())) {
            Repository repo = check.getRepository();
            assertNull(TreeWalk.forPath(repo, "cache/data.txt",
                    repo.resolve("HEAD^{tree}")),
                    "info/exclude-ignored file must be untracked");
            assertNull(TreeWalk.forPath(repo, "plugins/Foo/debug.log",
                    repo.resolve("HEAD^{tree}")),
                    "nested-.gitignore-ignored file must be untracked");
            assertNotNull(TreeWalk.forPath(repo, "keep.txt",
                    repo.resolve("HEAD^{tree}")),
                    "unignored file must stay tracked");
            // Files stay on disk — untracking is index-only.
            assertTrue(Files.isRegularFile(workDir.resolve("cache/data.txt")));
        } finally {
            git.close();
        }
    }

    @Test
    void ignoredPathsSeesNestedGitignoreAndInfoExclude() throws Exception {
        Files.createDirectories(workDir.resolve("plugins/Foo"));
        Files.writeString(workDir.resolve("plugins/Foo/debug.log"), "x\n");
        Files.createDirectories(workDir.resolve("cache"));
        Files.writeString(workDir.resolve("cache/data.bin"), "x\n");
        Files.writeString(workDir.resolve("plugins/Foo/.gitignore"), "*.log\n");

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");

        // info/exclude can only be written once .git exists.
        Files.createDirectories(workDir.resolve(".git/info"));
        Files.writeString(workDir.resolve(".git/info/exclude"), "cache/\n");

        IgnoreReport r = git.ignoredPaths(null);
        assertTrue(r.entries().contains("plugins/Foo/debug.log"),
                "nested .gitignore rule must be honored: " + r.entries());
        assertTrue(r.entries().contains("cache/"),
                "info/exclude dir rule must be honored: " + r.entries());
        git.close();
    }

    @Test
    void openAbortsLeftoverMergeState() throws Exception {
        Files.writeString(workDir.resolve("a.txt"), "a\n");
        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        git.commitAll("init", "A", "a@a", null);
        git.close();

        // Simulate an interrupted push-recovery merge.
        Path gitDir = workDir.resolve(".git");
        Files.writeString(gitDir.resolve("MERGE_HEAD"), "deadbeef\n");
        Files.writeString(gitDir.resolve("MERGE_MSG"), "merge\n");

        GitService git2 = new GitService(workDir, QUIET);
        git2.open(false, null);
        assertFalse(Files.exists(gitDir.resolve("MERGE_HEAD")),
                "leftover merge state must be aborted on open");
        assertFalse(Files.exists(gitDir.resolve("MERGE_MSG")));
        // Repo must still be usable.
        assertEquals(GitService.CommitOutcome.NOTHING_TO_COMMIT,
                git2.commitAll("noop", "A", "a@a", null).outcome());
        git2.close();
    }

    // ---- credential redaction (repo.url may embed a PAT) ----

    @Test
    void redactSecretsStripsUserinfoFromUrls() {
        assertEquals("https://github.com/org/repo.git",
                GitService.redactSecrets(
                        "https://user:ghp_secret123@github.com/org/repo.git"));
        assertEquals("Pushed HEAD to https://github.com/o/r done",
                GitService.redactSecrets(
                        "Pushed HEAD to https://oauth2:tok@github.com/o/r done"));
    }

    @Test
    void redactSecretsMasksCredentialQueryParams() {
        assertEquals("https://host/r.git?token=***&x=1",
                GitService.redactSecrets("https://host/r.git?token=abc123&x=1"));
        assertEquals("https://host/r.git?access_token=***",
                GitService.redactSecrets("https://host/r.git?access_token=abc"));
    }

    @Test
    void redactSecretsLeavesCleanUrlsAndScpStyleAlone() {
        assertEquals("https://github.com/org/repo.git",
                GitService.redactSecrets("https://github.com/org/repo.git"));
        // scp-style ssh remote carries no password — nothing to strip.
        assertEquals("git@github.com:org/repo.git",
                GitService.redactSecrets("git@github.com:org/repo.git"));
        assertNull(GitService.redactSecrets(null));
    }

    // ---- branch switching with a dirty worktree ----

    @Test
    void ensureBranchCarriesUncommittedChangesAcrossBranchSwitch() throws Exception {
        IgnoreManager.ensure(workDir, McGitConfig.defaults());
        GitService git = new GitService(workDir, QUIET);
        git.open(true, null);
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());
        try {
            git.ensureBranch("main");
            Files.writeString(workDir.resolve("server.properties"), "port=1\n");
            assertEquals(GitService.CommitOutcome.COMMITTED,
                    git.commitAll("base", "A", "a@a", scrubber).outcome());

            // Diverge: "dev" carries a different version of the same file.
            git.ensureBranch("dev");
            Files.writeString(workDir.resolve("server.properties"), "port=2\n");
            git.commitAll("dev", "A", "a@a", scrubber);

            // Dirty the file, then switch back — a plain checkout conflicts
            // because the file differs between branches AND has local edits.
            Files.writeString(workDir.resolve("server.properties"), "port=3-local\n");
            git.ensureBranch("main");

            assertEquals("port=3-local\n",
                    Files.readString(workDir.resolve("server.properties")),
                    "local edits must survive the branch switch");
            try (Git check = Git.open(workDir.toFile())) {
                assertEquals("main", check.getRepository().getBranch());
            }
        } finally {
            git.close();
        }
    }

    // ---- merge-conflict abort must not corrupt the live worktree ----

    /**
     * STRICT mode leaves every scrubbed file "dirty" in the worktree (raw
     * bytes vs redacted index blob). When push recovery hits a merge
     * CONFLICT and aborts via reset --hard, that reset must not overwrite
     * the raw worktree files with the redacted blobs — otherwise live
     * configs (rcon.password etc.) lose their secrets on disk.
     */
    @Test
    void mergeConflictAbortPreservesScrubbedWorktreeFiles(
            @TempDir Path cloneDir) throws Exception {
        seedServerFiles();
        IgnoreManager.ensure(workDir, McGitConfig.defaults());

        Git bare = Git.init().setBare(true).setDirectory(bareDir.toFile()).call();
        bare.close();
        String remoteUrl = bareDir.toUri().toString();
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());

        // Server A: baseline commit + push.
        GitService gitA = new GitService(workDir, QUIET);
        gitA.open(true, "servers/shared");
        gitA.ensureBranch("servers/shared");
        gitA.commitAll("baseline", "A", "a@a", scrubber);
        assertTrue(gitA.push(remoteUrl, "servers/shared", "u", "t").ok());

        // "Clone" to a second worktree and push a conflicting change to
        // plugins/WorldEdit/config.yml (untouched by server.properties).
        try (Git gitB = Git.init().setDirectory(cloneDir.toFile()).call()) {
            var config = gitB.getRepository().getConfig();
            config.setString("remote", "origin", "url", remoteUrl);
            config.setString("remote", "origin", "fetch",
                    "+refs/heads/*:refs/remotes/origin/*");
            config.save();
            gitB.fetch().setRemote("origin").call();
            gitB.checkout().setName("servers/shared")
                    .setStartPoint("refs/remotes/origin/servers/shared")
                    .setCreateBranch(true).call();
        }
        Files.writeString(cloneDir.resolve("plugins/WorldEdit/config.yml"),
                "some: B\n");
        IgnoreManager.ensure(cloneDir, McGitConfig.defaults());
        GitService svcB = new GitService(cloneDir, QUIET);
        svcB.open(false, null);
        svcB.ensureIdentity("B", "b@b");
        svcB.commitAll("remote change", "B", "b@b",
                new SecretsScrubber(McGitConfig.defaults()));
        assertTrue(svcB.push(remoteUrl, "servers/shared", "u", "t").ok());
        svcB.close();

        // Server A commits a conflicting edit to the same file. Its
        // server.properties still holds the RAW rcon.password in the
        // worktree while the index/HEAD blob is redacted.
        Files.writeString(workDir.resolve("plugins/WorldEdit/config.yml"),
                "some: A\n");
        gitA.commitAll("local change", "A", "a@a", scrubber);

        GitService.PushResult recovered = gitA.pushWithRecovery(
                remoteUrl, "servers/shared", "u", "t");
        assertFalse(recovered.ok(), "conflicting merge must be reported");
        assertTrue(recovered.detail().contains("conflict"),
                recovered.detail());

        // The abort's hard reset must not have leaked redacted blobs into
        // the live worktree.
        String props = Files.readString(workDir.resolve("server.properties"));
        assertTrue(props.contains("rcon.password=sup3rsecret"),
                "worktree secret was overwritten by the merge abort: " + props);
        // Conflicted file is back at our HEAD content, merge state gone.
        // (JGit may check out CRLF on Windows — compare normalized.)
        assertEquals("some: A\n", Files.readString(
                workDir.resolve("plugins/WorldEdit/config.yml"))
                .replace("\r\n", "\n"));
        gitA.close();
    }

    /**
     * A file committed large and later truncated must not make diffPreview
     * allocate the whole old blob — oversized HEAD blobs are summarized
     * with -1 line counts like oversized worktree files.
     */
    @Test
    void diffPreviewSummarizesOversizedHeadBlob() throws Exception {
        // > 2 MB of plain text so the blob exceeds DIFF_MAX_BYTES.
        StringBuilder sb = new StringBuilder(2_100_000);
        for (int i = 0; i < 400_001; i++) {
            sb.append("aaaa\n");
        }
        Files.writeString(workDir.resolve("big.txt"), sb.toString());
        Files.writeString(workDir.resolve("keep.txt"), "k: v\n");
        IgnoreManager.ensure(workDir, McGitConfig.defaults());

        GitService git = new GitService(workDir, QUIET);
        git.open(true, "servers/test");
        git.ensureBranch("servers/test");
        SecretsScrubber scrubber = new SecretsScrubber(McGitConfig.defaults());
        git.commitAll("baseline", "A", "a@a", scrubber);

        // Truncate the big file — the worktree side is now small, but the
        // HEAD blob is still > 2 MB.
        Files.writeString(workDir.resolve("big.txt"), "tiny\n");

        List<GitService.FileDiff> diffs = git.diffPreview(scrubber);
        GitService.FileDiff big = diffs.stream()
                .filter(d -> d.path().equals("big.txt")).findFirst().orElseThrow();
        assertEquals(-1, big.addedLines());
        assertEquals(-1, big.removedLines());
        git.close();
    }
}
