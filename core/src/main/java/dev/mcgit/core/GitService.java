package dev.mcgit.core;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.JGitInternalException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.ReflogEntry;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevTag;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.diff.EditList;
import org.eclipse.jgit.diff.HistogramDiff;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.ignore.IgnoreNode;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Thin wrapper around JGit scoped to a single working tree (the server root).
 *
 * <p>All methods are blocking — callers must invoke them from McGit's dedicated
 * git executor thread, never from a platform main thread.
 */
public final class GitService implements Closeable {

    /** Tree object id of an empty tree; used to detect "nothing to commit" on unborn HEAD. */
    private static final ObjectId EMPTY_TREE = ObjectId.fromString("4b825dc642cb6eb9a060e54bf8d69288fbee4904");

    /**
     * Directories skipped by the locked-file diagnostic scan — heavy runtime
     * dirs that are gitignored anyway, so {@code git add} never reads them.
     */
    private static final Set<String> SCAN_SKIP_DIRS = Set.of(
            ".git", "logs", "cache", "libraries", "versions", ".paper",
            "crash-reports", "bundler");

    private final Path workDir;
    private final McGitLogger log;
    private Git git;

    /** Secret-container paths already warned about committing unscrubbed. */
    private final Set<String> unscannedSecretWarnings =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Paths already warned about exceeding the secret-scrub size limit. */
    private final Set<String> oversizedScrubWarnings =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Files larger than this are committed unscrubbed (with a warning) rather
     * than read fully into memory — a giant {@code .yml} would otherwise
     * spike the heap several-fold during scrubbing.
     */
    private static final long SCRUB_MAX_FILE_BYTES = 32L * 1024 * 1024;

    public GitService(Path workDir, McGitLogger log) {
        this.workDir = java.util.Objects.requireNonNull(workDir, "workDir");
        this.log = log;
    }

    /**
     * Opens the repository at {@link #workDir}, creating it if
     * {@code createIfMissing} is true. {@code initialBranch} is only used when
     * initializing a brand-new repository.
     */
    public synchronized void open(boolean createIfMissing, String initialBranch) throws Exception {
        if (git != null) {
            return;
        }
        if (Files.isDirectory(workDir.resolve(".git"))) {
            git = Git.open(workDir.toFile());
            log.debug("Opened existing git repository at " + workDir);
        } else if (createIfMissing) {
            Files.createDirectories(workDir);
            git = Git.init().setDirectory(workDir.toFile()).call();
            // Point unborn HEAD at the desired initial branch. JGit's
            // RefUpdate API rejects symref changes on unborn HEAD, so write
            // the HEAD file directly (safe: no commits exist yet).
            String initial = initialBranch != null ? initialBranch : "main";
            Files.writeString(workDir.resolve(".git").resolve("HEAD"),
                    "ref: " + Constants.R_HEADS + initial + "\n");
            log.info("Initialized new git repository at " + workDir + " [" + initial + "]");
        } else {
            throw new IOException("No git repository found at " + workDir);
        }
        clearStaleLocks();
        abortStaleMerge();
    }

    /**
     * Removes leftover merge state ({@code MERGE_HEAD} &amp; friends). A merge
     * can only be started by {@link #pushWithRecovery}'s fetch+merge — if the
     * git thread was interrupted mid-merge (e.g. shutdown timeout) the state
     * survives, and the next {@code git.commit()} would silently produce a
     * merge commit or fail on unmerged paths. Same handling as the conflict
     * path: hard reset + delete merge files.
     */
    private void abortStaleMerge() {
        if (!Files.exists(workDir.resolve(".git").resolve("MERGE_HEAD"))) {
            return;
        }
        log.warn("Found leftover merge state in .git — aborting merge "
                + "(interrupted push recovery?)");
        abortMerge();
    }

    /**
     * Removes leftover {@code *.lock} files under {@code .git}. If the server
     * was stopped (or the git thread killed) mid-operation, JGit leaves lock
     * files behind and every subsequent operation fails with "cannot lock".
     * Runs on the single git thread before any repository work, so deleting
     * them is safe — this plugin is the sole user of the repository.
     */
    private void clearStaleLocks() {
        Path gitDir = workDir.resolve(".git");
        if (!Files.isDirectory(gitDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(gitDir)) {
            walk.filter(p -> p.getFileName().toString().endsWith(".lock"))
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                            log.debug("Removed stale lock " + p.getFileName());
                        } catch (IOException ignored) {
                            // Best effort — JGit will report the lock if it persists.
                        }
                    });
        } catch (IOException e) {
            log.warn("Could not scan for stale git locks: " + e.getMessage());
        }
    }

    public boolean isOpen() {
        return git != null;
    }

    /**
     * Ensures the local branch {@code branch} exists and is checked out.
     * Must be called before staging so commits land on the right branch.
     */
    public void ensureBranch(String branch) throws Exception {
        Repository repo = git.getRepository();
        String fullRef = Constants.R_HEADS + branch;

        if (repo.exactRef(fullRef) == null) {
            ObjectId head = repo.resolve(Constants.HEAD);
            if (head != null) {
                // Branch doesn't exist yet: create it at current HEAD.
                git.branchCreate().setName(branch).call();
                log.debug("Created branch " + branch);
            }
            // If HEAD is unborn (fresh repo), HEAD is already symbolic to the
            // initial branch chosen at init time — nothing else to do.
        }

        if (!branch.equals(repo.getBranch())) {
            try {
                git.checkout().setName(branch).call();
            } catch (org.eclipse.jgit.api.errors.CheckoutConflictException e) {
                checkoutCarryingLocalChanges(branch, e);
            }
            log.debug("Checked out branch " + branch);
        }
    }

    /**
     * Fallback for {@link #ensureBranch} when a plain checkout is refused:
     * the worktree holds uncommitted changes in files that also differ
     * between branches (runtime-rewritten configs like
     * {@code server.properties}). A forced checkout alone would silently
     * drop those edits, so the conflicting files are snapshotted first and
     * written back afterwards — the backup then commits the CURRENT
     * worktree content onto the target branch, exactly what a same-branch
     * backup would have produced.
     */
    private void checkoutCarryingLocalChanges(String branch,
            org.eclipse.jgit.api.errors.CheckoutConflictException conflict)
            throws Exception {
        List<String> paths = conflict.getConflictingPaths();
        Map<String, byte[]> saved = new LinkedHashMap<>();
        List<String> skipped = new ArrayList<>();
        for (String rel : paths == null ? List.<String>of() : paths) {
            Path f = workDir.resolve(rel).normalize();
            if (!f.startsWith(workDir) || !Files.isRegularFile(f)) {
                skipped.add(rel);
                continue;
            }
            try {
                saved.put(rel, Files.readAllBytes(f));
            } catch (IOException e) {
                skipped.add(rel);
            }
        }
        git.checkout().setName(branch).setForced(true).call();
        for (Map.Entry<String, byte[]> e : saved.entrySet()) {
            Path f = workDir.resolve(e.getKey()).normalize();
            if (f.getParent() != null) {
                Files.createDirectories(f.getParent());
            }
            Files.write(f, e.getValue());
        }
        if (!skipped.isEmpty()) {
            log.warn("Branch switch to " + branch + " could not preserve "
                    + "non-file conflicting paths: " + skipped);
        }
        log.info("Checked out " + branch + " carrying " + saved.size()
                + " locally-modified file(s) across the branch switch");
    }

    /**
     * Ensures {@code user.name}/{@code user.email} are set in the local repo
     * config — required by JGit merge commits (which don't take an explicit
     * identity). Stored in .git/config only; never pushed.
     */
    public void ensureIdentity(String name, String email) throws IOException {
        StoredConfig config = git.getRepository().getConfig();
        boolean nameOk = name.equals(config.getString("user", null, "name"));
        boolean emailOk = email.equals(config.getString("user", null, "email"));
        if (!nameOk || !emailOk) {
            config.setString("user", null, "name", name);
            config.setString("user", null, "email", email);
            config.save();
        }
    }

    public enum CommitOutcome {
        COMMITTED,
        NOTHING_TO_COMMIT
    }

    public record CommitResult(CommitOutcome outcome, String commitId) {
        static CommitResult nothing() {
            return new CommitResult(CommitOutcome.NOTHING_TO_COMMIT, null);
        }
        static CommitResult committed(String id) {
            return new CommitResult(CommitOutcome.COMMITTED, id);
        }
    }

    /**
     * Stages every non-ignored file, applies secret scrubbing to the index
     * (working tree untouched), and commits if the tree differs from HEAD.
     */
    public CommitResult commitAll(String message, String authorName, String authorEmail,
                                  SecretsScrubber scrubber) throws Exception {
        return commitAll(message, authorName, authorEmail, scrubber, null);
    }

    /**
     * As {@link #commitAll(String, String, String, SecretsScrubber)} but emits
     * {@link BackupPhase#COMMITTING} on {@code phaseListener} just before the
     * commit object is created (staging + scrub already happened by then).
     */
    public CommitResult commitAll(String message, String authorName, String authorEmail,
                                  SecretsScrubber scrubber,
                                  java.util.function.Consumer<BackupPhase> phaseListener)
            throws Exception {
        return commitAll(message, authorName, authorEmail, scrubber, phaseListener, null);
    }

    /**
     * As {@link #commitAll(String, String, String, SecretsScrubber,
     * java.util.function.Consumer)} but stages only {@code pathPatterns}
     * (git pathspecs relative to the worktree root) instead of everything.
     * Other worktree changes stay uncommitted — standard partial-commit
     * semantics. {@code null}/empty stages everything.
     */
    public CommitResult commitAll(String message, String authorName, String authorEmail,
                                  SecretsScrubber scrubber,
                                  java.util.function.Consumer<BackupPhase> phaseListener,
                                  List<String> pathPatterns) throws Exception {
        long start = System.nanoTime();
        // Stage everything not excluded by .gitignore. On Windows another
        // process (antivirus, indexer, the server itself) can briefly lock a
        // file — JGit surfaces that as JGitInternalException wrapping an
        // IOException — so retry a few times before giving up.
        stageAllWithRetry(pathPatterns);

        Repository repo = git.getRepository();
        int untracked = untrackIgnoredFiles(repo, pathPatterns);
        if (untracked > 0) {
            log.info("Untracked " + untracked + " file(s) now covered by .gitignore"
                    + " (kept on disk, removed from commits)");
        }

        if (scrubber != null && scrubber.isActive()) {
            applyScrub(repo, scrubber, pathPatterns);
        }

        ObjectId headTree = repo.resolve(Constants.HEAD + "^{tree}");
        ObjectId newTree;
        try (ObjectInserter inserter = repo.newObjectInserter()) {
            newTree = repo.readDirCache().writeTree(inserter);
            inserter.flush();
        }

        if (newTree.equals(headTree != null ? headTree : EMPTY_TREE)) {
            return CommitResult.nothing();
        }

        PersonIdent ident = new PersonIdent(authorName, authorEmail);
        if (phaseListener != null) {
            phaseListener.accept(BackupPhase.COMMITTING);
        }
        RevCommit commit = git.commit()
                .setMessage(message)
                .setAuthor(ident)
                .setCommitter(ident)
                .call();

        long ms = (System.nanoTime() - start) / 1_000_000;
        log.info("Committed " + commit.name().substring(0, 7) + " — " + firstLine(message)
                + " (" + ms + "ms)");
        return CommitResult.committed(commit.name());
    }

    /**
     * {@code git add .} with retries for transient file locks (Windows
     * antivirus/indexer races). After the final attempt, scans the worktree
     * for an unreadable file so the error names the culprit.
     */
    private void stageAllWithRetry() throws Exception {
        stageAllWithRetry(null);
    }

    private void stageAllWithRetry(List<String> pathPatterns) throws Exception {
        JGitInternalException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                if (pathPatterns == null || pathPatterns.isEmpty()) {
                    git.add().addFilepattern(".").call();
                } else {
                    var add = git.add();
                    for (String pattern : pathPatterns) {
                        add.addFilepattern(pattern);
                    }
                    add.call();
                }
                return;
            } catch (JGitInternalException e) {
                last = e;
                if (attempt < 3) {
                    log.warn("git add failed (attempt " + attempt
                            + "/3) — possibly a locked file, retrying…");
                    Thread.sleep(600);
                }
            }
        }
        String locked = findUnreadableFile();
        String hint = locked != null
                ? " Locked file: " + locked + "."
                : "";
        throw new IOException(
                "git add failed — a file appears to be locked by another process."
                        + hint + " On Windows this is usually antivirus/Defender,"
                        + " OneDrive/sync software, or another program holding the"
                        + " file open; close it and retry, or exclude the file via"
                        + " ignore.extra-patterns in mcgit.yml.",
                last);
    }

    /**
     * Best-effort scan for a worktree file that cannot be opened for reading.
     * Skips heavy gitignored dirs and {@code *.jar} files (never staged anyway).
     * Only runs on the failure path.
     */
    private String findUnreadableFile() {
        try (Stream<Path> walk = Files.walk(workDir)) {
            return walk
                    .filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .filter(p -> {
                        for (Path part : workDir.relativize(p)) {
                            String name = part.toString().toLowerCase(Locale.ROOT);
                            if (SCAN_SKIP_DIRS.contains(name)
                                    || name.startsWith("world")) {
                                return false;
                            }
                        }
                        return true;
                    })
                    .filter(p -> {
                        // Must actually READ the file — Windows byte-range
                        // locks fail on read, not on open. A small bounded
                        // read is enough to trigger the lock check; reading
                        // the whole file would allocate its full size.
                        try (InputStream in = Files.newInputStream(p)) {
                            in.read(new byte[8192]);
                            return false;
                        } catch (IOException e) {
                            return true;
                        }
                    })
                    .findFirst()
                    .map(p -> workDir.relativize(p).toString())
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** Reads a worktree file, retrying briefly on transient locks. */
    private static byte[] readWithRetry(Path file) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try (InputStream in = Files.newInputStream(file)) {
                return in.readAllBytes();
            } catch (IOException e) {
                last = e;
                if (attempt < 3) {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw last;
    }

    /**
     * Removes index entries that match {@code .gitignore} rules.
     *
     * <p>{@code .gitignore} only applies to <em>untracked</em> files — once
     * {@code libraries/}, {@code server.jar} etc. were committed they stay in
     * the index forever and keep being committed and pushed. This drops them
     * from the index (worktree untouched, like {@code git rm --cached}) so the
     * next commit records the deletion and they stop being uploaded.
     *
     * @return number of index entries removed
     */
    private int untrackIgnoredFiles(Repository repo, List<String> scope)
            throws IOException {
        IgnoreScopes scopes = new IgnoreScopes();
        DirCache dc = repo.readDirCache();
        List<String> toRemove = new ArrayList<>();
        for (int i = 0; i < dc.getEntryCount(); i++) {
            String path = dc.getEntry(i).getPathString();
            // Scoped commits must not touch index entries outside the scope.
            if (inScope(path, scope)
                    && scopes.ignoredDeep(path, false) == IgnoreNode.MatchResult.IGNORED) {
                toRemove.add(path);
            }
        }
        if (toRemove.isEmpty()) {
            return 0;
        }

        DirCache locked = repo.lockDirCache();
        try {
            DirCacheEditor editor = locked.editor();
            for (String path : toRemove) {
                editor.add(new DirCacheEditor.DeletePath(path));
            }
            editor.finish();
            locked.write();
            if (!locked.commit()) {
                throw new IOException("Failed to write git index after untracking ignored files");
            }
        } finally {
            locked.unlock();
        }
        return toRemove.size();
    }

    /**
     * Lazily-parsed, per-directory ignore rules for deep {@code .gitignore}
     * evaluation — nested {@code .gitignore} files and {@code .git/info/exclude}
     * in addition to the root {@code .gitignore}. Scopes are evaluated
     * deepest-first (a decisive match in a deeper file wins), and parent
     * directories are checked before the path itself because git cannot
     * re-include a file under an excluded directory.
     */
    private final class IgnoreScopes {
        private final Map<String, List<IgnoreNode>> cache = new HashMap<>();
        private boolean anyRules;

        /**
         * Ignore nodes for a repo-relative dir ({@code ""} = root), highest
         * precedence first. Root carries up to two nodes: {@code .gitignore}
         * then {@code .git/info/exclude} (lower precedence, evaluated last).
         */
        List<IgnoreNode> nodesFor(String dir) throws IOException {
            List<IgnoreNode> nodes = cache.get(dir);
            if (nodes != null) {
                return nodes;
            }
            nodes = new ArrayList<>();
            Path gitignore = dir.isEmpty()
                    ? workDir.resolve(".gitignore")
                    : workDir.resolve(dir).resolve(".gitignore");
            if (Files.isRegularFile(gitignore)) {
                nodes.add(parseIgnore(gitignore));
            }
            if (dir.isEmpty()) {
                Path exclude = workDir.resolve(".git").resolve("info").resolve("exclude");
                if (Files.isRegularFile(exclude)) {
                    nodes.add(parseIgnore(exclude));
                }
            }
            if (!nodes.isEmpty()) {
                anyRules = true;
            }
            cache.put(dir, nodes);
            return nodes;
        }

        /**
         * Deepest-first ignore check across every applicable scope. Returns
         * {@link IgnoreNode.MatchResult#IGNORED}, {@code NOT_IGNORED}, or
         * {@code null} when no rule matched decisively.
         */
        IgnoreNode.MatchResult ignoredDeep(String path, boolean isDir)
                throws IOException {
            // Parent dirs first — an excluded directory ignores everything
            // beneath it regardless of deeper negations.
            String p = path;
            for (;;) {
                int idx = p.lastIndexOf('/');
                if (idx < 0) {
                    break;
                }
                p = p.substring(0, idx);
                if (ignoredDeep(p, true) == IgnoreNode.MatchResult.IGNORED) {
                    return IgnoreNode.MatchResult.IGNORED;
                }
            }
            String dir = parentDir(path);
            for (;;) {
                for (IgnoreNode node : nodesFor(dir)) {
                    String rel = dir.isEmpty() ? path : path.substring(dir.length() + 1);
                    IgnoreNode.MatchResult r = decisiveInNode(node, rel, isDir);
                    if (r != null) {
                        return r;
                    }
                }
                if (dir.isEmpty()) {
                    return null;
                }
                dir = parentDir(dir);
            }
        }

        /** True once any ignore file (root, nested, or info/exclude) was seen. */
        boolean anyRules() {
            return anyRules;
        }

        /** Repo-relative parent dir of {@code path}, {@code ""} at top level. */
        private static String parentDir(String path) {
            int idx = path.lastIndexOf('/');
            return idx < 0 ? "" : path.substring(0, idx);
        }

        private static IgnoreNode parseIgnore(Path file) throws IOException {
            IgnoreNode node = new IgnoreNode();
            try (InputStream in = Files.newInputStream(file)) {
                node.parse(in);
            }
            return node;
        }

        /**
         * Evaluates {@code path} (relative to the node's base dir) plus its
         * ancestors within that scope. Returns the decisive result, or
         * {@code null} when nothing matched — CHECK_PARENT with no ignored
         * ancestor counts as no match.
         */
        private static IgnoreNode.MatchResult decisiveInNode(
                IgnoreNode node, String path, boolean isDir) {
            IgnoreNode.MatchResult r = node.isIgnored(path, isDir);
            if (r == IgnoreNode.MatchResult.IGNORED
                    || r == IgnoreNode.MatchResult.NOT_IGNORED) {
                return r;
            }
            int idx = path.indexOf('/');
            while (idx >= 0) {
                IgnoreNode.MatchResult dr =
                        node.isIgnored(path.substring(0, idx), true);
                if (dr == IgnoreNode.MatchResult.IGNORED) {
                    return IgnoreNode.MatchResult.IGNORED;
                }
                idx = path.indexOf('/', idx + 1);
            }
            return null;
        }
    }

    /**
     * Whether {@code path} is ignored, checking the file itself and every
     * ancestor directory — dir-only patterns like {@code libraries/} ignore
     * all descendants, which a single-path check would miss.
     */
    private static boolean isIgnored(IgnoreNode node, String path) {
        return isIgnored(node, path, false);
    }

    /**
     * As {@link #isIgnored(IgnoreNode, String)} but evaluates the path itself
     * with the correct file/dir flag — dir-only patterns like {@code world&#42;/}
     * only match when {@code isDir} is true.
     */
    private static boolean isIgnored(IgnoreNode node, String path, boolean isDir) {
        if (node.isIgnored(path, isDir) == IgnoreNode.MatchResult.IGNORED) {
            return true;
        }
        int idx = path.indexOf('/');
        while (idx >= 0) {
            String dir = path.substring(0, idx);
            if (node.isIgnored(dir, true) == IgnoreNode.MatchResult.IGNORED) {
                return true;
            }
            idx = path.indexOf('/', idx + 1);
        }
        return false;
    }

    /**
     * Whether an index/worktree path falls inside a commit scope. A
     * {@code null}/empty scope matches everything; otherwise the path must
     * equal a scope entry or sit beneath it as a directory.
     */
    static boolean inScope(String path, List<String> scope) {
        if (scope == null || scope.isEmpty()) {
            return true;
        }
        for (String p : scope) {
            if (path.equals(p) || path.startsWith(p + "/")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rewrites staged blobs for secret-looking files with redacted content.
     * Operates purely on the git index — files on disk are never touched.
     * With a non-empty {@code scope} only matching index entries are
     * rewritten: scrubbing reads the <em>current worktree</em> file, so
     * touching out-of-scope entries would leak unrelated worktree edits
     * into a path-scoped commit.
     */
    private void applyScrub(Repository repo, SecretsScrubber scrubber,
                            List<String> scope) throws IOException {
        int redactionsBefore = scrubber.redactionCount();
        int redactedFiles = 0;
        DirCache dc = repo.lockDirCache();
        try {
            boolean dirty = false;
            // One inserter for the whole pass — a fresh one per file meant a
            // separate flush per secret file.
            try (ObjectInserter inserter = repo.newObjectInserter()) {
                for (int i = 0; i < dc.getEntryCount(); i++) {
                    DirCacheEntry entry = dc.getEntry(i);
                    String path = entry.getPathString();
                    if (!inScope(path, scope) || !scrubber.appliesTo(path)) {
                        continue;
                    }
                    Path file = workDir.resolve(path);
                    if (!Files.isRegularFile(file)) {
                        continue;
                    }
                    // Oversized files can't be scrubbed in memory — commit
                    // them verbatim (same as binary content) but warn once.
                    long size = -1;
                    try {
                        size = Files.size(file);
                    } catch (IOException ignored) {
                    }
                    if (size > SCRUB_MAX_FILE_BYTES) {
                        if (oversizedScrubWarnings.add(path)) {
                            log.warn(path + " exceeds the secret-scrub size"
                                    + " limit (32 MB) — committing it"
                                    + " unscrubbed. Review or exclude it.");
                        }
                        continue;
                    }
                    byte[] original;
                    try {
                        original = readWithRetry(file);
                    } catch (IOException e) {
                        throw new IOException("Cannot read " + path
                                + " for secret scrubbing — file may be locked"
                                + " by another process: " + e.getMessage(), e);
                    }
                    byte[] scrubbed = scrubber.scrub(path, original);
                    if (scrubbed == original) {
                        // Secret-container files the scrubber cannot parse
                        // (multi-line .key/.pem/etc. with no key:value lines
                        // and no PEM armor) are committed verbatim — warn
                        // once per path so the gap isn't silent.
                        if (original.length > 0 && scrubber.isSecretContainer(path)
                                && unscannedSecretWarnings.add(path)) {
                            log.warn("Committed " + path + " without redaction —"
                                    + " secret-container file has no recognizable"
                                    + " key:value assignments or PEM private-key"
                                    + " block. Review it, or set secrets.mode: raw"
                                    + " deliberately if it is safe to store.");
                        }
                        continue;
                    }
                    ObjectId blobId = inserter.insert(Constants.OBJ_BLOB, scrubbed);
                    entry.setObjectId(blobId);
                    dirty = true;
                    redactedFiles++;
                }
                if (dirty) {
                    inserter.flush();
                }
            }
            if (dirty) {
                dc.write();
                if (!dc.commit()) {
                    throw new IOException("Failed to write git index after scrubbing");
                }
            }
        } finally {
            dc.unlock();
        }
        int redacted = scrubber.redactionCount() - redactionsBefore;
        if (redacted > 0) {
            log.info("Secret scrubber redacted " + redacted + " value(s)"
                    + " across " + redactedFiles + " file(s) for this commit");
        }
    }

    public record PushResult(boolean ok, String detail) {
        static PushResult success() {
            return new PushResult(true, null);
        }
        static PushResult failure(String detail) {
            return new PushResult(false, detail);
        }
    }

    /**
     * Pushes HEAD to {@code refs/heads/<branch>} on the remote identified by
     * {@code remoteUrl}. Ensures {@code origin} points at the configured URL.
     * The token is used only in-memory via the credentials provider and is
     * never written to {@code .git/config}.
     */
    public PushResult push(String remoteUrl, String branch, String username, String token)
            throws Exception {
        ensureRemote(remoteUrl);

        CredentialsProvider credentials = new UsernamePasswordCredentialsProvider(username, token);
        RefSpec refSpec = new RefSpec("HEAD:refs/heads/" + branch);

        long start = System.nanoTime();
        try {
            Iterable<org.eclipse.jgit.transport.PushResult> results = git.push()
                    .setCredentialsProvider(credentials)
                    .setRemote("origin")
                    .setRefSpecs(refSpec)
                    .call();

            List<String> problems = new ArrayList<>();
            for (org.eclipse.jgit.transport.PushResult result : results) {
                for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                    RemoteRefUpdate.Status status = update.getStatus();
                    if (status != RemoteRefUpdate.Status.OK
                            && status != RemoteRefUpdate.Status.UP_TO_DATE) {
                        problems.add(update.getRemoteName() + ": " + status);
                    }
                }
            }
            if (!problems.isEmpty()) {
                return PushResult.failure(String.join(", ", problems));
            }
            long ms = (System.nanoTime() - start) / 1_000_000;
            log.info("Pushed HEAD to " + redactSecrets(remoteUrl)
                    + " [" + branch + "] (" + ms + "ms)");
            lastPushAt = System.currentTimeMillis();
            return PushResult.success();
        } catch (GitAPIException e) {
            // Authentication and network failures surface here (often wrapped
            // TransportExceptions). The message never contains the token —
            // credentials go through the provider, not the URL.
            return PushResult.failure(
                    "push failed: " + abbreviate(redactSecrets(e.getMessage())));
        }
    }

    /**
     * Push with automatic recovery: if the push is rejected (typically
     * non-fast-forward because the remote branch moved), fetches the remote,
     * merges {@code origin/<branch>} into HEAD, and retries once.
     *
     * <p>Merge conflicts are reported rather than auto-resolved — for config
     * backups they are rare and should be resolved deliberately.
     */
    public PushResult pushWithRecovery(String remoteUrl, String branch,
                                       String username, String token) throws Exception {
        PushResult result = push(remoteUrl, branch, username, token);
        if (result.ok()) {
            return result;
        }

        log.warn("Push failed (" + result.detail() + ") — attempting fetch+merge recovery");
        try {
            ensureRemote(remoteUrl);
            CredentialsProvider credentials =
                    new UsernamePasswordCredentialsProvider(username, token);
            // Fetch only the branch we need — avoids pulling every branch on
            // large shared repositories.
            git.fetch().setRemote("origin")
                    .setRefSpecs(new RefSpec("+refs/heads/" + branch
                            + ":refs/remotes/origin/" + branch))
                    .setCredentialsProvider(credentials).call();

            Ref remoteRef = git.getRepository().findRef("refs/remotes/origin/" + branch);
            if (remoteRef == null) {
                return result; // remote branch doesn't exist; original error stands
            }

            MergeResult merge = git.merge().include(remoteRef).call();
            MergeResult.MergeStatus status = merge.getMergeStatus();
            log.info("Recovery merge status: " + status);
            if (status == MergeResult.MergeStatus.CONFLICTING) {
                abortMerge();
                return PushResult.failure(
                        "merge conflict with remote branch — resolve manually in " + workDir);
            }
            return push(remoteUrl, branch, username, token);
        } catch (Exception e) {
            log.warn("Push recovery failed: " + redactSecrets(e.getMessage()));
            return result;
        }
    }

    /**
     * Aborts an in-progress merge after a conflict: hard-resets index and
     * worktree to HEAD and removes merge state files. Without this, the repo
     * stays in MERGING state and every later backup fails on unmerged paths.
     * The window between merge and abort is milliseconds on the git thread.
     */
    private void abortMerge() {
        // reset --hard writes INDEX content to the worktree — but in STRICT
        // mode the index holds SCRUBBED blobs while the worktree holds the
        // raw files. A blind reset would overwrite live configs
        // (server.properties rcon.password, plugin secrets, …) with
        // redacted placeholders. Snapshot locally-modified worktree files
        // first and write them back afterwards — same carry-over idea as
        // the branch-switch fallback in ensureBranch.
        Map<String, byte[]> saved = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        try {
            Status st = git.status().call();
            java.util.Set<String> conflicts =
                    new java.util.HashSet<>(st.getConflicting());
            for (String rel : st.getModified()) {
                if (conflicts.contains(rel)) {
                    continue; // conflicted paths are reset to HEAD on purpose
                }
                Path f = workDir.resolve(rel).normalize();
                if (!f.startsWith(workDir) || !Files.isRegularFile(f)) {
                    continue;
                }
                try {
                    if (Files.size(f) <= SCRUB_MAX_FILE_BYTES) {
                        saved.put(rel, Files.readAllBytes(f));
                    }
                } catch (IOException ignored) {
                }
            }
            missing.addAll(st.getMissing());
        } catch (Exception e) {
            log.warn("Could not snapshot worktree before merge abort: "
                    + e.getMessage());
        }
        try {
            git.reset().setMode(ResetCommand.ResetType.HARD).call();
        } catch (Exception e) {
            log.warn("Merge abort (reset) failed: " + e.getMessage());
        }
        for (Map.Entry<String, byte[]> e : saved.entrySet()) {
            try {
                Path f = workDir.resolve(e.getKey()).normalize();
                if (f.getParent() != null) {
                    Files.createDirectories(f.getParent());
                }
                Files.write(f, e.getValue());
            } catch (IOException ex) {
                log.warn("Could not restore " + e.getKey()
                        + " after merge abort: " + ex.getMessage());
            }
        }
        // Worktree-deleted files must stay deleted — reset --hard would
        // otherwise resurrect them from HEAD.
        for (String rel : missing) {
            try {
                Files.deleteIfExists(workDir.resolve(rel).normalize());
            } catch (IOException ignored) {
            }
        }
        Path gitDir = workDir.resolve(".git");
        for (String name : new String[]{"MERGE_HEAD", "MERGE_MSG", "MERGE_MODE", "AUTO_MERGE"}) {
            try {
                Files.deleteIfExists(gitDir.resolve(name));
            } catch (IOException ignored) {
            }
        }
    }

    /** Change classification for {@link #diffPreview(SecretsScrubber)}. */
    public enum ChangeKind {
        /** New file staged in the index (rare — McGit never stages manually). */
        ADDED,
        /** Tracked file whose worktree content differs from HEAD. */
        MODIFIED,
        /** Tracked file deleted from the worktree. */
        DELETED,
        /** File not in the index/HEAD and not covered by .gitignore. */
        UNTRACKED
    }

    /**
     * One file's dry-run diff summary. {@code addedLines}/{@code removedLines}
     * are -1 when the file is too large to diff cheaply or is binary-adjacent;
     * check {@link #binary()} for the binary flag.
     */
    public record FileDiff(String path, ChangeKind kind,
                           int addedLines, int removedLines, boolean binary) {
    }

    /** Files larger than this are summarized without line counts. */
    private static final int DIFF_MAX_BYTES = 2_000_000;

    /**
     * Dry-run preview of uncommitted changes, for {@code /mcgit diff}.
     *
     * <p>Read-only: uses {@code git status} + blob/worktree reads — never
     * stages, writes the index, or creates commits. Line counts are computed
     * on <em>secret-scrubbed</em> content (what a backup would actually
     * commit), and files whose only difference is redaction are omitted, so
     * the preview matches what {@code /mcgit backup} would do.
     */
    public List<FileDiff> diffPreview(SecretsScrubber scrubber) throws Exception {
        return diffPreview(scrubber, null);
    }

    /**
     * As {@link #diffPreview(SecretsScrubber)} but restricted to changes
     * under {@code pathPrefixes} (relative posix paths, e.g.
     * {@code plugins/Essentials}). {@code null}/empty previews everything.
     */
    public List<FileDiff> diffPreview(SecretsScrubber scrubber,
                                      List<String> pathPrefixes) throws Exception {
        Repository repo = git.getRepository();
        Status st = git.status().call();
        ObjectId headTree = repo.resolve(Constants.HEAD + "^{tree}");
        int redactionsBefore = scrubber != null ? scrubber.redactionCount() : 0;

        Map<String, ChangeKind> paths = new LinkedHashMap<>();
        for (String p : st.getAdded()) {
            paths.put(p, ChangeKind.ADDED);
        }
        for (String p : st.getChanged()) {
            paths.putIfAbsent(p, ChangeKind.MODIFIED);
        }
        for (String p : st.getModified()) {
            paths.putIfAbsent(p, ChangeKind.MODIFIED);
        }
        for (String p : st.getRemoved()) {
            paths.putIfAbsent(p, ChangeKind.DELETED);
        }
        for (String p : st.getMissing()) {
            paths.putIfAbsent(p, ChangeKind.DELETED);
        }
        for (String p : st.getUntracked()) {
            paths.putIfAbsent(p, ChangeKind.UNTRACKED);
        }
        for (String p : st.getConflicting()) {
            paths.putIfAbsent(p, ChangeKind.MODIFIED);
        }
        if (pathPrefixes != null && !pathPrefixes.isEmpty()) {
            List<String> prefixes = pathPrefixes.stream()
                    .map(p -> p.replace('\\', '/').replaceAll("/+$", ""))
                    .filter(p -> !p.isEmpty()).toList();
            paths.keySet().removeIf(path -> prefixes.stream().noneMatch(
                    pre -> path.equals(pre) || path.startsWith(pre + "/")));
        }

        List<FileDiff> diffs = new ArrayList<>();
        for (Map.Entry<String, ChangeKind> e : paths.entrySet()) {
            String path = e.getKey();
            ChangeKind kind = e.getValue();

            Path file = workDir.resolve(path);
            boolean scrubEligible = scrubber != null && scrubber.appliesTo(path);
            long worktreeSize = -1;
            if (Files.isRegularFile(file)) {
                try {
                    worktreeSize = Files.size(file);
                } catch (IOException ignored) {
                }
            }
            // Anything over the diff cap is summarized without reading —
            // git status already proved it changed, and even scrub-eligible
            // giants aren't worth a multi-MB read + scrub + hash per call.
            if (worktreeSize > DIFF_MAX_BYTES) {
                diffs.add(new FileDiff(path, kind, -1, -1, false));
                continue;
            }

            byte[] oldBytes = headBlob(repo, headTree, path);
            if (oldBytes == null) {
                // HEAD blob exceeds the diff cap — summarize without content
                // rather than allocating the whole old blob in memory.
                diffs.add(new FileDiff(path, kind, -1, -1, false));
                continue;
            }
            byte[] newBytes = Files.isRegularFile(file) ? readWithRetry(file) : new byte[0];
            if (scrubEligible) {
                newBytes = scrubber.scrub(path, newBytes);
            }
            // Redaction-only difference → backup would see nothing to commit.
            if (Arrays.equals(oldBytes, newBytes)) {
                continue;
            }

            boolean binary = RawText.isBinary(newBytes)
                    || (newBytes.length == 0 && RawText.isBinary(oldBytes));
            int added = -1;
            int removed = -1;
            if (!binary && oldBytes.length <= DIFF_MAX_BYTES
                    && newBytes.length <= DIFF_MAX_BYTES) {
                EditList edits = new HistogramDiff().diff(
                        RawTextComparator.DEFAULT, new RawText(oldBytes),
                        new RawText(newBytes));
                added = 0;
                removed = 0;
                for (Edit edit : edits) {
                    removed += edit.getLengthA();
                    added += edit.getLengthB();
                }
            }
            diffs.add(new FileDiff(path, kind, added, removed, binary));
        }
        int previewRedactions = scrubber != null
                ? scrubber.redactionCount() - redactionsBefore : 0;
        if (previewRedactions > 0) {
            log.info("Diff preview masked " + previewRedactions
                    + " secret value(s) — committed blobs are scrubbed the same way");
        }
        diffs.sort(Comparator.comparing(FileDiff::path));
        return diffs;
    }

    /**
     * Cheap change signature for debounced auto-backup polling: {@code null}
     * when the worktree is clean (including redaction-only diffs under a
     * scrubber), otherwise a stable string of sorted changed paths. Uses only
     * {@code git status} — no file reads — so it is safe to call frequently.
     */
    public String changeSignature(SecretsScrubber scrubber) throws Exception {
        Repository repo = git.getRepository();
        Status st = git.status().call();
        boolean any = !st.getAdded().isEmpty() || !st.getRemoved().isEmpty()
                || !st.getMissing().isEmpty() || !st.getUntracked().isEmpty()
                || !st.getConflicting().isEmpty() || !st.getChanged().isEmpty()
                || !st.getModified().isEmpty();
        if (!any) {
            return null;
        }
        if (scrubber != null && scrubber.isActive()
                && onlySecretDiffs(st, repo, scrubber)) {
            return null;
        }
        java.util.TreeSet<String> paths = new java.util.TreeSet<>();
        paths.addAll(st.getAdded());
        paths.addAll(st.getChanged());
        paths.addAll(st.getModified());
        paths.addAll(st.getRemoved());
        paths.addAll(st.getMissing());
        paths.addAll(st.getUntracked());
        paths.addAll(st.getConflicting());
        return String.join("\n", paths);
    }

    /**
     * Bytes of {@code path} in the HEAD tree, empty when absent/unborn, or
     * {@code null} when the blob exceeds {@link #DIFF_MAX_BYTES} — callers
     * must treat null as "too large to diff".
     */
    private static byte[] headBlob(Repository repo, ObjectId headTree, String path)
            throws IOException {
        if (headTree == null) {
            return new byte[0];
        }
        try (TreeWalk walk = TreeWalk.forPath(repo, path, headTree)) {
            if (walk == null) {
                return new byte[0];
            }
            ObjectLoader loader = repo.open(walk.getObjectId(0));
            if (loader.getSize() > DIFF_MAX_BYTES) {
                return null;
            }
            return loader.getCachedBytes();
        }
    }

    /** Result of {@link #createTag}. */
    public record TagResult(boolean ok, String tag, String detail) {
        static TagResult ok(String tag, String detail) {
            return new TagResult(true, tag, detail);
        }

        static TagResult fail(String detail) {
            return new TagResult(false, null, detail);
        }
    }

    /**
     * Creates a lightweight tag {@code refs/tags/<name>} pointing at HEAD —
     * a named recovery point for {@link #restoreTo}. The tag is local-only;
     * it is pushed to the remote on the next backup like any other ref only
     * if the push refspec covers it (it does not by default — tags stay
     * local recovery points).
     */
    public TagResult createTag(String name) throws Exception {
        if (!isValidTagName(name)) {
            return TagResult.fail("invalid tag name");
        }
        Repository repo = git.getRepository();
        ObjectId head = repo.resolve(Constants.HEAD);
        if (head == null) {
            return TagResult.fail("no commits yet");
        }
        String refName = Constants.R_TAGS + name;
        if (repo.findRef(refName) != null || repo.exactRef(refName) != null) {
            return TagResult.fail("tag already exists");
        }
        RefUpdate update = repo.updateRef(refName);
        update.setNewObjectId(head);
        update.setForceUpdate(false);
        RefUpdate.Result result = update.update();
        if (result == RefUpdate.Result.NEW || result == RefUpdate.Result.FORCED
                || result == RefUpdate.Result.FAST_FORWARD) {
            return TagResult.ok(name, head.name().substring(0, Math.min(7, head.name().length())));
        }
        return TagResult.fail("tag update rejected: " + result);
    }

    /**
     * Git ref-name validation (subset of {@code git check-ref-format}):
     * no empty components, no {@code ..}, no {@code ~^:?*[\}, no control or
     * space chars, no leading {@code /} or {@code .}, no trailing {@code /}
     * or {@code .}, no {@code .lock} suffix, no {@code @{}} sequences.
     */
    static boolean isValidTagName(String name) {
        if (name == null || name.isEmpty() || name.length() > 128) {
            return false;
        }
        if (name.startsWith("/") || name.startsWith(".")
                || name.endsWith("/") || name.endsWith(".")) {
            return false;
        }
        if (name.contains("..") || name.contains("@{") || name.equals("@")) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == ' ' || c == '~' || c == '^' || c == ':'
                    || c == '?' || c == '*' || c == '[' || c == '\\') {
                return false;
            }
        }
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.startsWith(".") || part.endsWith(".lock")) {
                return false;
            }
        }
        return true;
    }

    /** Result of {@link #restoreTo}. */
    public record RestoreResult(boolean ok, Path dir, int files, String detail) {
        static RestoreResult ok(Path dir, int files) {
            return new RestoreResult(true, dir, files, null);
        }

        static RestoreResult fail(String detail) {
            return new RestoreResult(false, null, 0, detail);
        }
    }

    /**
     * Extracts the full tree of {@code ref} (tag, commit SHA, or branch) into
     * {@code targetDir} — a separate staging folder. The live worktree is
     * never touched, so restore cannot corrupt the running server; the
     * operator copies files out manually after review.
     */
    public RestoreResult restoreTo(String ref, Path targetDir) throws Exception {
        Repository repo = git.getRepository();
        ObjectId id = repo.resolve(ref);
        if (id == null) {
            return RestoreResult.fail("unknown ref: " + ref);
        }
        try (RevWalk walk = new RevWalk(repo)) {
            RevObject obj = walk.parseAny(id);
            while (obj instanceof RevTag tag) {
                obj = walk.parseAny(tag.getObject());
            }
            if (!(obj instanceof RevCommit commit)) {
                return RestoreResult.fail("ref does not point to a commit");
            }
            RevTree tree = commit.getTree();
            int files = 0;
            Path normalized = targetDir.toAbsolutePath().normalize();
            try (TreeWalk tw = new TreeWalk(repo)) {
                tw.addTree(tree);
                tw.setRecursive(true);
                while (tw.next()) {
                    if (tw.getFileMode(0).getObjectType() != Constants.OBJ_BLOB) {
                        continue;
                    }
                    String rel = tw.getPathString();
                    // Never materialize repository metadata into the restore
                    // dir — a crafted tree could otherwise plant a .git.
                    if (rel.equals(".git") || rel.startsWith(".git/")
                            || rel.contains("/.git/") || rel.endsWith("/.git")) {
                        continue;
                    }
                    Path out = normalized.resolve(rel).normalize();
                    if (!out.startsWith(normalized)) {
                        continue; // defensive: never write outside targetDir
                    }
                    if (out.getParent() != null) {
                        Files.createDirectories(out.getParent());
                    }
                    try (InputStream in = repo.open(tw.getObjectId(0)).openStream()) {
                        Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                    }
                    files++;
                }
            }
            return RestoreResult.ok(targetDir, files);
        }
    }

    /**
     * Single best-effort fetch of {@code origin} to refresh remote-tracking
     * refs (used by {@code /mcgit dashboard}). When {@code branches} is
     * non-empty only those branches are fetched — much cheaper on large
     * shared repos than the configured {@code +refs/heads/*} refspec.
     * Returns false when no remote is configured or the fetch fails —
     * callers fall back to local refs.
     */
    public boolean fetchRemote(List<String> branches) {
        return fetchRemote(branches, null);
    }

    /**
     * As {@link #fetchRemote(List)} but with an optional credentials
     * provider — private repos reject anonymous fetches, leaving dashboard
     * tips permanently stale without it.
     */
    public boolean fetchRemote(List<String> branches,
                               org.eclipse.jgit.transport.CredentialsProvider credentials) {
        try {
            Repository repo = git.getRepository();
            if (repo.getConfig().getString("remote", "origin", "url") == null) {
                return false;
            }
            var fetch = git.fetch().setRemote("origin");
            if (credentials != null) {
                fetch.setCredentialsProvider(credentials);
            }
            if (branches != null && !branches.isEmpty()) {
                List<RefSpec> specs = new ArrayList<>();
                for (String b : branches) {
                    specs.add(new RefSpec("+refs/heads/" + b
                            + ":refs/remotes/origin/" + b));
                }
                fetch.setRefSpecs(specs);
            }
            fetch.call();
            return true;
        } catch (Exception e) {
            log.warn("Remote fetch failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Tip commit of {@code branch} for dashboard display: prefers the remote
     * tracking ref {@code refs/remotes/origin/<branch>}, falls back to the
     * local {@code refs/heads/<branch>}. Returns null when the branch has no
     * commits reachable from either ref.
     */
    public CommitInfo branchTip(String branch) throws Exception {
        Repository repo = git.getRepository();
        ObjectId id = repo.resolve("refs/remotes/origin/" + branch);
        if (id == null) {
            id = repo.resolve("refs/heads/" + branch);
        }
        if (id == null) {
            return null;
        }
        RevCommit commit = repo.parseCommit(id);
        return new CommitInfo(commit.name(), commit.getShortMessage(),
                commit.getCommitTime());
    }

    /** Last {@code max} commits reachable from HEAD, newest first. */
    public List<CommitInfo> recentCommits(int max) throws Exception {
        List<CommitInfo> commits = new ArrayList<>();
        Repository repo = git.getRepository();
        ObjectId head = repo.resolve(Constants.HEAD);
        if (head == null) {
            return commits;
        }
        try (RevWalk walk = new RevWalk(repo)) {
            walk.markStart(walk.parseCommit(head));
            for (RevCommit commit : walk) {
                if (commits.size() >= max) {
                    break;
                }
                commits.add(new CommitInfo(commit.name(), commit.getShortMessage(),
                        commit.getCommitTime()));
            }
        }
        return commits;
    }

    private void ensureRemote(String url) throws IOException {
        StoredConfig config = git.getRepository().getConfig();
        if (!url.equals(config.getString("remote", "origin", "url"))) {
            config.setString("remote", "origin", "url", url);
            config.setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*");
            config.save();
        }
    }

    public RepoInfo status() throws Exception {
        return status(null);
    }

    /**
     * Repository status. When a scrubber is supplied, files whose worktree
     * content differs from the index <em>only</em> by secret redaction are not
     * counted as modified — otherwise STRICT mode would report the worktree
     * dirty forever after every commit.
     */
    public RepoInfo status(SecretsScrubber scrubber) throws Exception {
        Repository repo = git.getRepository();
        String branch = repo.getBranch();
        if ("HEAD".equals(branch)) {
            branch = null; // detached or unborn
        }

        String headId = null;
        String headMsg = null;
        ObjectId head = repo.resolve(Constants.HEAD);
        if (head != null) {
            RevCommit commit = repo.parseCommit(head);
            headId = commit.name();
            headMsg = commit.getShortMessage();
        }

        boolean remoteConfigured = repo.getConfig()
                .getString("remote", "origin", "url") != null;

        Status st = git.status().call();
        boolean clean = st.isClean()
                || (scrubber != null && scrubber.isActive()
                        && onlySecretDiffs(st, repo, scrubber));

        Integer unpushed = null;
        Long lastPush = null;
        if (remoteConfigured && branch != null) {
            try {
                unpushed = unpushedCount(branch);
            } catch (Exception ignored) {
                // status must never fail because of the extra audit fields
            }
            try {
                lastPush = lastPushTime(branch);
            } catch (Exception ignored) {
            }
        }

        return new RepoInfo(true, branch, headId, headMsg, remoteConfigured, !clean,
                unpushed, lastPush, gitDirSize());
    }

    /**
     * True when every "modified" path's worktree file, after scrubbing, hashes
     * to the same blob as the index — i.e. the only difference is redaction.
     * Any other change category (added/removed/untracked/conflicting/changed)
     * means genuinely dirty.
     */
    private boolean onlySecretDiffs(Status st, Repository repo, SecretsScrubber scrubber)
            throws IOException {
        if (!st.getAdded().isEmpty() || !st.getRemoved().isEmpty()
                || !st.getMissing().isEmpty() || !st.getUntracked().isEmpty()
                || !st.getConflicting().isEmpty() || !st.getChanged().isEmpty()) {
            return false;
        }
        DirCache dc = repo.readDirCache();
        try (ObjectInserter inserter = repo.newObjectInserter()) {
            for (String path : st.getModified()) {
                DirCacheEntry entry = dc.getEntry(path);
                Path file = workDir.resolve(path);
                // Non-scrub-eligible files can't differ by redaction alone —
                // and scrub-eligible giants can't be verified cheaply, so
                // both count as genuinely dirty without a full read.
                if (entry == null || !Files.isRegularFile(file)
                        || !scrubber.appliesTo(path)) {
                    return false;
                }
                try {
                    if (Files.size(file) > SCRUB_MAX_FILE_BYTES) {
                        return false;
                    }
                } catch (IOException e) {
                    return false;
                }
                byte[] scrubbed = scrubber.scrub(path, readWithRetry(file));
                if (!entry.getObjectId().equals(
                        inserter.idFor(Constants.OBJ_BLOB, scrubbed))) {
                    return false;
                }
            }
        }
        return true;
    }

    // ---- repository health audit (/mcgit doctor) ----

    /** A worktree file exceeding the doctor size threshold. */
    public record LargeFile(String path, long sizeBytes) {
    }

    /** Total size in bytes of the {@code .git} directory (0 when absent). */
    public long gitDirSize() {
        Path gitDir = workDir.resolve(".git");
        if (!Files.isDirectory(gitDir)) {
            return 0;
        }
        try (Stream<Path> walk = Files.walk(gitDir)) {
            return walk.filter(Files::isRegularFile)
                    .mapToLong(p -> {
                        try {
                            return Files.size(p);
                        } catch (IOException e) {
                            return 0;
                        }
                    }).sum();
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * Worktree files larger than {@code minBytes}, largest first, capped at
     * {@code limit}. Skips {@code .git}, heavy runtime dirs and {@code world*}
     * (gitignored anyway) — the audit targets files that could actually end
     * up in the repository.
     */
    public List<LargeFile> largeFiles(long minBytes, int limit) {
        // Only report files that could actually reach the repository —
        // gitignored files (plugin jars, logs, token files, …) can never be
        // pushed, so flagging them would be a false positive.
        IgnoreNode ignore = loadIgnoreNode();
        List<LargeFile> found = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(workDir)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        for (Path part : workDir.relativize(p)) {
                            String name = part.toString().toLowerCase(Locale.ROOT);
                            if (SCAN_SKIP_DIRS.contains(name) || name.startsWith("world")) {
                                return false;
                            }
                        }
                        return true;
                    })
                    .filter(p -> ignore == null || !isIgnored(ignore,
                            workDir.relativize(p).toString().replace('\\', '/')))
                    .forEach(p -> {
                        try {
                            long size = Files.size(p);
                            if (size > minBytes) {
                                found.add(new LargeFile(
                                        workDir.relativize(p).toString().replace('\\', '/'),
                                        size));
                            }
                        } catch (IOException ignored) {
                        }
                    });
        } catch (IOException e) {
            log.warn("Doctor file scan failed: " + e.getMessage());
        }
        found.sort(Comparator.comparingLong(LargeFile::sizeBytes).reversed());
        return found.size() > limit ? found.subList(0, limit) : found;
    }

    /** Parses {@code .gitignore} (+ {@code .git/info/exclude}) for the doctor audit. */
    private IgnoreNode loadIgnoreNode() {
        List<Path> files = new ArrayList<>();
        Path gitignore = workDir.resolve(".gitignore");
        if (Files.isRegularFile(gitignore)) {
            files.add(gitignore);
        }
        Path exclude = workDir.resolve(".git").resolve("info").resolve("exclude");
        if (Files.isRegularFile(exclude)) {
            files.add(exclude);
        }
        if (files.isEmpty()) {
            return null;
        }
        IgnoreNode node = new IgnoreNode();
        for (Path f : files) {
            try (InputStream in = Files.newInputStream(f)) {
                node.parse(in);
            } catch (IOException e) {
                log.debug("Could not parse " + f.getFileName() + ": " + e.getMessage());
            }
        }
        return node;
    }

    /**
     * Lists paths ignored by {@code .gitignore} and {@code .git/info/exclude}
     * — the same rule sources the commit pipeline honors. An ignored
     * directory is reported once (trailing {@code /}) and pruned, so huge
     * dirs like {@code world/} stay a single line.
     *
     * @param filter optional path filter: the path itself when ignored,
     *               otherwise ignored descendants when it is a directory;
     *               {@code null}/blank scans the whole worktree
     */
    public IgnoreReport ignoredPaths(String filter) throws IOException {
        IgnoreScopes scopes = new IgnoreScopes();
        List<String> out = new ArrayList<>();
        String f = normalizeFilter(filter);
        if (f == null) {
            collectIgnored(workDir, "", scopes, out);
        } else {
            Path target = workDir.resolve(f).normalize();
            if (!target.startsWith(workDir)) {
                // traversal attempt — report nothing rather than scan outside
                return new IgnoreReport(true, scopes.anyRules(), List.of());
            }
            boolean isDir = Files.isDirectory(target);
            // Check both file- and dir-semantics: dir-only patterns like
            // world*/ only match when the path is evaluated as a directory.
            if (scopes.ignoredDeep(f, isDir) == IgnoreNode.MatchResult.IGNORED
                    || scopes.ignoredDeep(f, true) == IgnoreNode.MatchResult.IGNORED) {
                out.add(f + (isDir ? "/" : ""));
            } else if (isDir) {
                collectIgnored(target, f, scopes, out);
            }
        }
        out.sort(null);
        return new IgnoreReport(true, scopes.anyRules(), out);
    }

    /** Upper bound for {@code /mcgit ignores} output — the scan stops early
     *  beyond this rather than walking a pathological worktree indefinitely. */
    private static final int MAX_IGNORED_ENTRIES = 10_000;

    /** Recursive scan; prunes (does not descend into) ignored directories. */
    private void collectIgnored(Path dir, String relPrefix, IgnoreScopes scopes,
                                List<String> out) throws IOException {
        if (out.size() >= MAX_IGNORED_ENTRIES) {
            return;
        }
        try (java.util.stream.Stream<Path> stream = Files.list(dir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (out.size() >= MAX_IGNORED_ENTRIES) {
                    return;
                }
                String name = p.getFileName().toString();
                if (name.equals(".git")) {
                    continue;
                }
                String rel = relPrefix.isEmpty() ? name : relPrefix + "/" + name;
                boolean isDir = Files.isDirectory(p,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if (scopes.ignoredDeep(rel, isDir) == IgnoreNode.MatchResult.IGNORED) {
                    out.add(rel + (isDir ? "/" : ""));
                    continue; // everything beneath is ignored too
                }
                if (isDir) {
                    collectIgnored(p, rel, scopes, out);
                }
            }
        }
    }

    /** Filter normalization: {@code null}/blank/dot → whole-tree scan. */
    private static String normalizeFilter(String filter) {
        if (filter == null) {
            return null;
        }
        String f = filter.trim().replace('\\', '/');
        while (f.startsWith("/")) {
            f = f.substring(1);
        }
        while (f.endsWith("/") && f.length() > 1) {
            f = f.substring(0, f.length() - 1);
        }
        return f.isEmpty() || f.equals(".") ? null : f;
    }

    /**
     * Number of commits on HEAD not reachable from {@code refs/remotes/origin/
     * <branch>} — i.e. unpushed work. Returns {@code null} when the remote
     * tracking ref doesn't exist (never fetched / no upstream).
     */
    public Integer unpushedCount(String branch) throws Exception {
        Repository repo = git.getRepository();
        ObjectId head = repo.resolve(Constants.HEAD);
        if (head == null) {
            return 0;
        }
        Ref remote = repo.findRef("refs/remotes/origin/" + branch);
        if (remote == null) {
            return null;
        }
        try (RevWalk walk = new RevWalk(repo)) {
            walk.markStart(walk.parseCommit(head));
            walk.markUninteresting(walk.parseCommit(remote.getObjectId()));
            int count = 0;
            for (RevCommit ignored : walk) {
                if (++count > 100_000) {
                    break; // safety bound on pathological histories
                }
            }
            return count;
        }
    }

    /** Epoch millis of the last successful {@link #push} this session, or -1. */
    private volatile long lastPushAt = -1;

    /**
     * Best-effort timestamp (epoch millis) of the last push affecting
     * {@code refs/remotes/origin/<branch>}: the in-memory record of a
     * successful push this session first, then the newest reflog entry for
     * the tracking ref, then the tracking ref / reflog file mtimes.
     * Returns {@code null} when nothing is known (never pushed or pushed
     * before reflogs/files existed).
     */
    public Long lastPushTime(String branch) throws Exception {
        if (lastPushAt >= 0) {
            return lastPushAt;
        }
        Repository repo = git.getRepository();
        String refName = "refs/remotes/origin/" + branch;
        try {
            List<ReflogEntry> entries =
                    repo.getReflogReader(refName).getReverseEntries();
            if (!entries.isEmpty()) {
                return entries.get(0).getWho().getWhenAsInstant().toEpochMilli();
            }
        } catch (Exception ignored) {
            // reflog disabled or ref never updated — fall through to mtimes
        }
        Path gitDir = repo.getDirectory().toPath();
        long best = -1;
        for (String rel : new String[] {"logs/" + refName, refName}) {
            try {
                Path p = gitDir.resolve(rel);
                if (Files.isRegularFile(p)) {
                    best = Math.max(best, Files.getLastModifiedTime(p).toMillis());
                }
            } catch (IOException ignored) {
            }
        }
        return best >= 0 ? best : null;
    }

    /** Whether {@code remote.origin.url} is configured in the repo. */
    public boolean remoteConfigured() {
        return git != null && git.getRepository().getConfig()
                .getString("remote", "origin", "url") != null;
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "unknown error";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    /** {@code scheme://user:pass@host} → {@code scheme://host} anywhere in text. */
    private static final Pattern URL_USERINFO = Pattern.compile(
            "(?i)([a-z][a-z0-9+.-]*://)[^/\\s?\"']*@");

    /** Credential-ish query params ({@code ?token=…}) → {@code ?token=***}. */
    private static final Pattern URL_SECRET_QUERY = Pattern.compile(
            "(?i)([?&](?:token|access_token|api_key|key|secret|password|sig)=)[^&\\s\"']*");

    /**
     * Strips credentials embedded in URLs or query strings from arbitrary
     * text. Applied to anything derived from {@code repo.url} before it
     * reaches logs, chat messages, or webhooks — users may legitimately
     * embed a PAT in the URL and it must never be echoed back.
     */
    static String redactSecrets(String text) {
        if (text == null) {
            return null;
        }
        String out = URL_USERINFO.matcher(text).replaceAll("$1");
        return URL_SECRET_QUERY.matcher(out).replaceAll("$1***");
    }

    @Override
    public synchronized void close() {
        if (git != null) {
            git.close();
            git = null;
        }
    }
}
