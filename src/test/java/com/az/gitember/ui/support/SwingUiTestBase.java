package com.az.gitember.ui.support;

import com.az.gitember.service.Context;
import com.az.gitember.service.I18n;
import com.az.gitember.ui.MainFrame;
import org.apache.commons.lang3.StringUtils;
import org.assertj.swing.core.BasicRobot;
import org.assertj.swing.core.Robot;
import org.assertj.swing.edt.FailOnThreadViolationRepaintManager;
import org.assertj.swing.fixture.FrameFixture;
import org.assertj.swing.timing.Condition;
import org.assertj.swing.timing.Pause;
import org.assertj.swing.timing.Timeout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Path;

import static org.assertj.swing.edt.GuiActionRunner.execute;

/**
 * Base class for AssertJ-Swing UI tests: launches a fresh {@link MainFrame} against a real
 * temp on-disk repo (via {@link GitFixtures}) and a sandboxed {@code user.home} so the suite
 * never touches the developer's real {@code ~/.gitember} settings.
 *
 * <p>One {@code @Test} method per subclass is strongly recommended: {@code MainFrame} and
 * {@code Context} hold static/singleton state that is only guaranteed clean per forked JVM
 * (see the {@code reuseForks=false} failsafe config), not per test method.
 */
@Tag("ui")
@ExtendWith(SwingUiTestBase.ScreenshotOnFailure.class)
public abstract class SwingUiTestBase {

    protected Path repoDir;
    protected Path fakeHome;
    protected Robot robot;
    protected FrameFixture window;

    @BeforeAll
    static void setUpOnce() {
        FailOnThreadViolationRepaintManager.install();
        // Fixtures look components up by their English texts; don't follow the OS language.
        I18n.init("en");
    }

    @BeforeEach
    void setUpRobotAndRepo() throws Exception {
        // Sandbox settings persistence so the UI suite never reads/writes the developer's
        // real ~/.gitember/gitember2.json.
        fakeHome = java.nio.file.Files.createTempDirectory("gitember-ui-home-");
        System.setProperty("user.home", fakeHome.toString());

        repoDir = GitFixtures.newInitializedRepo();
        // IDE runners execute every test class in one JVM (Maven forks per class). A MainFrame
        // left over from a previous class predates the new robot's AWT hierarchy, so the robot
        // would see the frame but none of its components. Always start from a fresh frame.
        discardMainFrameSingleton();
        robot = BasicRobot.robotWithNewAwtHierarchy();

        JFrame frame = execute(() -> {
            Context.readSettings();
            MainFrame f = MainFrame.getInstance();
            f.init();
            return f;
        });
        window = new FrameFixture(robot, frame);
        window.show();
        openRepo(repoDir);
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            window.cleanUp();
        } finally {
            GitFixtures.delete(repoDir);
            GitFixtures.delete(fakeHome);
        }
    }

    private static void discardMainFrameSingleton() throws Exception {
        java.lang.reflect.Field field = MainFrame.class.getDeclaredField("instance");
        field.setAccessible(true);
        execute(() -> {
            MainFrame old = (MainFrame) field.get(null);
            if (old != null) {
                old.dispose();
                field.set(null, null);
            }
            // Context is static too: drop the previous frame's listeners (only UI components
            // subscribe) and leave any workspace a previous test opened.
            Context.setWorkspace(null);
            for (java.beans.PropertyChangeListener l : contextListeners().getPropertyChangeListeners()) {
                if (l instanceof java.beans.PropertyChangeListenerProxy p) {
                    contextListeners().removePropertyChangeListener(p.getPropertyName(), p.getListener());
                } else {
                    contextListeners().removePropertyChangeListener(l);
                }
            }
            return null;
        });
    }

    private static java.beans.PropertyChangeSupport contextListeners() throws Exception {
        java.lang.reflect.Field pcs = Context.class.getDeclaredField("pcs");
        pcs.setAccessible(true);
        return (java.beans.PropertyChangeSupport) pcs.get(null);
    }

    /**
     * Opens {@code dir} as the active repository by calling {@link Context#init(String)}
     * directly on this (background) thread — exactly what {@code OpenRepoHandler} does from
     * its {@code SwingWorker.doInBackground()} in the real app.
     *
     * <p>Driving this through the actual File -> Open Repository... menu + {@code JFileChooser}
     * was tried and dropped: a directories-only {@code JFileChooser} needs a real filesystem
     * click/selection to populate {@code getSelectedFile()} (typing a path into the filename
     * field and clicking Approve isn't enough), which makes it a UI-robustness problem of its
     * own and isn't what these tests are about. Opening a repo isn't the behavior under test
     * here — staging, committing, branching, etc. are — so we skip straight to the state those
     * tests need, the same way {@code ConflictFixtures}-style direct-JGit setup is used
     * elsewhere for prerequisite state that isn't the focus of a given test.
     */
    protected void openRepo(Path dir) throws Exception {
        // OpenRepoHandler / OpenRecentProjectHandler create the working-copy (and related)
        // panels before Context.init fires tree-selection and status listeners. Skipping that
        // leaves workingCopyPanel null and NPEs on the EDT when the working-copy node is selected.
        execute(() -> {
            MainFrame frame = MainFrame.getInstance();
            frame.swithToTheProjectView();
            frame.getToolBar().setVisible(true);
            return null;
        });

        Context.init(dir.toFile().getAbsolutePath());

        // Context.getRepositoryPath() returns the active project's .git dir, not the working
        // tree path we passed in above, so just confirm a project actually got activated.
        Pause.pause(new Condition("repository to open") {
            @Override
            public boolean test() {
                return StringUtils.isNoneEmpty(Context.getProjectFolder());
            }
        }, Timeout.timeout(10_000));

        // ContentPanel swaps its single child in/out on view switches, so the working-copy
        // table/tree/etc. only exist in the component hierarchy once this view is active.
        execute(() -> {
            MainFrame.getInstance().activateProjectWorkingCopy();
            return null;
        });
    }

    static final class ScreenshotOnFailure implements TestWatcher {
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            try {
                BufferedImage img = new java.awt.Robot().createScreenCapture(
                        new Rectangle(Toolkit.getDefaultToolkit().getScreenSize()));
                File out = new File("target/ui-test-screenshots",
                        context.getDisplayName().replaceAll("\\W+", "_") + ".png");
                out.getParentFile().mkdirs();
                ImageIO.write(img, "png", out);
            } catch (Exception ignored) {
                // best-effort diagnostics only
            }
        }
    }
}
