package com.az.gitember.data;

import com.az.gitember.service.Context;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.beans.PropertyChangeListener;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A repository without submodules must still fire {@link Context#PROP_SUBMODULES} after a refresh.
 * Otherwise, when you switch from a superproject to its submodule (empty list -> empty list),
 * {@code PropertyChangeSupport} drops the event as "unchanged", the tree keeps showing the
 * superproject's submodules, and submodule actions run against the wrong repository
 * ("Entry not found by path: manual").
 */
class ProjectSubmodulesEventTest {

    private Path repoDir;
    private Project project;
    private PropertyChangeListener listener;

    @BeforeEach
    void setUp() throws Exception {
        repoDir = Files.createTempDirectory("gitember-nosub-");
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            Files.writeString(repoDir.resolve("a.txt"), "a\n");
            git.add().addFilepattern("a.txt").call();
            git.commit().setMessage("init").setAuthor("T", "t@e.com").setCommitter("T", "t@e.com").call();
        }
        project = new Project(repoDir.toString(), new Date());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (listener != null) {
            Context.removePropertyChangeListener(Context.PROP_SUBMODULES, listener);
        }
        project.closeRepoService();
        try (var walk = Files.walk(repoDir)) {
            walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        }
    }

    @Test
    void updateSubmodules_firesEvenWhenListStaysEmpty() throws Exception {
        CountDownLatch fired = new CountDownLatch(1);
        listener = evt -> fired.countDown();
        Context.addPropertyChangeListener(Context.PROP_SUBMODULES, listener);

        project.updateSubmodules();

        assertTrue(fired.await(10, TimeUnit.SECONDS), "PROP_SUBMODULES was not fired for an empty list");
    }
}
