package com.az.gitember.ui.workingcopy;

import com.az.gitember.data.ScmItem;
import com.az.gitember.service.Context;
import com.az.gitember.ui.DiffViewerWindowTxt;
import com.az.gitember.ui.support.GitFixtures;
import com.az.gitember.ui.support.SwingUiTestBase;
import org.assertj.swing.timing.Condition;
import org.assertj.swing.timing.Pause;
import org.assertj.swing.timing.Timeout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.swing.edt.GuiActionRunner.execute;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Regression test for GitHub issue #90: "Diff view fails with IllegalStateException when using
 * Worktree".
 *
 * <p>Scenario: the main repository is on {@code master}, a linked worktree is on branch
 * {@code feature}, and the worktree's branch has a file that does not exist on {@code master}
 * ({@code Classes/Appeal/Model/Model.m}, the path from the report). The file is then modified in
 * the worktree, and the user double-clicks it in the Working Copy table.
 *
 * <p>Expected: the text diff window opens with the worktree's HEAD content on the left.
 * Reported: an error dialog saying
 * {@code Cannot show diff: java.lang.IllegalStateException: Did not find expected file ...}.
 *
 * <p>The linked worktree is created with the {@code git} command-line tool, because that is how
 * users create them. The test is skipped when {@code git} is not on the PATH.
 */
class WorktreeDiffUiTest extends SwingUiTestBase {

    private static final String FILE = "Classes/Appeal/Model/Model.m";
    private static final String COMMITTED = "// committed on feature\n@implementation Model\n@end\n";
    private static final String EDITED = "// edited in worktree\n@implementation Model\n@end\n";

    private Path worktreeDir;

    @AfterEach
    void deleteWorktree() throws Exception {
        if (worktreeDir != null) {
            GitFixtures.delete(worktreeDir.getParent());
        }
    }

    @Test
    void doubleClickModifiedFileInLinkedWorktree_opensDiffInsteadOfError() throws Exception {
        assumeTrue(gitCliAvailable(), "git command-line tool is required to create a linked worktree");

        // Main repository: master has one commit and no Model.m.
        GitFixtures.commitFile(repoDir, "README.md", "main\n", "Initial commit");

        // Linked worktree on a new branch "feature", which adds Model.m. The worktree is created
        // as a sibling of the main repository, as `git worktree add ../feature` usually does.
        worktreeDir = Files.createTempDirectory("gitember-ui-worktree-").resolve("feature");
        git(repoDir, "worktree", "add", "-b", "feature", worktreeDir.toString());
        Path modelFile = worktreeDir.resolve(FILE);
        Files.createDirectories(modelFile.getParent());
        Files.writeString(modelFile, COMMITTED);
        git(worktreeDir, "add", FILE);
        git(worktreeDir, "-c", "user.name=UI Test", "-c", "user.email=ui-test@example.com",
                "commit", "-m", "Add model on feature");

        // Make Model.m MODIFIED in the worktree (the double-click opens a diff only for MODIFIED/CHANGED).
        Files.writeString(modelFile, EDITED);

        assertTrue(Files.isRegularFile(worktreeDir.resolve(".git")),
                "a linked worktree has a .git FILE, not a directory");

        // "Switch to the specific worktree": open the worktree folder as the active project.
        openRepo(worktreeDir);
        window.menuItemWithPath("Working copy", "Refresh").click();
        Pause.pause(new Condition(FILE + " to appear as MODIFIED in working copy") {
            @Override
            public boolean test() {
                return Context.getStatusList() != null && Context.getStatusList().stream()
                        .anyMatch(i -> FILE.equals(i.getShortName())
                                && i.getAttribute() != null
                                && ScmItem.Status.MODIFIED.equals(i.getAttribute().getStatus()));
            }
        }, Timeout.timeout(10_000));

        // Double-click the path column (column 3); columns 0 and 1 do not open a diff.
        window.table("workingCopyTable").cell(FILE).doubleClick();

        Pause.pause(new Condition("diff window or error dialog to appear") {
            @Override
            public boolean test() {
                return execute(() -> findDiffWindow() != null || findErrorMessage() != null);
            }
        }, Timeout.timeout(10_000));

        String error = execute(WorktreeDiffUiTest::findErrorMessage);
        DiffViewerWindowTxt diffWindow = execute(WorktreeDiffUiTest::findDiffWindow);
        try {
            assertNull(error, "double-click on a modified file in a linked worktree showed an error "
                    + "dialog instead of the diff (issue #90): " + error);
            assertNotNull(diffWindow, "diff window should be open");
        } finally {
            execute(() -> {
                closeErrorDialogs();
                if (diffWindow != null) {
                    diffWindow.dispose();
                }
                return null;
            });
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static DiffViewerWindowTxt findDiffWindow() {
        return Arrays.stream(Frame.getFrames())
                .filter(f -> f instanceof DiffViewerWindowTxt && f.isShowing())
                .map(f -> (DiffViewerWindowTxt) f)
                .findFirst()
                .orElse(null);
    }

    /** The message of a showing JOptionPane dialog, or null when there is none. */
    private static String findErrorMessage() {
        for (Window w : Window.getWindows()) {
            if (w instanceof JDialog d && d.isShowing()) {
                JOptionPane pane = findOptionPane(d.getContentPane());
                if (pane != null) {
                    return String.valueOf(pane.getMessage());
                }
            }
        }
        return null;
    }

    private static void closeErrorDialogs() {
        for (Window w : Window.getWindows()) {
            if (w instanceof JDialog d && d.isShowing() && findOptionPane(d.getContentPane()) != null) {
                d.dispose();
            }
        }
    }

    private static JOptionPane findOptionPane(Container c) {
        if (c instanceof JOptionPane p) {
            return p;
        }
        for (Component child : c.getComponents()) {
            if (child instanceof Container cc) {
                JOptionPane p = findOptionPane(cc);
                if (p != null) {
                    return p;
                }
            }
        }
        return null;
    }

    private static boolean gitCliAvailable() {
        try {
            Process p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void git(Path workDir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(workDir.toFile())
                .redirectErrorStream(true);
        // Don't let the developer's global git config (hooks, signing, templates) affect the fixture.
        pb.environment().put("GIT_CONFIG_GLOBAL", File.separatorChar == '/' ? "/dev/null" : "NUL");
        pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed:\n" + out);
        }
    }
}
