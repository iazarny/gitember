# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

Gitember is a Git GUI client (Swing + FlatLaf, JGit 7.8) built with Maven. Entry point: `com.az.gitember.App` → `ui.MainFrame`.

## Commands

```bash
mvn compile                          # compile
mvn exec:java                        # run the app
mvn test                             # unit + service tests (UI suite excluded)
mvn test -Dtest=GitRepoServiceTest   # single test class (add #method for one method)
mvn verify                           # also runs the AssertJ-Swing UI suite via failsafe
mvn package -DskipTests              # fat jar: target/gitember-<version>-boot.jar

# a single UI test
mvn verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=WorktreeDiffUiTest
```

UI test gotchas:
- The UI suite must run on **JDK ≤ 25**. JDK 26+ removed `java.applet.Applet`, which AssertJ Swing touches when it starts the Robot. Pin `JAVA_HOME` to a JDK 21 for `mvn verify`, because Maven may pick a newer default JDK.
- UI tests are selected by `@Tag("ui")`; surefire excludes that tag and failsafe includes only it. Don't pass `-Dgroups=ui` on the command line, because that makes surefire run zero tests.
- Check the `Running com.az...` lines in the output, not only `BUILD SUCCESS`; a misconfigured include pattern has silently run zero tests before.
- On macOS the IDE/terminal running the tests needs Accessibility permission, or Robot clicks do nothing.

## Architecture

**Layers** (packages under `com.az.gitember`):
- `service.GitRepoService`: a facade over JGit, roughly 5k lines. Nearly every git operation lives here, one instance per repository. Linked worktrees are opened on the worktree's own git dir with the main `.git` as JGit's common dir. So `repository.getDirectory()` is the per-worktree dir, `getCommonDirectory()` is the shared `.git` (refs, objects, config, stash log), and `getWorkTree()` is the checkout folder. Never derive paths by string-replacing `.git`.
- `data.Project`: one opened repository. It owns its `GitRepoService` (`project.getGitRepoService()`), the file watcher (`service.ProjectWatcher`), and per-repo state such as branches, status list, plot commits and search index. Prefer it over `GitRepoService.of(path)`, which opens a transient, uncached instance.
- `service.Context`: static global state. It holds the active `Project`, the `Settings`, the active workspace, and a single `PropertyChangeSupport` bus. `Context.init(path)` opens a repo and fires `PROP_REPOSITORY_PATH`. UI panels subscribe to `PROP_*` events (status list, branches, stash, plot commits, ...) rather than calling each other. `Context.getGitRepoService()` is the active project's service.
- `handler.*`: user actions. Long-running ones extend `AbstractAsyncHandler<T>` (`doInBackground` runs on a `SwingWorker`, `onSuccess`/`onError` on the EDT, and it reports progress to the status bar).
- `ui.*`, `dialog.*`, `component.*`: Swing views. `MainFrame.wireActions()` connects menu/toolbar items to handlers. `MainMenuBar` holds both the menus and the toolbar buttons and is embedded in the FlatLaf title bar. Its `add*Listener` methods register on both the button and the menu item.
- Workspaces (`ui.workspace`, `Workspace*Service`): a group of repositories with aggregated status and cross-repo pull/push/commit/branch/merge.
- `service.DocGenService` produces the equivalent git command line for each JGit command (`addCommandLine(docGen.commandLine(cmd))` in `GitRepoService`); this backs the "show git commands" feature.
- Optional local AI (Ollama via langchain4j): `LlmCommitMessageService`, `LlmDiffDescriptionService`, `OllamaManager`; secret detection in `service.detector`; issue trackers (Jira, Linear) in `service.tracker`.

**Threading:** do git work off the EDT (handlers or `SwingWorker`) and touch Swing only on the EDT.

## Conventions

- **i18n:** every user-visible string goes through `service.I18n` (`I18n.t(key, args...)`). Add new keys to `src/main/resources/i18n/messages.properties` **and** `messages_uk.properties` / `messages_es.properties`; `I18nTest` checks key and placeholder parity and that every `I18n.t("…")` key exists. Values are `MessageFormat`, so write `''` for an apostrophe. Don't translate log messages, `ScmItem.Status` values (logic compares them), LLM prompts or git protocol strings. Tests that assert English text must call `I18n.init("en")`, because the OS locale may not be English.
- Some source files use CRLF line endings; preserve them when editing with scripts.

## Tests

- Service tests build real temp repositories on disk with JGit (see `GitRepoServiceTest`); tests that need linked worktrees use the `git` CLI and skip when it is absent.
- UI tests extend `ui.support.SwingUiTestBase`. It sandboxes `user.home`, creates a temp repo with `ui.support.GitFixtures`, and starts a fresh `MainFrame`. Keep one `@Test` per UI class, because `MainFrame`/`Context` static state is clean only per forked JVM. Set up prerequisite state through service or JGit calls (for example `openRepo(dir)` calls `Context.init`) rather than driving `JFileChooser`. Find components by `setName(...)` names, and prefer menu paths over clicking buttons in the frame body.
- Manual and automation test plans are in `test/` (`Automation.md`, `Gitember_Detailed_Manual_Test_Plan.md`).
