package net.cumba.corej.editor.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.testing.RemoteRepo;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.WrongRepositoryStateException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The workspace against a local bare remote: every §5.2 and §5.8.3 rule, with its control. */
class WorkspaceTest
{

    @TempDir
    Path tmp;

    private RemoteRepo remote;

    private Path hooks;

    private Workspace ws;

    /** The shared store every workspace of a test is built on, beside them under the temp root. */
    private SharedStore store;

    /** A workspace's fetch: ask the remote now, through the store. */
    private StoreState forge()
    {
        return store.refreshNow(null);
    }


    @BeforeEach
    void setUp() throws IOException, GitAPIException
    {
        remote = RemoteRepo.create(tmp.resolve("remote"));
        hooks = Files.createDirectories(tmp.resolve("hooks-disabled"));
        store = new SharedStore(tmp.resolve(SharedStore.DIR), remote.url(), hooks,
                Workspace.DEFAULT_GIT_TIMEOUT_SECONDS, Duration.ofSeconds(20),
                InstantSource.system(), SharedStore.NO_HOOK);
        ws = Workspace.create(tmp.resolve("ws"), remote.url(), RemoteRepo.DEFAULT_BRANCH, store,
                store.refreshNow(null), hooks);
    }


    @AfterEach
    void tearDown()
    {
        ws.close();
        store.close();
        remote.close();
    }


    private static EditorException refused(String aCode,
            org.junit.jupiter.api.function.Executable aCall)
    {
        EditorException e = assertThrows(EditorException.class, aCall);
        assertEquals(aCode, e.code(), e.getMessage());
        return e;
    }


    private String content(String aPath) throws IOException
    {
        return new String(ws.read(aPath).orElseThrow(), StandardCharsets.UTF_8);
    }


    private String blob(String aPath) throws IOException
    {
        return Workspace.blobId(ws.read(aPath).orElseThrow());
    }


    private void onFeatureWithOneCommit() throws IOException
    {
        ws.createBranch("feature", this::forge);
        ws.write(RemoteRepo.CHECK_A, "Core:\n  Id: \"CDISC-AD0001\"\nDescription: \"edited\"\n"
                .getBytes(StandardCharsets.UTF_8), blob(RemoteRepo.CHECK_A));
        ws.commit("edit A", "Michael", "mw@example.test");
    }

    // ---- creation and hardening -----------------------------------------------------------


    @Test
    void createClonesTheDefaultBranchWithTheHardeningConfig() throws IOException
    {
        assertEquals("main", ws.currentBranch());
        assertEquals(remote.tip("main"), ws.head());
        assertTrue(Files.isRegularFile(ws.directory().resolve(RemoteRepo.CHECK_A)),
                "the working tree is populated (not the empty-index checkout trap)");
        assertTrue(ws.status().isClean());
        StoredConfig c = Git.open(ws.directory().toFile()).getRepository().getConfig();
        assertFalse(c.getBoolean("core", null, "symlinks", true));
        assertEquals(hooks.toAbsolutePath().toString(), c.getString("core", null, "hooksPath"));
        assertEquals("main", c.getString("branch", "main", "merge").replace("refs/heads/", ""));
        UnpushedInfo u = ws.unpushed("main");
        assertTrue(u.hasTrackingRef());
        assertFalse(u.unpushed());
        assertEquals("ce013625030ba8dba906f756967f9e9ca394464a",
                Workspace.blobId("hello\n".getBytes(StandardCharsets.UTF_8)), "blob ids are git's");
    }


    @Test
    void openReassertsTheHardeningAndKeepsTheDefaultBranch() throws IOException
    {
        ws.close();
        try (Git g = Git.open(tmp.resolve("ws").toFile()))
        {
            StoredConfig c = g.getRepository().getConfig();
            c.setBoolean("core", null, "symlinks", true);
            c.unset("core", null, "hooksPath");
            c.save();
        }
        ws = Workspace.open(tmp.resolve("ws"), store, hooks);
        StoredConfig c = Git.open(ws.directory().toFile()).getRepository().getConfig();
        assertFalse(c.getBoolean("core", null, "symlinks", true));
        assertEquals(hooks.toAbsolutePath().toString(), c.getString("core", null, "hooksPath"));
        assertEquals("main", ws.defaultBranch());
        assertThrows(IOException.class, () -> Workspace.open(remote.seedDir(), store, hooks),
                "a plain clone is not a workspace");
    }


    @Test
    void createFailsWhenTheRemoteLacksTheDefaultBranch()
    {
        IOException e = assertThrows(IOException.class, () -> Workspace.create(tmp.resolve("ws2"),
                remote.url(), "nope", store, store.refreshNow(null), hooks));
        assertTrue(e.getMessage().contains("nope"), e.getMessage());
    }

    // ---- the default branch is read-only ---------------------------------------------------


    @Test
    void writeCommitAndPushOnTheDefaultBranchAreRefused() throws IOException
    {
        refused("DEFAULT_BRANCH",
                () -> ws.write(RemoteRepo.CHECK_A, new byte[0], blob(RemoteRepo.CHECK_A)));
        refused("DEFAULT_BRANCH", () -> ws.commit("x", "a", "a@b"));
        refused("DEFAULT_BRANCH", () -> ws.push(null));
        refused("DEFAULT_BRANCH", () -> ws.updateFrom("main", this::forge));
        refused("DEFAULT_BRANCH", () -> ws.createBranch("main", this::forge));
        assertTrue(ws.status().isClean(), "nothing was written");
    }

    // ---- save / status / commit / push -----------------------------------------------------


    @Test
    void saveCommitPushRoundTripWithTheThreeDirtyStates() throws IOException
    {
        ws.createBranch("feature", this::forge);
        assertEquals("feature", ws.currentBranch());
        assertEquals(remote.tip("main"), ws.head(), "created from the remote default branch");
        UnpushedInfo fresh = ws.unpushed("feature");
        assertFalse(fresh.hasTrackingRef());
        assertFalse(fresh.unpushed(),
                "a new branch without a commit holds nothing the forge lacks: its head IS the "
                        + "remote default branch's");
        assertEquals(0, fresh.aheadCount());

        String before = blob(RemoteRepo.CHECK_A);
        String blob = ws.write(RemoteRepo.CHECK_A,
                "Core: edited\n".getBytes(StandardCharsets.UTF_8), before);
        assertNotEquals(before, blob);
        assertEquals("Core: edited\n", content(RemoteRepo.CHECK_A));
        String newBlob = ws.write("rules-src/checks/DRAFT/DRAFT-X0001.yaml",
                "Core: new\n".getBytes(StandardCharsets.UTF_8), null);
        assertEquals(Workspace.blobId("Core: new\n".getBytes(StandardCharsets.UTF_8)), newBlob);

        WorkTreeStatus st = ws.status();
        assertEquals(List.of(new ChangedFile(RemoteRepo.CHECK_A, ChangedFile.Kind.MODIFIED),
                new ChangedFile("rules-src/checks/DRAFT/DRAFT-X0001.yaml",
                        ChangedFile.Kind.UNTRACKED)),
                st.allowed());
        assertTrue(st.ignored().isEmpty());

        CommitInfo c = ws.commit("edit A, add X0001", "Michael", "mw@example.test");
        assertEquals("edit A, add X0001", c.message());
        assertEquals(c.sha(), ws.head().name());
        assertTrue(ws.status().isClean());
        UnpushedInfo u = ws.unpushed("feature");
        assertTrue(u.unpushed());
        assertEquals(1, u.aheadCount());
        assertEquals(c.sha(), u.commits().get(0).sha());

        PushOutcome p = ws.push(null);
        assertTrue(p.created());
        assertEquals("OK", p.status());
        assertEquals(c.sha(), remote.tip("feature").name());
        assertEquals(c.sha(), ws.lastPushed("feature"));
        UnpushedInfo after = ws.unpushed("feature");
        assertTrue(after.hasTrackingRef(), "the pushed branch now tracks origin");
        assertFalse(after.unpushed());
        assertEquals("UP_TO_DATE", ws.push(null).status());
    }


    @Test
    void writeIsRefusedOnAStaleOrWrongBlob() throws IOException
    {
        ws.createBranch("feature", this::forge);
        EditorException stale = refused("STALE", () -> ws.write(RemoteRepo.CHECK_A,
                "x".getBytes(StandardCharsets.UTF_8), "0000000000000000000000000000000000000000"));
        assertEquals("feature", stale.details().get("branch"));
        assertEquals(ws.head().name(), stale.details().get("head"));
        refused("STALE",
                () -> ws.write(RemoteRepo.CHECK_A, "x".getBytes(StandardCharsets.UTF_8), null));
        refused("STALE", () -> ws.write("rules-src/checks/DRAFT/new.yaml",
                "x".getBytes(StandardCharsets.UTF_8), blob(RemoteRepo.CHECK_A)));
        assertTrue(ws.status().isClean(), "a refused write leaves no trace");
        refused("NOTHING_TO_COMMIT", () -> ws.commit("nothing", "a", "a@b"));
    }


    @Test
    void requireExpectedDetectsAMovedBranchOrHead() throws IOException
    {
        String head = ws.head().name();
        ws.requireExpected("main", head);
        assertEquals("main", ws.currentBranch(), "the matching expectation passes silently");
        refused("STALE", () -> ws.requireExpected("feature", head));
        refused("STALE",
                () -> ws.requireExpected("main", "0000000000000000000000000000000000000000"));
    }

    // ---- hooks never run -------------------------------------------------------------------


    private static void plantHook(Path aGitDir, String aName, Path aMarker) throws IOException
    {
        Path dir = Files.createDirectories(aGitDir.resolve("hooks"));
        Path hook = dir.resolve(aName);
        Files.writeString(hook, "#!/bin/sh\necho ran > '" + aMarker + "'\nexit 0\n");
        Files.setPosixFilePermissions(hook, Set.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
    }


    @Test
    void plantedHooksDoNotRunAndTheControlProvesTheyWould() throws IOException, GitAPIException
    {
        // Control: in a plain clone with the same hooks, JGit runs both hooks.
        Path marker = tmp.resolve("control-pre-commit");
        Path pushMarker = tmp.resolve("control-pre-push");
        Path postMarker = tmp.resolve("control-post-commit");
        plantHook(remote.seedDir().resolve(".git"), "pre-commit", marker);
        plantHook(remote.seedDir().resolve(".git"), "pre-push", pushMarker);
        plantHook(remote.seedDir().resolve(".git"), "post-commit", postMarker);
        remote.commitAndPush("main", Map.of("README.md", "# control\n"), "control");
        assertTrue(Files.exists(marker), "control: JGit runs a planted pre-commit hook");
        assertTrue(Files.exists(pushMarker), "control: JGit runs a planted pre-push hook");
        // security review INFO: --no-verify does not cover post-commit; core.hooksPath does
        assertTrue(Files.exists(postMarker), "control: JGit runs a planted post-commit hook");

        // The workspace: the same hooks planted in .git/hooks, and in the hooksPath directory
        // nothing (the server owns it). Neither commit nor push runs them.
        Path wsMarker = tmp.resolve("ws-pre-commit");
        Path wsPushMarker = tmp.resolve("ws-pre-push");
        plantHook(ws.directory().resolve(".git"), "pre-commit", wsMarker);
        plantHook(ws.directory().resolve(".git"), "pre-push", wsPushMarker);
        plantHook(ws.directory().resolve(".git"), "commit-msg", tmp.resolve("ws-commit-msg"));
        plantHook(ws.directory().resolve(".git"), "post-commit", tmp.resolve("ws-post-commit"));
        onFeatureWithOneCommit();
        ws.push(null);
        assertFalse(Files.exists(wsMarker), "pre-commit ran in the workspace");
        assertFalse(Files.exists(tmp.resolve("ws-commit-msg")), "commit-msg ran");
        assertFalse(Files.exists(tmp.resolve("ws-post-commit")), "post-commit ran");
        assertFalse(Files.exists(wsPushMarker), "pre-push ran in the workspace");
        assertEquals(ws.head(), remote.tip("feature"));
    }

    // ---- symlinks --------------------------------------------------------------------------


    @Test
    void aCommittedSymlinkIsCheckedOutAsAPlainFileAndAPlantedOneIsRefused()
        throws IOException, GitAPIException
    {
        Path link = remote.seedDir().resolve("rules-src/checks/CDISC/link.yaml");
        Files.createSymbolicLink(link, Path.of("../../../pom.xml"));
        remote.seed().add().addFilepattern("rules-src/checks/CDISC/link.yaml").call();
        remote.commitAndPush("main", Map.of("README.md", "# with a link\n"), "add a symlink");

        try (Workspace fresh = Workspace.create(tmp.resolve("ws-fresh"), remote.url(), "main",
                store, store.refreshNow(null), hooks))
        {
            Path checkedOut = fresh.directory().resolve("rules-src/checks/CDISC/link.yaml");
            assertTrue(Files.exists(checkedOut));
            assertFalse(Files.isSymbolicLink(checkedOut), "core.symlinks=false: a plain file");
            assertEquals("../../../pom.xml",
                    new String(fresh.read("rules-src/checks/CDISC/link.yaml").orElseThrow(),
                            StandardCharsets.UTF_8));

            Path planted = fresh.directory().resolve("rules-src/checks/CDISC/evil.yaml");
            Files.createSymbolicLink(planted, fresh.directory().resolve("pom.xml"));
            refused("BAD_PATH", () -> fresh.read("rules-src/checks/CDISC/evil.yaml"));
            assertTrue(fresh.source().list("rules-src/checks/CDISC").stream()
                    .noneMatch(e -> e.name().equals("evil.yaml")), "never listed");
        }
    }

    // ---- branches --------------------------------------------------------------------------


    @Test
    void switchNeedsACleanTreeAndRemoteBranchesBecomeTrackingLocals()
        throws IOException, GitAPIException
    {
        ws.createBranch("feature", this::forge);
        ws.write(RemoteRepo.CHECK_B, "Core: dirty\n".getBytes(StandardCharsets.UTF_8),
                blob(RemoteRepo.CHECK_B));
        EditorException dirty = refused("DIRTY_TREE", () -> ws.switchBranch("main"));
        assertEquals(List.of(RemoteRepo.CHECK_B), dirty.details().get("paths"));
        refused("DIRTY_TREE", () -> ws.createBranch("other", this::forge));
        refused("DIRTY_TREE", () -> ws.updateFrom("main", this::forge));
        assertEquals("feature", ws.currentBranch(), "still on feature");
        ws.commit("keep", "a", "a@b");

        remote.commitAndPush("colleague", Map.of(RemoteRepo.CHECK_F, "Core: theirs\n"),
                "colleague's branch");
        refused("NOT_FOUND", () -> ws.switchBranch("colleague"));
        ws.fetch(this::forge);
        ws.switchBranch("colleague");
        assertEquals("colleague", ws.currentBranch());
        assertEquals("Core: theirs\n", content(RemoteRepo.CHECK_F));
        assertTrue(ws.unpushed("colleague").hasTrackingRef());
        assertFalse(ws.unpushed("colleague").unpushed());
        ws.switchBranch("main");
        assertEquals("main", ws.currentBranch());
        assertTrue(content(RemoteRepo.CHECK_F).startsWith("Core:\n  Id: \"FDA-SD1142\""));

        List<BranchInfo> all = ws.branches();
        assertEquals(List.of("colleague", "feature", "main"), all.stream()
                .filter(b -> b.kind() == BranchInfo.Kind.LOCAL).map(BranchInfo::name).toList());
        assertTrue(all.stream().filter(b -> b.name().equals("main")).findFirst().orElseThrow()
                .isDefault());
        assertTrue(all.stream().filter(b -> b.name().equals("main")).findFirst().orElseThrow()
                .current());
        refused("BRANCH_EXISTS", () -> ws.createBranch("colleague", this::forge));
        refused("BAD_REQUEST", () -> ws.createBranch("bad name", this::forge));
        refused("BAD_REQUEST", () -> ws.createBranch("-x", this::forge));
        refused("BAD_REQUEST", () -> ws.createBranch("a..b", this::forge));
    }


    @Test
    void remoteOnlyBranchesAreListedAsRemote() throws IOException, GitAPIException
    {
        remote.commitAndPush("theirs", Map.of("README.md", "# theirs\n"), "theirs");
        ws.fetch(this::forge);
        BranchInfo theirs = ws.branches().stream().filter(b -> b.name().equals("theirs"))
                .findFirst().orElseThrow();
        assertEquals(BranchInfo.Kind.REMOTE, theirs.kind());
        assertNull(theirs.unpushed());
        assertEquals(remote.tip("theirs").name(), theirs.head());
    }

    // ---- push rejection and update-from-remote --------------------------------------------


    @Test
    void nonFastForwardIsReportedNeverForcedAndUpdateFromRemoteResolvesIt()
        throws IOException, GitAPIException
    {
        onFeatureWithOneCommit();
        ws.push(null);
        // the colleague pushes to the same branch
        remote.commitAndPush("feature", Map.of(RemoteRepo.CHECK_F, "Core: theirs\n"),
                "colleague on feature");
        ObjectId theirs = remote.tip("feature");
        ws.write(RemoteRepo.CHECK_B, "Core: mine\n".getBytes(StandardCharsets.UTF_8),
                blob(RemoteRepo.CHECK_B));
        ws.commit("mine", "a", "a@b");
        refused("NON_FAST_FORWARD", () -> ws.push(null));
        assertEquals(theirs, remote.tip("feature"), "the remote was not forced");

        MergeOutcome m = ws.updateFrom("feature", this::forge);
        assertEquals("MERGED", m.status());
        assertEquals("origin/feature", m.ref());
        assertEquals("Core: theirs\n", content(RemoteRepo.CHECK_F));
        assertEquals("Core: mine\n", content(RemoteRepo.CHECK_B));
        ws.push(null);
        assertEquals(ws.head(), remote.tip("feature"));
        assertFalse(ws.unpushed("feature").unpushed());
    }

    // ---- update from default ---------------------------------------------------------------


    @Test
    void updateFromDefaultFastForwardsAndAbortsOnConflictByResettingToThePreMergeHead()
        throws IOException, GitAPIException
    {
        ws.createBranch("feature", this::forge);
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: upstream\n"), "upstream");
        MergeOutcome ff = ws.updateFrom("main", this::forge);
        assertEquals("FAST_FORWARD", ff.status());
        assertEquals("Core: upstream\n", content(RemoteRepo.CHECK_F));
        assertEquals("ALREADY_UP_TO_DATE", ws.updateFrom("main", this::forge).status());

        ws.write(RemoteRepo.CHECK_A, "Core: mine\n".getBytes(StandardCharsets.UTF_8),
                blob(RemoteRepo.CHECK_A));
        ws.commit("mine", "a", "a@b");
        ObjectId pre = ws.head();
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_A, "Core: theirs\n"), "theirs");
        EditorException conflict = refused("MERGE_CONFLICT",
                () -> ws.updateFrom("main", this::forge));
        assertEquals(List.of(RemoteRepo.CHECK_A), conflict.details().get("paths"));
        assertEquals(pre.name(), conflict.details().get("head"));
        assertEquals(pre, ws.head(), "reset to the pre-merge HEAD");
        assertTrue(ws.status().isClean(), "no conflict markers left behind");
        assertEquals("Core: mine\n", content(RemoteRepo.CHECK_A));
        refused("NOT_FOUND", () -> ws.updateFrom("no-such-branch", this::forge));
    }

    // ---- delete merged branch --------------------------------------------------------------


    @Test
    void deleteMergedBranchWorksAfterTheForgeDeletedTheRemoteOne()
        throws IOException, GitAPIException
    {
        onFeatureWithOneCommit();
        ws.push(null);
        refused("CURRENT_BRANCH", () -> ws.deleteBranch("feature"));
        ws.switchBranch("main");
        remote.deleteRemoteBranch("feature");
        assertTrue(ws.unpushed("feature").hasTrackingRef(), "before the prune");
        ws.fetch(this::forge);
        UnpushedInfo u = ws.unpushed("feature");
        assertFalse(u.hasTrackingRef(), "the tracking ref was pruned");
        assertFalse(u.unpushed(), "HEAD is the last pushed SHA: not unpushed forever (M5)");
        ws.deleteBranch("feature");
        assertTrue(ws.branches().stream().noneMatch(b -> b.name().equals("feature")));
        assertNull(ws.lastPushed("feature"));
        refused("NOT_FOUND", () -> ws.deleteBranch("feature"));
    }


    @Test
    void aReviewedBranchTheForgeDeletedDoesNotCountAsUnpushed() throws IOException, GitAPIException
    {
        // RO-F19 (PLAN-bugfix-rule-editor-no-storage-for-readonly test 12, positive arm): a branch
        // switched to for a review - never committed on, never pushed from here - whose remote
        // counterpart the forge then deleted held only commits that WERE on the forge. It must not
        // pin the workspace as "unpushed" for ever.
        remote.commitAndPush("feat", Map.of(RemoteRepo.CHECK_F, "Core: feat\n"),
                "a colleague's work");
        ws.fetch(this::forge);
        ws.switchBranch("feat");
        ws.switchBranch("main");
        remote.deleteRemoteBranch("feat");
        ws.fetch(this::forge); // prunes origin/feat
        assertFalse(ws.unpushed("feat").unpushed(), "every commit of feat was on the forge");
        ws.deleteBranch("feat");
        assertTrue(ws.branches().stream().noneMatch(b -> "feat".equals(b.name())));
    }


    @Test
    void aSquashMergedBranchTheForgeDeletedDoesNotCountAsUnpushed()
        throws IOException, GitAPIException
    {
        // test 12, the squash arm: the branch's own commits were never on the forge (never pushed
        // from here, so they are not in the store either), but the forge's default branch holds
        // their net change
        ws.createBranch("feat2", this::forge);
        ws.write(RemoteRepo.CHECK_A, "Core: squashed\n".getBytes(StandardCharsets.UTF_8),
                blob(RemoteRepo.CHECK_A));
        ObjectId own = ObjectId
                .fromString(ws.commit("my work", "Michael", "mw@example.test").sha());
        assertFalse(store.existing().orElseThrow().getObjectDatabase().has(own),
                "precondition: the commit never reached the forge, so the store lacks it");
        assertTrue(ws.unpushed("feat2").unpushed(), "before the squash-merge");
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_A, "Core: something else\n"),
                "another change of the same file");
        ws.fetch(this::forge);
        assertTrue(ws.unpushed("feat2").unpushed(),
                "the default branch holds OTHER content for the changed path: not merged");
        remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_A, "Core: squashed\n"),
                "feat2 (squashed)");
        ws.fetch(this::forge);
        UnpushedInfo u = ws.unpushed("feat2");
        assertFalse(u.unpushed(), "the default branch holds the branch's net change");
        assertTrue(u.commits().isEmpty(), "nothing is reported as unpushed then");
        ws.switchBranch("main");
        ws.deleteBranch("feat2");
    }


    @Test
    void aLocalCommitOnABranchTheForgeDeletedStaysUnpushed() throws IOException, GitAPIException
    {
        // test 12, negative: the user's own commit was never on the forge. The workspace's object
        // database would answer "have it" for every local commit (it sees the store through its
        // alternates): the question is asked of the STORE's own.
        remote.commitAndPush("feat3", Map.of(RemoteRepo.CHECK_F, "Core: feat3\n"),
                "a colleague's work");
        ws.fetch(this::forge);
        ws.switchBranch("feat3");
        ws.write(RemoteRepo.CHECK_A, "Core: mine\n".getBytes(StandardCharsets.UTF_8),
                blob(RemoteRepo.CHECK_A));
        CommitInfo mine = ws.commit("my review fix", "Michael", "mw@example.test");
        remote.deleteRemoteBranch("feat3");
        ws.fetch(this::forge); // prunes origin/feat3
        UnpushedInfo u = ws.unpushed("feat3");
        assertFalse(u.hasTrackingRef(), "the tracking ref was pruned");
        assertTrue(u.unpushed(), "the local commit was never on the forge");
        assertEquals(List.of(mine.sha()), u.commits().stream().map(CommitInfo::sha).toList());
        ws.switchBranch("main");
        refused("UNPUSHED", () -> ws.deleteBranch("feat3"));
    }


    @Test
    void aPushedCommitAColleagueForcePushedAwayIsUnpushedAgain() throws IOException, GitAPIException
    {
        // test 12, negative: tracking status keeps precedence while the tracking ref exists.
        // P was on the forge (it is in the store, and in the push ledger), but the forge's branch
        // no longer holds it.
        ws.createBranch("feat4", this::forge);
        ws.write(RemoteRepo.CHECK_A, "Core: P\n".getBytes(StandardCharsets.UTF_8),
                blob(RemoteRepo.CHECK_A));
        CommitInfo p = ws.commit("P", "Michael", "mw@example.test");
        ws.push(null);
        ws.fetch(this::forge);
        assertFalse(ws.unpushed("feat4").unpushed(), "pushed");
        remote.forcePush("feat4", Map.of(RemoteRepo.CHECK_B, "Core: Q\n"), "Q replaces P");
        ws.fetch(this::forge);
        assertTrue(store.existing().orElseThrow().getObjectDatabase()
                .has(ObjectId.fromString(p.sha())), "precondition: P is in the store");
        assertEquals(p.sha(), ws.lastPushed("feat4"), "precondition: and in the push ledger");
        UnpushedInfo u = ws.unpushed("feat4");
        assertTrue(u.hasTrackingRef());
        assertTrue(u.unpushed(), "the forge's branch no longer holds P");
        assertEquals(1, u.aheadCount());
    }


    @Test
    void aWorkspaceBorrowsItsHistoryFromTheStore() throws IOException
    {
        // 3.4: relative alternates, no object copied, and no collection of its own (a collection
        // would copy the borrowed history in)
        Path objects = ws.directory().resolve(".git/objects");
        assertEquals("../../../" + SharedStore.DIR + "/objects\n",
                Files.readString(objects.resolve("info/alternates")));
        ObjectId tip = remote.tip("main");
        try (Git own = Git.open(ws.directory().toFile()))
        {
            assertTrue(own.getRepository().getObjectDatabase().has(tip),
                    "the tip is readable through the alternates");
            StoredConfig c = own.getRepository().getConfig();
            assertEquals(0, c.getInt("gc", "auto", -1));
            assertEquals(0, c.getInt("gc", "autopacklimit", -1));
        }
        assertFalse(Files.exists(
                objects.resolve(tip.name().substring(0, 2)).resolve(tip.name().substring(2))),
                "no loose copy of the tip");
        try (DirectoryStream<Path> packs = Files.newDirectoryStream(objects.resolve("pack")))
        {
            assertFalse(packs.iterator().hasNext(), "and no pack: nothing was fetched into it");
        }
    }


    @Test
    void aWorkspaceFromBeforeTheStoreGetsTheAlternatesWhenOpened()
        throws IOException, GitAPIException
    {
        // a legacy workspace is a full clone of its own; opened now, it sees what the store fetches
        Path legacy = legacyClone();
        Path alternates = legacy.resolve(".git/objects/info/alternates");
        assertFalse(Files.exists(alternates), "precondition: a clone of its own");
        RevCommit later = remote.commitAndPush("later", Map.of(RemoteRepo.CHECK_F, "Core: l\n"),
                "arrives after the clone");
        try (Workspace opened = Workspace.open(legacy, store, hooks))
        {
            assertEquals("../../../" + SharedStore.DIR + "/objects\n",
                    Files.readString(alternates));
            opened.fetch(this::forge);
            opened.switchBranch("later");
            assertEquals(later.getId(), opened.head(), "read through the alternates");
        }
    }


    @Test
    void deleteRefusesABranchWithUnpushedWork() throws IOException
    {
        onFeatureWithOneCommit();
        ws.switchBranch("main");
        refused("UNPUSHED", () -> ws.deleteBranch("feature"));
        assertTrue(ws.branches().stream().anyMatch(b -> b.name().equals("feature")));
    }

    // ---- discard ---------------------------------------------------------------------------

    private static final String NEW_CHECK = "rules-src/checks/NEWFAM/NEWFAM-X0001.yaml";

    private static final String NEW_SCENARIO = CorpusLayout.SCENARIOS
            + "/newfam/NEWFAM-X0001/valid.cdt";

    private static final String NEW_DOCS = "rules-src/docs/CDISC/CDISC-ZZ0001.yaml";

    private ObjectId localTip(String aBranch) throws IOException
    {
        try (Git g = Git.open(ws.directory().toFile()))
        {
            return g.getRepository().resolve("refs/heads/" + aBranch);
        }
    }


    /**
     * The paths of the current uncommitted changes under the allow-list, as the dialog lists them.
     */
    private List<String> confirmed()
    {
        return ws.status().allowed().stream().map(ChangedFile::path).toList();
    }


    @Test
    void discardRestoresTrackedFilesDeletesNewOnesAndKeepsCommitsBranchesAndTheRest()
        throws IOException, GitAPIException
    {
        onFeatureWithOneCommit();
        String committedA = content(RemoteRepo.CHECK_A);
        ObjectId head = ws.head();
        ObjectId mainTip = localTip("main");
        String originalB = content(RemoteRepo.CHECK_B);
        String originalF = content(RemoteRepo.CHECK_F);
        Path outside = Files.writeString(tmp.resolve("outside-the-workspace.txt"), "keep\n");

        ws.write(RemoteRepo.CHECK_B, "Core: dirty\n".getBytes(StandardCharsets.UTF_8),
                blob(RemoteRepo.CHECK_B));
        Files.delete(ws.directory().resolve(RemoteRepo.CHECK_F));
        ws.write(NEW_CHECK, "Core: new\n".getBytes(StandardCharsets.UTF_8), null);
        ws.write(NEW_SCENARIO, "#!RuleTest\n".getBytes(StandardCharsets.UTF_8), null);
        ws.write(NEW_DOCS, "Core: docs\n".getBytes(StandardCharsets.UTF_8), null);
        try (Git g = Git.open(ws.directory().toFile()))
        {
            g.add().addFilepattern(NEW_DOCS).call(); // ADDED: a commit that failed after staging
        }
        Files.writeString(ws.directory().resolve("README.md"), "# outside the allow-list\n");
        assertEquals(
                List.of(new ChangedFile(RemoteRepo.CHECK_B, ChangedFile.Kind.MODIFIED),
                        new ChangedFile(RemoteRepo.CHECK_F, ChangedFile.Kind.DELETED),
                        new ChangedFile(NEW_CHECK, ChangedFile.Kind.UNTRACKED),
                        new ChangedFile(NEW_DOCS, ChangedFile.Kind.ADDED),
                        new ChangedFile(NEW_SCENARIO, ChangedFile.Kind.UNTRACKED)),
                ws.status().allowed(), "in path order, every kind the editor can leave behind");

        List<ChangedFile> discarded = ws.discard(confirmed());

        assertEquals(5, discarded.size());
        WorkTreeStatus after = ws.status();
        assertTrue(after.allowed().isEmpty(), "every allowed change is gone: " + after.allowed());
        assertEquals(List.of(new ChangedFile("README.md", ChangedFile.Kind.MODIFIED)),
                after.ignored(), "a change outside the allow-list is left alone");
        assertEquals(originalB, content(RemoteRepo.CHECK_B), "restored from HEAD");
        assertEquals(originalF, content(RemoteRepo.CHECK_F), "a deleted file comes back");
        assertEquals(committedA, content(RemoteRepo.CHECK_A), "the commit is kept");
        assertTrue(ws.read(NEW_CHECK).isEmpty());
        assertTrue(ws.read(NEW_DOCS).isEmpty());
        assertTrue(ws.read(NEW_SCENARIO).isEmpty());
        assertFalse(Files.exists(ws.directory().resolve("rules-src/checks/NEWFAM")),
                "the directory the new rule created is removed");
        assertFalse(Files.exists(ws.directory().resolve(CorpusLayout.SCENARIOS + "/newfam")),
                "and the scenario's, up to the allow-list root");
        assertTrue(Files.isDirectory(ws.directory().resolve(CorpusLayout.SCENARIOS)),
                "an allow-list root itself stays");
        assertTrue(Files.isDirectory(ws.directory().resolve("rules-src/docs/CDISC")),
                "a directory still holding tracked files stays");
        assertEquals("feature", ws.currentBranch());
        assertEquals(head, ws.head(), "HEAD does not move");
        assertEquals(mainTip, localTip("main"), "other branches are untouched");
        assertEquals("keep\n", Files.readString(outside), "nothing outside the clone is touched");
        assertTrue(ws.unpushed("feature").unpushed(), "the unpushed commit is still there");
    }


    @Test
    void discardRefusesAConfirmedSetThatIsNotTheCurrentOneAndChangesNothing() throws IOException
    {
        ws.createBranch("feature", this::forge);
        ws.write(RemoteRepo.CHECK_B, "Core: dirty\n".getBytes(StandardCharsets.UTF_8),
                blob(RemoteRepo.CHECK_B));
        for (List<String> wrong : List.of(List.<String> of(),
                List.of(RemoteRepo.CHECK_B, RemoteRepo.CHECK_A),
                List.of(RemoteRepo.CHECK_B, "rules-src/checks/../../pom.xml"),
                List.of(".git/config"), List.of("README.md")))
        {
            EditorException stale = refused("STALE", () -> ws.discard(wrong));
            assertEquals(List.of(RemoteRepo.CHECK_B), stale.details().get("paths"),
                    String.valueOf(wrong));
            assertEquals("feature", stale.details().get("branch"));
        }
        assertEquals("Core: dirty\n", content(RemoteRepo.CHECK_B),
                "a refused discard changes nothing");
        assertEquals(List.of(new ChangedFile(RemoteRepo.CHECK_B, ChangedFile.Kind.MODIFIED)),
                ws.discard(List.of(RemoteRepo.CHECK_B, RemoteRepo.CHECK_B)),
                "the confirmed list is a set");
        assertTrue(ws.status().isClean());
        assertEquals(List.of(), ws.discard(List.of()), "a clean tree discards nothing");
    }


    @Test
    void discardRefusesAPlantedSymlinkBeforeChangingAnything() throws IOException
    {
        ws.createBranch("feature", this::forge);
        ws.write(RemoteRepo.CHECK_B, "Core: dirty\n".getBytes(StandardCharsets.UTF_8),
                blob(RemoteRepo.CHECK_B));
        Path outsideDir = Files.createDirectories(tmp.resolve("outside"));
        Path secret = Files.writeString(outsideDir.resolve("secret.yaml"), "secret\n");
        Files.createSymbolicLink(ws.directory().resolve("rules-src/checks/CDISC/evil.yaml"),
                secret);
        Files.createSymbolicLink(ws.directory().resolve("rules-src/checks/LINKED"), outsideDir);
        List<String> paths = confirmed();
        assertTrue(paths.contains("rules-src/checks/CDISC/evil.yaml"), String.valueOf(paths));

        refused("BAD_PATH", () -> ws.discard(paths));

        assertEquals("Core: dirty\n", content(RemoteRepo.CHECK_B),
                "validated before the first change: nothing was restored");
        assertTrue(
                Files.isSymbolicLink(ws.directory().resolve("rules-src/checks/CDISC/evil.yaml")));
        assertEquals("secret\n", Files.readString(secret), "the link's target is untouched");
        assertTrue(Files.exists(outsideDir.resolve("secret.yaml")));
    }


    @Test
    void identityAndLastUsedAreRecorded() throws IOException
    {
        ws.setIdentity("Michael", "mw@example.test");
        StoredConfig c = Git.open(ws.directory().toFile()).getRepository().getConfig();
        assertEquals("Michael", c.getString("user", null, "name"));
        assertEquals("mw@example.test", c.getString("user", null, "email"));
        assertTrue(ws.lastUsed().isAfter(Instant.EPOCH));
        assertFalse(ws.status().paths().contains(Workspace.LAST_USED_MARKER),
                "nothing the editor keeps shows in git status");
    }


    @Test
    void everyBranchNameIsCheckedBeforeJGitSeesIt() throws IOException
    {
        // security review L6: switch / delete / update passed request names to JGit unchecked
        for (String bad : List.of("../config", "-x", "a..b", "x.lock", "a b", "refs/../x", "",
                "x~1", "x^", "x:y"))
        {
            refused("BAD_REQUEST", () -> ws.switchBranch(bad));
            refused("BAD_REQUEST", () -> ws.deleteBranch(bad));
            refused("BAD_REQUEST", () -> ws.updateFrom(bad, this::forge));
            refused("BAD_REQUEST", () -> ws.createBranch(bad, this::forge));
        }
        assertEquals("feature/x-1", Workspace.requireBranchName("feature/x-1"));
    }


    @Test
    void theDefaultBranchIsProtectedWhateverItsCase() throws IOException
    {
        // security review L7: a case-insensitive file system aliases MAIN to main
        assertTrue(ws.isDefaultBranch("MAIN"));
        assertTrue(ws.isDefaultBranch("Main"));
        assertFalse(ws.isDefaultBranch("mainline"));
        refused("DEFAULT_BRANCH", () -> ws.createBranch("MAIN", this::forge));
    }

    /** A server that accepts connections and never answers; closing it closes them all. */
    static final class BlackHole implements AutoCloseable
    {

        private final ServerSocket server;

        private final List<java.net.Socket> held = new java.util.ArrayList<>();

        BlackHole() throws IOException
        {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(this::acceptForever);
            acceptor.setDaemon(true);
            acceptor.start();
        }


        @SuppressWarnings("PMD.CloseResource") // every accepted socket is closed by close()
        private void acceptForever()
        {
            try
            {
                while (!server.isClosed())
                {
                    java.net.Socket socket = server.accept(); // accept, then never answer
                    synchronized (held)
                    {
                        held.add(socket);
                    }
                }
            }
            catch (IOException e)
            {
                assertTrue(server.isClosed(), "the black hole only stops when closed: " + e);
            }
        }


        int port()
        {
            return server.getLocalPort();
        }


        @Override
        @SuppressWarnings("PMD.CloseResource") // this IS the close of every held socket
        public void close() throws IOException
        {
            server.close();
            synchronized (held)
            {
                for (java.net.Socket socket : held)
                {
                    socket.close();
                }
            }
        }
    }

    @Test
    void aRemoteThatNeverAnswersTimesOut() throws IOException
    {
        // security review L11: no transport timeout parked the request (and the lock) for ever.
        // A workspace's one transport of its own is the push (it fetches through the store).
        try (BlackHole blackHole = new BlackHole())
        {
            String url = "http://127.0.0.1:" + blackHole.port() + "/acme/rules.git";
            try (Workspace slow = Workspace.create(tmp.resolve("ws-black-hole"), url, "main",
                    "main", store, store.refreshNow(null), hooks, 2))
            {
                slow.createBranch("feature", this::forge);
                slow.write(RemoteRepo.CHECK_A, "edited\n".getBytes(StandardCharsets.UTF_8),
                        Workspace.blobId(slow.read(RemoteRepo.CHECK_A).orElseThrow()));
                slow.commit("edit A", "Michael", "mw@example.test");
                long t0 = System.nanoTime();
                EditorException e = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                        Duration.ofSeconds(90),
                        () -> refused("FORGE_UNAVAILABLE", () -> slow.push(null)));
                long seconds = (System.nanoTime() - t0) / 1_000_000_000L;
                assertTrue(seconds < 60, "the 2 s transport timeout ended it: " + seconds + " s");
                assertTrue(e.getMessage().startsWith("git push failed: "), e.getMessage());
            }
        }
    }

    // ---- resources, last use, deletions, transport failures -------------------------------


    /**
     * The file descriptors this JVM holds open under {@code aPrefix} (Linux {@code /proc}); the
     * test is skipped where there is no {@code /proc}. A deleted file still counts: its link reads
     * {@code <path> (deleted)}.
     */
    static long openFilesUnder(String aPrefix) throws IOException
    {
        Path fds = Path.of("/proc/self/fd");
        Assumptions.assumeTrue(Files.isDirectory(fds), "needs /proc (Linux)");
        long n = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(fds))
        {
            for (Path fd : entries)
            {
                if (target(fd).startsWith(aPrefix))
                {
                    n++;
                }
            }
        }
        return n;
    }


    /** What a descriptor link points at; empty when it was closed while the list was read. */
    private static String target(Path aFd)
    {
        try
        {
            return Files.readSymbolicLink(aFd).toString();
        }
        catch (IOException e)
        {
            return "";
        }
    }


    /** The prefix {@link #openFilesUnder} matches for everything inside {@code aDir}. */
    static String prefixOf(Path aDir) throws IOException
    {
        return aDir.toRealPath() + File.separator;
    }


    @Test
    void closingTheWorkspaceReleasesItsFiles() throws IOException, GitAPIException
    {
        // a workspace on the store holds no pack of its own; one from before the store does
        Path legacy = legacyClone();
        String prefix = prefixOf(legacy);
        try (Workspace opened = Workspace.open(legacy, store, hooks))
        {
            assertTrue(opened.headSnapshot().read(RemoteRepo.CHECK_A).isPresent());
            assertTrue(openFilesUnder(prefix) > 0, "precondition: the clone keeps its pack open");
        }
        assertEquals(0, openFilesUnder(prefix));
    }


    private Path legacyClone() throws IOException, GitAPIException
    {
        return legacyClone(remote, tmp.resolve("legacy"));
    }


    /**
     * A workspace from before the shared store, at {@code aDir}: a full clone of its own with a
     * pack of its own, no alternates.
     */
    static Path legacyClone(RemoteRepo aRemote, Path aDir) throws IOException, GitAPIException
    {
        try (Git g = Git.cloneRepository().setURI(aRemote.url()).setDirectory(aDir.toFile()).call())
        {
            StoredConfig c = g.getRepository().getConfig();
            c.setString(Workspace.EDITOR_SECTION, null, Workspace.DEFAULT_BRANCH_KEY, "main");
            c.save();
        }
        return aDir;
    }


    @Test
    void aWorkspaceOnABranchTheStoreLacksIsRefusedBeforeAnythingIsWritten()
    {
        Path dir = tmp.resolve("ws-no-branch");
        assertThrows(IOException.class, () -> Workspace.create(dir, remote.url(), "nope", store,
                store.refreshNow(null), hooks));
        assertFalse(Files.exists(dir), "refused before anything was written");
    }


    /**
     * TS-12d: a clone that fails after its fetch with a JGit failure (here the default branch's
     * creation) closes the repository it opened, whose pack is open by then.
     */
    @Test
    void aCloneWhoseBranchCreateFailsClosesItsRepository() throws IOException
    {
        openFilesUnder(prefixOf(tmp)); // skips here, not inside the clone, where there is no /proc
        Path dir = tmp.resolve("ws-branch-create-fails");
        AtomicLong openAtFailure = new AtomicLong(-1);
        IOException e = assertThrows(IOException.class,
                () -> Workspace.create(dir, remote.url(), RemoteRepo.DEFAULT_BRANCH,
                        RemoteRepo.DEFAULT_BRANCH, store, store.refreshNow(null), hooks,
                        Workspace.DEFAULT_GIT_TIMEOUT_SECONDS, op ->
                        {
                            if (Workspace.OP_BRANCH_CREATE.equals(op))
                            {
                                openAtFailure.set(openFilesQuietly(dir));
                                throw new WrongRepositoryStateException("planted: no branch");
                            }
                        }));
        assertEquals("building the workspace failed: planted: no branch", e.getMessage());
        assertEquals(0, openAtFailure.get(),
                "a workspace on the shared store holds no file of its own open: its history is "
                        + "the store's, read through the alternates");
        assertEquals(0, openFilesUnder(prefixOf(dir)), "the repository is closed");
    }


    /**
     * TS-12d: a merge that FAILS (a JGit failure, not a conflict) after it touched the working tree
     * resets to the pre-merge HEAD, so the tree is left exactly as before the update.
     */
    @Test
    void aMergeThatFailsResetsToThePreMergeHead() throws IOException, GitAPIException
    {
        Path dir = tmp.resolve("ws-merge-fails");
        try (Workspace hooked = Workspace.create(dir, remote.url(), RemoteRepo.DEFAULT_BRANCH,
                RemoteRepo.DEFAULT_BRANCH, store, store.refreshNow(null), hooks,
                Workspace.DEFAULT_GIT_TIMEOUT_SECONDS, op ->
                {
                    if (Workspace.OP_MERGE.equals(op))
                    {
                        // what a merge that wrote part of the tree and then failed leaves behind
                        writeQuietly(dir.resolve(RemoteRepo.CHECK_A), "Core: half merged\n");
                        throw new WrongRepositoryStateException("planted: merge failed");
                    }
                }))
        {
            hooked.createBranch("feature", this::forge);
            String before = new String(hooked.read(RemoteRepo.CHECK_A).orElseThrow(),
                    StandardCharsets.UTF_8);
            ObjectId pre = hooked.head();
            remote.commitAndPush("main", Map.of(RemoteRepo.CHECK_F, "Core: upstream\n"),
                    "upstream");
            EditorException e = refused("GIT_FAILED", () -> hooked.updateFrom("main", this::forge));
            assertEquals("merging origin/main failed: planted: merge failed", e.getMessage());
            assertEquals(pre, hooked.head(), "reset to the pre-merge HEAD");
            assertEquals(before, new String(hooked.read(RemoteRepo.CHECK_A).orElseThrow(),
                    StandardCharsets.UTF_8), "the half-merged file is restored");
            assertTrue(hooked.status().isClean(), "nothing of the failed merge is left behind");
        }
    }


    private static long openFilesQuietly(Path aDir)
    {
        try
        {
            return openFilesUnder(prefixOf(aDir));
        }
        catch (IOException e)
        {
            throw new UncheckedIOException(e);
        }
    }


    private static void writeQuietly(Path aFile, String aText)
    {
        try
        {
            Files.writeString(aFile, aText);
        }
        catch (IOException e)
        {
            throw new UncheckedIOException(e);
        }
    }


    @Test
    void aCloneWhoseRepositoryCannotEvenBeCreatedIsAnIoFailure() throws IOException
    {
        // .git is a plain file: the init itself fails, before there is anything to close
        Path dir = Files.createDirectories(tmp.resolve("ws-blocked"));
        Files.writeString(dir.resolve(".git"), "not a repository\n");
        IOException e = assertThrows(IOException.class, () -> Workspace.create(dir, remote.url(),
                "main", store, store.refreshNow(null), hooks));
        assertTrue(e.getMessage().startsWith("building the workspace failed"), e.getMessage());
    }


    @Test
    void lastUseIsTheMarkersTimeElseTheDirectorys() throws IOException
    {
        Instant marked = Instant.parse("2024-01-02T03:04:05Z");
        Path marker = ws.directory().resolve(".git").resolve(Workspace.LAST_USED_MARKER);
        Files.setLastModifiedTime(marker, FileTime.from(marked));
        assertEquals(marked, ws.lastUsed());
        Files.delete(marker);
        Instant dir = Instant.parse("2023-05-06T07:08:09Z");
        Files.setLastModifiedTime(ws.directory(), FileTime.from(dir));
        assertEquals(dir, ws.lastUsed(), "no marker: the directory's time");
    }


    @Test
    void aDeletedBranchLeavesNoPushRecordOnDisk() throws IOException
    {
        onFeatureWithOneCommit();
        ws.push(null);
        ws.switchBranch("main");
        Path config = ws.directory().resolve(".git").resolve("config");
        assertTrue(Files.readString(config).contains(Workspace.PUSHED_SECTION + " \"feature\""),
                "precondition: the push is recorded");
        ws.deleteBranch("feature");
        String saved = Files.readString(config);
        assertFalse(saved.contains(Workspace.PUSHED_SECTION + " \"feature\""), saved);
        assertFalse(saved.contains("[branch \"feature\"]"), saved);
    }


    @Test
    void aDeletedFileIsCommittedAsADeletion() throws IOException
    {
        ws.createBranch("feature", this::forge);
        Files.delete(ws.directory().resolve(RemoteRepo.CHECK_A));
        ws.commit("drop A", "Michael", "mw@example.test");
        assertTrue(ws.status().isClean(), ws.status().toString());
        assertTrue(ws.headSnapshot().read(RemoteRepo.CHECK_A).isEmpty(),
                "HEAD no longer holds the file");
        assertTrue(ws.headSnapshot().read(RemoteRepo.CHECK_B).isPresent(), "the others stay");
    }


    @Test
    void anUnreachableRemoteIsAForgeFailureWithItsCause() throws IOException
    {
        int port;
        try (ServerSocket closed = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()))
        {
            port = closed.getLocalPort();
        }
        onFeatureWithOneCommit();
        ws.close();
        try (Git git = Git.open(tmp.resolve("ws").toFile()))
        {
            StoredConfig c = git.getRepository().getConfig();
            c.setString("remote", Workspace.ORIGIN, "url",
                    "http://127.0.0.1:" + port + "/acme/rules.git");
            c.save();
        }
        ws = Workspace.open(tmp.resolve("ws"), store, hooks);
        EditorException e = refused("FORGE_UNAVAILABLE", () -> ws.push(null));
        assertInstanceOf(org.eclipse.jgit.api.errors.TransportException.class, e.getCause());
        assertTrue(e.getMessage().startsWith("git push failed: "), e.getMessage());
    }


    /**
     * Lane-2 review L1: a write that fails after its temporary file was written leaves no temporary
     * file behind (for {@code package-standards.json} it would lie outside every tracked set: never
     * discarded, the tree never clean). Forced: the target is a non-empty directory, so the
     * temporary file is written and the move over the target fails.
     */
    @Test
    void aFailedWriteLeavesNoTemporaryFile() throws IOException
    {
        Path target = Files.createDirectories(tmp.resolve("a-directory-in-the-way"));
        Files.writeString(target.resolve("inside"), "x");
        assertThrows(IOException.class,
                () -> Workspace.replace(target, "new".getBytes(StandardCharsets.UTF_8)));
        assertFalse(Files.exists(Workspace.tmpOf(target)), "the temporary file is deleted");
        assertTrue(Files.isRegularFile(target.resolve("inside")), "the target is untouched");
    }
}
