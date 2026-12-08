package com.az.gitember.service;

import com.az.gitember.data.ScmItem;
import com.az.gitember.data.WorktreeInfo;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link GitRepoService} opened on a linked worktree (GitHub issue #90). The main checkout is on
 * {@code master}, the worktree on {@code feature}; every HEAD-based operation must use the
 * worktree's HEAD, never the main checkout's.
 *
 * <p>The worktree is created with the {@code git} command-line tool, the way users create them;
 * the tests are skipped when {@code git} is not on the PATH.
 */
class GitRepoServiceWorktreeTest {

    private static final String ONLY_ON_FEATURE = "Classes/Appeal/Model/Model.m";
    private static final String SHARED = "shared.txt";

    private Path root;
    private Path mainDir;
    private Path worktreeDir;
    private GitRepoService service;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(gitCliAvailable(), "git command-line tool is required to create a linked worktree");
        root = Files.createTempDirectory("gitember-worktree-");
        mainDir = root.resolve("main");
        worktreeDir = root.resolve("feature");
        Files.createDirectories(mainDir);

        git(mainDir, "init", "-b", "master");
        Files.writeString(mainDir.resolve(SHARED), "master version\n");
        git(mainDir, "add", SHARED);
        git(mainDir, "commit", "-m", "Initial commit on master");

        git(mainDir, "worktree", "add", "-b", "feature", worktreeDir.toString());
        Files.writeString(worktreeDir.resolve(SHARED), "feature version\n");
        Path model = worktreeDir.resolve(ONLY_ON_FEATURE);
        Files.createDirectories(model.getParent());
        Files.writeString(model, "committed on feature\n");
        git(worktreeDir, "add", "-A");
        git(worktreeDir, "commit", "-m", "Feature commit");

        service = new GitRepoService(worktreeDir.resolve(".git").toString());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (service != null && service.getRepository() != null) {
            service.getRepository().close();
        }
        if (root != null && Files.exists(root)) {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void saveFileHead_readsFileThatExistsOnlyOnWorktreeBranch() throws Exception {
        String saved = service.saveFile("HEAD", ONLY_ON_FEATURE);
        assertEquals("committed on feature\n", Files.readString(Path.of(saved)));
    }

    @Test
    void saveFileHead_usesWorktreeVersionNotMainCheckoutVersion() throws Exception {
        String saved = service.saveFile("HEAD", SHARED);
        assertEquals("feature version\n", Files.readString(Path.of(saved)));
    }

    @Test
    void statusAndHead_reflectWorktreeBranch() throws Exception {
        Files.writeString(worktreeDir.resolve(ONLY_ON_FEATURE), "edited in worktree\n");

        assertEquals("refs/heads/feature", service.getHead().getName());
        List<ScmItem> statuses = service.getStatuses(null);
        assertEquals(1, statuses.size(), "only the edited file should be reported: " + statuses);
        assertEquals(ONLY_ON_FEATURE, statuses.get(0).getShortName());
        assertEquals(ScmItem.Status.MODIFIED, statuses.get(0).getAttribute().getStatus());
    }

    @Test
    void commit_landsOnWorktreeBranchAndLeavesMasterUntouched() throws Exception {
        String masterBefore = revParse(mainDir, "master");
        String featureBefore = revParse(mainDir, "feature");

        Files.writeString(worktreeDir.resolve("new.txt"), "new\n");
        service.addFileToCommitStage("new.txt");
        RevCommit commit = service.commit("Commit from worktree", "Test", "test@example.com");

        assertEquals(masterBefore, revParse(mainDir, "master"), "master must not move");
        assertEquals(commit.getName(), revParse(mainDir, "feature"), "feature must point to the new commit");
        assertEquals(featureBefore, commit.getParent(0).getName(), "parent must be the old feature tip");
        assertEquals("", git(worktreeDir, "status", "--porcelain"), "worktree must be clean after commit");
        assertEquals("", git(mainDir, "status", "--porcelain"), "main checkout must stay clean");
    }

    @Test
    void repository_usesWorktreeFolderAndSharedCommonDir() throws Exception {
        Repository repo = service.getRepository();
        assertEquals(worktreeDir.toFile().getCanonicalFile(), repo.getWorkTree().getCanonicalFile());
        assertEquals(mainDir.resolve(".git").toFile().getCanonicalFile(),
                repo.getCommonDirectory().getCanonicalFile());
        // Branches made in the main checkout are visible from the worktree.
        git(mainDir, "branch", "from-main");
        assertTrue(repo.exactRef("refs/heads/from-main") != null);
    }

    @Test
    void renameFile_movesFileInsideWorktree() throws Exception {
        service.renameFile(SHARED, "renamed.txt");
        assertTrue(Files.exists(worktreeDir.resolve("renamed.txt")));
        assertTrue(Files.exists(mainDir.resolve(SHARED)), "main checkout must not be touched");
        try (Git git = new Git(service.getRepository())) {
            assertTrue(git.status().call().getAdded().contains("renamed.txt"));
        }
    }

    @Test
    void listWorktrees_marksWorktreeServiceIsOpenOnAsCurrent() throws Exception {
        List<WorktreeInfo> fromWorktree = service.listWorktrees();
        assertEquals(2, fromWorktree.size());
        assertEquals(List.of(false, true), fromWorktree.stream().map(WorktreeInfo::isCurrent).toList(),
                "opened on the linked worktree: only it is current");
        assertTrue(fromWorktree.get(0).isMain());

        GitRepoService mainService = new GitRepoService(mainDir.resolve(".git").toString());
        try {
            List<WorktreeInfo> fromMain = mainService.listWorktrees();
            assertEquals(List.of(true, false), fromMain.stream().map(WorktreeInfo::isCurrent).toList(),
                    "opened on the main checkout: only the main worktree is current");
        } finally {
            mainService.getRepository().close();
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static String revParse(Path dir, String rev) throws Exception {
        return git(dir, "rev-parse", rev).trim();
    }

    private static boolean gitCliAvailable() {
        try {
            Process p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String git(Path workDir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git",
                "-c", "user.name=Test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false"));
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(workDir.toFile()).redirectErrorStream(true);
        pb.environment().put("GIT_CONFIG_GLOBAL", File.separatorChar == '/' ? "/dev/null" : "NUL");
        pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed:\n" + out);
        }
        return out;
    }
}
