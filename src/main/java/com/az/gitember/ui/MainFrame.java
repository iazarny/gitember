package com.az.gitember.ui;

import com.az.gitember.service.I18n;
import com.az.gitember.data.*;
import com.az.gitember.dialog.*;
import com.az.gitember.handler.*;
import com.az.gitember.handler.CreateBranchHandler;
import com.az.gitember.handler.LfsFetchHandler;
import com.az.gitember.service.Context;
import com.az.gitember.service.GitRepoService;
import com.az.gitember.service.GitemberUtil;
import com.az.gitember.ui.mainframe.*;
import com.az.gitember.ui.maintree.CellRenderer;
import com.az.gitember.ui.maintree.MainTreePanel;
import com.az.gitember.ui.workspace.WorkspaceDashboardPanel;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.lib.RepositoryState;

import javax.swing.*;
import javax.swing.event.TreeSelectionEvent;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreeNode;
import java.awt.*;
import java.io.File;
import java.io.FileInputStream;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

public class MainFrame extends JFrame {

    private static final Logger log = Logger.getLogger(MainFrame.class.getName());
    private static MainFrame instance;

    private  MainMenuBar menuBar;
    private  MainToolBar toolBar;
    private  MainTreePanel treePanel;
    private  ContentPanel contentPanel;
    private  StatusBar statusBar;
    private  WelcomePanel welcomePanel;

    // Main content area - switches between welcome and repo views
    private  CardLayout mainCardLayout;
    private  JPanel mainCardPanel;
    private  JSplitPane splitPane;

    public static final String CARD_WELCOME = "welcome";
    public static final String CARD_REPO = "repo";


    private  WorkingCopyPanel workingCopyPanel; // Working copy
    private  HistoryPanel historyPanel;
    private  CommitDetailPanel stashDetailPanel;
    private  PullRequestPanel pullRequestPanel;
    private  SubmodulePanel submodulePanel;
    private  ReflogPanel reflogPanel;
    private  WorkspaceDashboardPanel workspaceDashboardPanel; // Workspace dashboard (shown when the workspace root node is selected)

    private  ActiveView activeView = ActiveView.NONE;

    public static synchronized MainFrame getInstance() {
        if (instance == null) {
            instance = new MainFrame();
        }
        return instance;
    }

    private MainFrame() {
        setTitle("Gitember");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

        Dimension screenSize = Toolkit.getDefaultToolkit().getScreenSize();

        setSize(screenSize.width - 40, screenSize.height - 60);
        setLocationRelativeTo(null);

        // Set window icons — provide multiple sizes so each OS picks the best fit.
        // Windows uses 16/32/48/256; Linux uses 16/32/48/128; macOS uses the largest.
        setIconImages(loadIcons(
                "/icon/gitember-16.png",
                "/icon/gitember-20.png",
                "/icon/gitember-24.png",
                "/icon/gitember-32.png",
                "/icon/gitember-34.png",
                "/icon/gitember-36.png",
                "/icon/gitember-40.png",
                "/icon/gitember-48.png",
                "/icon/gitember-60.png",
                "/icon/gitember-64.png",
                "/icon/gitember-72.png",
                "/icon/gitember-80.png",
                "/icon/gitember-96.png",
                "/icon/gitember-256.png",
                "/icon/gitember-512.png"));

        // macOS Dock icon: use the largest available image (Java 9+ Taskbar API)
        if (java.awt.Taskbar.isTaskbarSupported()) {
            try {
                java.awt.Taskbar taskbar = java.awt.Taskbar.getTaskbar();
                if (taskbar.isSupported(java.awt.Taskbar.Feature.ICON_IMAGE)) {
                    java.net.URL dockIconUrl = getClass().getResource("/icon/gitember-512.png");
                    if (dockIconUrl != null) {
                        taskbar.setIconImage(new ImageIcon(dockIconUrl).getImage());
                    }
                }
            } catch (Exception ignored) {
            }
        }


    }

    public void init() {
        // Create components
        menuBar = new MainMenuBar();
        toolBar = new MainToolBar();
        toolBar.setVisible(false);
        treePanel = new MainTreePanel();
        contentPanel = new ContentPanel();
        statusBar = new StatusBar();

        createWelcomePanel();

        // Layout
        setJMenuBar(menuBar);

        JPanel topPanel = new JPanel(new BorderLayout());
        topPanel.add(toolBar, BorderLayout.CENTER);

        splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, treePanel, contentPanel);
        splitPane.setDividerLocation(250);

        // Card layout to switch between welcome and repo views
        mainCardLayout = new CardLayout();
        mainCardPanel = new JPanel(mainCardLayout);
        mainCardPanel.add(welcomePanel, CARD_WELCOME);
        mainCardPanel.add(splitPane, CARD_REPO);

        getContentPane().setLayout(new BorderLayout());
        getContentPane().add(topPanel, BorderLayout.NORTH);
        getContentPane().add(mainCardPanel, BorderLayout.CENTER);
        getContentPane().add(statusBar, BorderLayout.SOUTH);

        // Wire up actions
        wireActions();

        // Listen to context changes
        Context.addPropertyChangeListener(Context.PROP_WORKING_BRANCH, new WorkingBranchChangedChangeListener(this));
        Context.addPropertyChangeListener(Context.PROP_REPOSITORY_PATH, new RepoPathChangedChangeListener(this));
        Context.addPropertyChangeListener(Context.PROP_STATUS_LIST, new WorkingItemsChangedChangeListener(this));
        Context.addPropertyChangeListener(Context.PROP_WORKING_COPY_REFRESH, new WorkingItemsRefreshChangeListener(this));
        Context.addPropertyChangeListener(Context.PROP_NAVIGATE_TO_HISTORY, new NavigateToHistoryChangeListener(this));
        Context.addPropertyChangeListener(Context.PROP_NAVIGATE_TO_WORKING_COPY, new NavigateToWorkingCopyChangeListener(this));
        Context.addPropertyChangeListener(Context.PROP_SUBMODULES, new SubmodulesChangedChangeListener(this));

        // Tree selection listener
        treePanel.getTree().addTreeSelectionListener(this::onTreeSelection);

        // Reload working copy when the window regains focus (like an IDE)
        addWindowFocusListener(new java.awt.event.WindowFocusListener() {
            @Override
            public void windowGainedFocus(java.awt.event.WindowEvent e) {
                if (Context.isWorkspaceMode()) {

                    if (workspaceDashboardPanel != null && workspaceDashboardPanel.isShowing()) {
                        workspaceDashboardPanel.reloadActiveTab();
                    } else {
                        new SwingWorker<Void, Void>() {
                            @Override protected Void doInBackground() {
                                Context.updateStatus(null, true);
                                Context.updateBranches();
                                return null;
                            }
                        }.execute();
                    }
                } else {
                    new SwingWorker<Void, Void>() {
                        @Override protected Void doInBackground() {
                            Context.updateStatus(null, true);
                            Context.updateBranches();
                            return null;
                        }
                    }.execute();
                }

            }
            @Override public void windowLostFocus(java.awt.event.WindowEvent e) {}
        });


        // Set up branch context menus
        BranchContextMenuFactory contextMenuFactory = new BranchContextMenuFactory(this);
        contextMenuFactory.setWorktreeOpenAction(this::openWorktree);
        contextMenuFactory.setWorktreeRefreshAction(treePanel::refreshWorktrees);
        treePanel.setContextMenuFactory(contextMenuFactory);

        // Start with welcome screen
        refreshProjectLists();
        mainCardLayout.show(mainCardPanel, CARD_WELCOME);

        scanForRepositoriesIfNoneKnown();
        System.gc();
    }

    /**
     * First-run convenience: when the settings file lists no repository at all (missing file,
     * or a file with an empty project list and no workspaces), scan the conventional project
     * folders under $HOME in the background and fill the welcome screen with what is found.
     */
    private void scanForRepositoriesIfNoneKnown() {
        Settings settings = Context.getSettings();
        if (settings == null) {
            return;
        }
        boolean anyKnown = !settings.getProjects().isEmpty()
                || settings.getWorkspaces().stream().anyMatch(ws -> !ws.getProjects().isEmpty());
        if (anyKnown) {
            return;
        }
        new ScanRepositoriesHandler(this).execute();
    }


    private void wireActions() {
        // Open
        menuBar.addOpenListener(e -> new OpenRepoHandler(this).execute());
        toolBar.addOpenListener(e -> new OpenRepoHandler(this).execute());

        // Clone
        menuBar.addCloneListener(e -> showCloneDialog());
        toolBar.addCloneListener(e -> showCloneDialog());

        // Init
        menuBar.addInitListener(e -> showInitDialog());
        menuBar.addInitWorkspaceListener(e -> showWorkspaceDialog());

        // Pull
        menuBar.addPullListener(e -> new PullHandler(this, null).execute());
        toolBar.addPullListener(e -> new PullHandler(this, null).execute());

        // Push
        menuBar.addPushListener(e -> new PushHandler(this, null).execute());
        toolBar.addPushListener(e -> new PushHandler(this, null).execute());

        // Fetch
        menuBar.addFetchListener(e -> new FetchHandler(this).execute());
        toolBar.addFetchListener(e -> new FetchHandler(this).execute());

        // Commit
        menuBar.addCommitListener(e -> showCommitDialog());
        toolBar.addCommitListener(e -> showCommitDialog());

        // Back from a submodule to its superproject
        toolBar.addBackListener(e -> openSuperproject());


        // Create branch
        menuBar.addCreateBranchListener(e -> CreateBranchHandler.showAndExecuteFromCurrent(this));
        toolBar.addBranchListener(e -> CreateBranchHandler.showAndExecuteFromCurrent(this));

        //Merge branch
        toolBar.addMergeListener(e -> MergeBranchHandler.showAndExecute(this, null));
        menuBar.addMergeListener(e -> MergeBranchHandler.showAndExecute(this, null));


        // Interactive Rebase (from menu: prompts for a base commit SHA)
        menuBar.addInteractiveRebaseListener(e -> {
            String sha = JOptionPane.showInputDialog(this,
                    I18n.t("enterShaBaseCommitAll"),
                    I18n.t("interactiveRebase"), JOptionPane.PLAIN_MESSAGE);
            if (sha != null && !sha.isBlank()) {
                String trimmed = sha.trim();
                com.az.gitember.handler.InteractiveRebaseHandler.showAndExecute(
                        this, trimmed,
                        trimmed.substring(0, Math.min(7, trimmed.length())),
                        () -> {
                            if (historyPanel != null) {
                                historyPanel.loadHistory(null, true);
                            }
                        });
            }
        });

        //Workspace menu

        menuBar.addWorskpacePullListener(e -> new PullHandler(this, null).execute());
        menuBar.addWorskpacePushListener(e -> new PushHandler(this, null).execute());
        menuBar.addWorskpaceFetchListener(e -> new FetchHandler(this).execute());
        menuBar.addWorskpaceCommitListener(e -> showCommitDialog());
        menuBar.addWorskpaceCreateBranchListener(e -> CreateBranchHandler.showAndExecuteFromCurrent(this));
        menuBar.addWorskpaceMergeListener(e -> MergeBranchHandler.showAndExecute(this, null));

        // Working copy menu
        menuBar.addRefreshListener(e -> refreshWorkingCopy());
        menuBar.addStashListener(e -> showStashDialog());
        menuBar.addWorktreesListener(e -> showWorktreesDialog());
        menuBar.addCreateDiffListener(e -> createDiff());
        menuBar.addApplyDiffListener(e -> applyDiff());

        // Tools
        menuBar.addCompareFilesListener(e ->
                new DiffViewerWindowTxt().setVisible(true));
        menuBar.addCompareFoldersListener(e ->
                new FolderCompareWindow().setVisible(true));
        menuBar.addIndexHistoryListener(e -> {
            com.az.gitember.dialog.IndexHistoryDialog dlg =
                    new com.az.gitember.dialog.IndexHistoryDialog(this);
            dlg.setOnComplete(() -> {
                if (historyPanel != null) {
                    historyPanel.refreshLuceneState();
                }
            });
            dlg.setVisible(true);
        });
        menuBar.addStatisticsListener(e -> new StatDialog(this).setVisible(true));
        menuBar.addOpenTerminalListener(e -> openTerminalInRepo());
        menuBar.addOpenExplorerListener(e -> openExplorerInRepo());
        menuBar.addManageLfsListener(e -> new LfsManageDialog(this).setVisible(true));
        menuBar.addFetchLfsListener(e -> new LfsFetchHandler(this).execute());
        menuBar.addUploadLfsListener(e -> new com.az.gitember.handler.LfsUploadHandler(this).execute());
        menuBar.addCompressDatabaseListener(e -> new com.az.gitember.handler.CompressDatabaseHandler(this).execute());
        menuBar.addAddSubmoduleListener(e -> com.az.gitember.handler.AddSubmoduleHandler.showAndExecute(this));
        menuBar.addInitSubmodulesListener(e -> new com.az.gitember.handler.InitSubmodulesHandler(this).execute());
        menuBar.addUpdateSubmodulesListener(e -> new com.az.gitember.handler.UpdateSubmodulesHandler(this).execute());
        menuBar.addRecursiveUpdateSubmodulesListener(e ->
                new com.az.gitember.handler.UpdateSubmodulesHandler(this, true).execute());
        menuBar.addSyncSubmodulesListener(e -> ensureSubmodulePanel().syncSubmoduleUrls());

        // Project settings (author / committer identity + credentials)
        menuBar.addProjectSettingsListener(e ->
                new com.az.gitember.dialog.ProjectSettingsDialog(this).setVisible(true));

        if(!GitemberUtil.isMac()) {
            // Settings
            menuBar.addSettingsListener(e -> new SettingsDialog(this).setVisible(true));
        }


        // Recent project handlers
        menuBar.setRecentProjectHandler(new ReopenRepoHandler(this));
        menuBar.setRecentWorkspaceHandler(new OpenRecentWorkspaceHanlder(this));
        toolBar.setProjectSelectionHandler(new ReopenRepoHandler(this));
    }

    public void setActiveView(ActiveView view) {
        activeView = view;
        releaseUnusedPanels(view);
    }
    public ActiveView getActiveView()          {
        return activeView;
    }

    /**
     * True when a workspace is open <em>and</em> the aggregated workspace view is the active one
     * (as opposed to having drilled into a single repository of the workspace). Remote operations
     * (push / pull / fetch) act on the whole workspace only in this state.
     */
    public  boolean isWorkspaceActive() {
        return Context.isWorkspaceMode() && getActiveView() == ActiveView.WORKSPACE;
    }

    public void swithToTheProjectView() {
        Runnable switchView = () -> {
            boolean disposedWelcome = welcomePanel != null;
            disposeWelcomePanel();
            mainCardLayout.show(mainCardPanel, CARD_REPO);
            toolBar.setVisible(true);
            statusBar.setInfoButtonVisible(true);
            if (disposedWelcome) {
                System.gc();
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            switchView.run();
        } else {
            SwingUtilities.invokeLater(switchView);
        }
    }

    public StatusBar getStatusBar() {
        return statusBar;
    }

    public MainTreePanel getTreePanel() {
        return treePanel;
    }

    public MainMenuBar getMainMenuBar() {
        return menuBar;
    }

    public CardLayout getMainCardLayout() {
        return mainCardLayout;
    }

    public JPanel getMainCardPanel() {
        return mainCardPanel;
    }

    public MainToolBar getToolBar() {
        return toolBar;
    }

    public WorkingCopyPanel getWorkingCopyPanel() {
        return workingCopyPanel;
    }

    public SubmodulePanel getSubmodulePanel() {
        return submodulePanel;
    }

    public HistoryPanel getHistoryPanel() {
        return historyPanel;
    }

    public WorkspaceDashboardPanel getWorkspaceDashboardPanel() {
        return ensureWorkspaceDashboardPanel();
    }

    private void createWelcomePanel() {
        if (welcomePanel == null) {
            welcomePanel = new WelcomePanel();
            welcomePanel.setOnProjectSelected(new ReopenRepoHandler(this));
            welcomePanel.setOnProjectRemoved(project -> {
                Settings settings = Context.getSettings();
                if (settings != null) {
                    settings.removeProject(project);
                    Context.saveSettings();
                    refreshProjectLists();
                }
            });
            welcomePanel.setOnWorkspaceEdit(this::showEditWorkspaceDialog);
            welcomePanel.setOnWorkspaceSelected(new OpenRecentWorkspaceHanlder(this));
            welcomePanel.setOnWorkspaceRemoved(workspace -> {
                Settings settings = Context.getSettings();
                if (settings != null) {
                    settings.getWorkspaces().remove(workspace);
                    Context.saveSettings();
                    refreshProjectLists();
                }
            });
            welcomePanel.setOnOpenRepo(() -> new OpenRepoHandler(this).execute());
            welcomePanel.setOnCloneRepo(this::showCloneDialog);
            welcomePanel.setOnInitRepo(this::showInitDialog);
            welcomePanel.setOnInitWorkspace(this::showWorkspaceDialog);
            if (mainCardPanel != null) {
                mainCardPanel.add(welcomePanel, CARD_WELCOME);
                refreshProjectLists();
            }
        }
    }

    private void disposeWelcomePanel() {
        if (welcomePanel != null) {
            mainCardPanel.remove(welcomePanel);
            welcomePanel = null;
            mainCardPanel.revalidate();
        }
    }

    public void showWelcomeView() {
        contentPanel.setContent(null);
        setActiveView(ActiveView.NONE);
        createWelcomePanel();
        mainCardLayout.show(mainCardPanel, CARD_WELCOME);
        toolBar.setVisible(false);
    }

    private WorkingCopyPanel ensureWorkingCopyPanel() {
        if (workingCopyPanel == null) {
            workingCopyPanel = new WorkingCopyPanel(statusBar);
        }
        return workingCopyPanel;
    }

    private HistoryPanel ensureHistoryPanel() {
        if (historyPanel == null) {
            historyPanel = new HistoryPanel(statusBar);
        }
        return historyPanel;
    }

    private ReflogPanel ensureReflogPanel() {
        if (reflogPanel == null) {
            reflogPanel = new ReflogPanel(statusBar);
        }
        return reflogPanel;
    }

    private CommitDetailPanel ensureStashDetailPanel() {
        if (stashDetailPanel == null) {
            stashDetailPanel = new CommitDetailPanel(statusBar);
        }
        return stashDetailPanel;
    }

    private PullRequestPanel ensurePullRequestPanel() {
        if (pullRequestPanel == null) {
            pullRequestPanel = new PullRequestPanel();
        }
        return pullRequestPanel;
    }

    private SubmodulePanel ensureSubmodulePanel() {
        if (submodulePanel == null) {
            submodulePanel = new SubmodulePanel(statusBar);
        }
        return submodulePanel;
    }

    private WorkspaceDashboardPanel ensureWorkspaceDashboardPanel() {
        if (workspaceDashboardPanel == null) {
            workspaceDashboardPanel = new WorkspaceDashboardPanel(statusBar);
            workspaceDashboardPanel.setOnCommitStateChanged(hasStaged -> {
                toolBar.setCommitEnabled(hasStaged);
                menuBar.setCommitEnabled(hasStaged);
            });
        }
        return workspaceDashboardPanel;
    }

    /**
     * Drops content panels that are not the current view so their tables,
     * commit graphs, and listeners can be collected.
     */
    void releaseUnusedPanels(ActiveView keep) {
        boolean released = false;
        if (keep != ActiveView.WORKING_COPY && workingCopyPanel != null) {
            toolBar.unmergeWorkingCopyToolbar();
            workingCopyPanel.dispose();
            workingCopyPanel = null;
            released = true;
        }
        if (keep != ActiveView.HISTORY && historyPanel != null) {
            toolBar.unmergeHistoryToolbar();
            historyPanel.dispose();
            historyPanel = null;
            released = true;
        }
        if (keep != ActiveView.REFLOG && reflogPanel != null) {
            toolBar.unmergeReflogToolbar();
            reflogPanel.dispose();
            reflogPanel = null;
            released = true;
        }
        if (keep != ActiveView.WORKSPACE && workspaceDashboardPanel != null) {
            toolBar.unmergeWorkSpaceToolbar();
            workspaceDashboardPanel.dispose();
            workspaceDashboardPanel = null;
            released = true;
        }
        if (keep != ActiveView.STASH && stashDetailPanel != null) {
            stashDetailPanel.showRevision(null);
            stashDetailPanel = null;
            released = true;
        }
        if (keep != ActiveView.PULL_REQUEST && pullRequestPanel != null) {
            toolBar.unmergePullRequestToolbar();
            pullRequestPanel = null;
            released = true;
        }
        if (keep != ActiveView.SUBMODULES && submodulePanel != null) {
            submodulePanel = null;
            released = true;
        }
        if (released) {
            System.gc();
        }
    }

    public ContentPanel getContentPanel() {
        return contentPanel;
    }

    public void addCurrentProjectToSettings() {
        Settings settings = Context.getSettings();
        Project project = Context.getActiveProject();
        if (settings == null || project == null) return;

        // Projects are interned (Settings#internAll), so this is the same instance already
        // referenced by any workspace it belongs to -- no more separate "similar" copies to sync.
        settings.addRecentProject(project);
        Context.saveSettings();
    }

    public void refreshProjectLists() {
        Settings settings = Context.getSettings();
        if (settings == null) return;

        menuBar.refreshRecent(settings.getProjects(), settings.getWorkspaces());

        Project current = Context.getCurrentProject().orElse(null);
        toolBar.refreshProjects(settings.getProjects(), current);

        // Update welcome panel (git projects + workspaces)
        if (welcomePanel != null) {
            welcomePanel.setItems(settings.getProjects(), settings.getWorkspaces());
        }

    }

    private void showCloneDialog() {
        CloneDialog dialog = new CloneDialog(this);
        dialog.setVisible(true);
        if (dialog.isConfirmed()) {
            new CloneHandler(this, dialog.getParameters()).execute();
        }
    }

    private void showWorkspaceDialog() {
        WorkspaceDialog workspaceDialog = new WorkspaceDialog(
                this, new OpenRecentWorkspaceHanlder(this));
        workspaceDialog.setVisible(true);
    }

    private void showEditWorkspaceDialog(Workspace workspace) {
        if (workspace != null) {
            WorkspaceDialog workspaceDialog = new WorkspaceDialog(
                    this, workspace, saved -> refreshProjectLists());
            workspaceDialog.setVisible(true);
        }
    }



    private void showInitDialog() {
        InitDialog dialog = new InitDialog(this);
        dialog.setVisible(true);
        if (dialog.isConfirmed()) {
            new InitHandler(this,  dialog.getParameters()).execute();
        }
    }

    private void showCommitDialog() {
        CommitDialog dialog = new CommitDialog(this);
        dialog.setVisible(true);
    }

    private boolean isResolvableRepoState() {
        if (Context.getGitRepoService() == null) return false;
        RepositoryState s = Context.getGitRepoService().getRepositoryState();
        return s == RepositoryState.MERGING_RESOLVED
                || s == RepositoryState.CHERRY_PICKING_RESOLVED
                || s == RepositoryState.REVERTING_RESOLVED;
    }

    private void refreshWorkingCopy() {
        statusBar.setStatus("Refreshing...");
        SwingWorker<Void, Void> worker = new SwingWorker<>() {
            @Override
            protected Void doInBackground() {
                Context.updateAll();
                Context.updateWorkingBranch();
                return null;
            }

            @Override
            protected void done() {
                statusBar.setStatus(I18n.t("refreshed"));
            }
        };
        worker.execute();
    }

    private void loadStashDetail(ScmRevisionInformation stash) {
        // adapt() is called for every stash entry when the stash list is built,
        // so affected items are already populated at this point.
        stashDetailPanel.showRevision(stash);
        statusBar.setStatus(I18n.t("stash", (stash.getShortMessage() != null ? stash.getShortMessage() : "")));
    }

    private void showStashDialog() {
        String message = JOptionPane.showInputDialog(this, I18n.t("stashMessage"), I18n.t("mainFrame.stash"), JOptionPane.PLAIN_MESSAGE);
        if (message == null) return; // cancelled

        statusBar.setStatus("Stashing...");
        statusBar.showProgress(true);
        SwingWorker<Void, Void> worker = new SwingWorker<>() {
            @Override
            protected Void doInBackground() throws Exception {
                Context.getGitRepoService().stash(message);
                Context.updateStash();
                Context.updateStatus(null, true);
                return null;
            }

            @Override
            protected void done() {
                statusBar.clearProgress();
                try {
                    get();
                    statusBar.setStatus(I18n.t("stashCreated"));
                } catch (Exception ex) {
                    log.log(Level.WARNING, "Stash failed", ex);
                    statusBar.setStatus(I18n.t("stashFailed", ex.getMessage()));
                    JOptionPane.showMessageDialog(MainFrame.this,
                            I18n.t("cannotStash", ex.getMessage()),
                            I18n.t("error"), JOptionPane.ERROR_MESSAGE);
                }
            }
        };
        worker.execute();
    }

    private void showWorktreesDialog() {
        com.az.gitember.dialog.WorktreesDialog dlg =
                new com.az.gitember.dialog.WorktreesDialog(this);
        dlg.setVisible(true);

        // Refresh tree so add/remove is reflected immediately
        treePanel.refreshWorktrees();

        com.az.gitember.data.WorktreeInfo toOpen = dlg.getSelectedToOpen();
        if (toOpen != null) {
            openWorktree(toOpen.getPath());
        }
    }

    private void openWorktree(String path) {
        statusBar.setStatus(I18n.t("openingWorktree", path));
        statusBar.showProgress(true);
        SwingWorker<Void, Void> worker = new SwingWorker<>() {
            @Override protected Void doInBackground() throws Exception {
                Context.init(path);
                return null;
            }
            @Override protected void done() {
                statusBar.clearProgress();
                try {
                    get();
                    addCurrentProjectToSettings();
                    refreshProjectLists();
                    statusBar.setStatus(I18n.t("worktreeOpened", path));
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    log.log(Level.WARNING, "Failed to open worktree", cause);
                    statusBar.setStatus(I18n.t("failedToOpenWorktree", cause.getMessage()));
                    JOptionPane.showMessageDialog(MainFrame.this,
                            I18n.t("cannotOpenWorktree", cause.getMessage()),
                            I18n.t("error"), JOptionPane.ERROR_MESSAGE);
                }
            }
        };
        worker.execute();
    }

    private void createDiff() {
        statusBar.setStatus(I18n.t("creatingDiff"));
        SwingWorker<String, Void> worker = new SwingWorker<>() {
            @Override
            protected String doInBackground() {
                return Context.getGitRepoService().createDiff();
            }

            @Override
            protected void done() {
                try {
                    String diff = get();
                    if (diff == null || diff.isBlank()) {
                        statusBar.setStatus(I18n.t("noDifferencesFound"));
                        return;
                    }
                    statusBar.setStatus(I18n.t("diffCreated"));
                    FileViewerWindow viewer = new FileViewerWindow(I18n.t("workingCopyDiff"), diff, "diff.patch");
                    viewer.setVisible(true);
                } catch (Exception ex) {
                    log.log(Level.WARNING, "Create diff failed", ex);
                    statusBar.setStatus(I18n.t("createDiffFailed"));
                }
            }
        };
        worker.execute();
    }

    private void applyDiff() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(I18n.t("selectPatchFileApply"));
        chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(
                I18n.t("patchDiffFilesPatchDiff"), "patch", "diff"));
        chooser.setAcceptAllFileFilterUsed(true);

        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;

        File patchFile = chooser.getSelectedFile();
        statusBar.setStatus(I18n.t("applyingPatch", patchFile.getName()));
        statusBar.showProgress(true);

        SwingWorker<List<String>, Void> worker = new SwingWorker<>() {
            @Override
            protected List<String> doInBackground() throws Exception {
                try (FileInputStream fis = new FileInputStream(patchFile)) {
                    return Context.getGitRepoService().applyDiff(fis);
                }
            }

            @Override
            protected void done() {
                statusBar.clearProgress();
                try {
                    List<String> applied = get();
                    Context.updateStatus(null, true);
                    statusBar.setStatus(I18n.t("patchAppliedFileSModified", applied.size()));

                    // Build result message
                    StringBuilder sb = new StringBuilder();
                    sb.append(I18n.t("patchAppliedSuccessfully"));
                    if (applied.isEmpty()) {
                        sb.append(I18n.t("noFilesWereModified"));
                    } else {
                        sb.append(I18n.t("modifiedFiles")).append(applied.size()).append("):\n");
                        for (String path : applied) {
                            sb.append("  ").append(path).append("\n");
                        }
                    }
                    JOptionPane.showMessageDialog(MainFrame.this,
                            sb.toString(), I18n.t("applyPatch"), JOptionPane.INFORMATION_MESSAGE);
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    log.log(Level.WARNING, "Apply diff failed", cause);
                    statusBar.setStatus(I18n.t("applyDiffFailed", cause.getMessage()));
                    JOptionPane.showMessageDialog(MainFrame.this,
                            I18n.t("cannotApplyPatch", cause.getMessage()),
                            I18n.t("error"), JOptionPane.ERROR_MESSAGE);
                }
            }
        };
        worker.execute();
    }

    public void setRepoActionsEnabled(boolean enabled) {
        menuBar.setRepoActionsEnabled(enabled);
        toolBar.setRepoActionsEnabled(enabled);
    }

    public void setWorkspaceActionsEnabled(boolean enabled) {
        menuBar.setWorkspaceActionEnabled(enabled);
        //toolBar.setRepoActionsEnabled(enabled);
    }


    public boolean isCommitEnabled() {
        boolean commitEnabled = false;
        if (Context.isWorkspaceMode()) {
            if (getActiveView() == ActiveView.WORKSPACE) {
                for (Project project : Context.getWorkspace().getProjects()) {
                    GitRepoService svc = project.getGitRepoService();
                    if (svc.hasStaged() || svc.canAmend()) {
                        commitEnabled = true;
                        break;
                    }
                }
            } else {
                commitEnabled = hasStagedWorkingCopyItems() || isResolvableRepoState()
                        || (Context.getGitRepoService() != null && Context.getGitRepoService().canAmend());
            }

        } else {
            commitEnabled = hasStagedWorkingCopyItems() || isResolvableRepoState()
                    || (Context.getGitRepoService() != null && Context.getGitRepoService().canAmend());
        }
        return commitEnabled;
    }

    private boolean hasStagedWorkingCopyItems() {
        return workingCopyPanel != null && workingCopyPanel.hasStagedItems();
    }

    /**
     * Recomputes the enabled state of the Pull / Push / Fetch buttons for workspace mode.
     * Pull and Fetch are enabled when at least one project has a remote URL; Push additionally
     * requires at least one project with a remote to have an unpushed HEAD commit. The per-project
     * git reads run off the EDT; the buttons are updated on the EDT once the scan completes.
     */
    private void updateWorkspaceRemoteActions() {
        if (isWorkspaceActive()) {
            java.util.List<Project> projects = new java.util.ArrayList<>(
                    Context.getWorkspace() == null ? List.of() : Context.getWorkspace().getProjects());
            toolBar.setPullEnabled(false);
            toolBar.setPushEnabled(false);
            toolBar.setFetchEnabled(false);
            menuBar.setWorkspacePullEnabled(false);
            menuBar.setWorkspacePushEnabled(false);
            menuBar.setWorkspaceFetchEnabled(false);
            if (projects.isEmpty()) {
                return;
            }
            new SwingWorker<boolean[], Void>() {
                @Override
                protected boolean[] doInBackground() {
                    boolean hasRemote = false;
                    boolean hasUnpushed = false;
                    for (Project project : projects) {
                        try {
                            GitRepoService svc = project.getGitRepoService();
                            if (!svc.isRepositoryHasRemoteUrl()) {
                                continue;
                            }
                            hasRemote = true;
                            CommitInfo head = svc.getHead();
                            if (head.getSha() != null && svc.isCommitUnpushed(head.getSha())) {
                                hasUnpushed = true;
                            }
                        } catch (Exception ex) {
                            log.log(Level.FINE, "Cannot read remote state for " + project, ex);
                        }
                        if (hasRemote && hasUnpushed) break; // nothing left to learn
                    }
                    return new boolean[]{hasRemote, hasUnpushed};
                }

                @Override
                protected void done() {
                    try {
                        boolean[] state = get();
                        toolBar.setPullEnabled(state[0]);
                        toolBar.setFetchEnabled(state[0]);
                        toolBar.setPushEnabled(state[1]);
                        menuBar.setWorkspacePullEnabled(state[0]);
                        menuBar.setWorkspaceFetchEnabled(state[0]);
                        menuBar.setWorkspacePushEnabled(state[1]);
                    } catch (Exception ex) {
                        log.log(Level.FINE, "Cannot update workspace remote actions", ex);
                    }
                }
            }.execute();
        }

    }

    /**
     * Refreshes the workspace dashboard and the remote-action buttons after a workspace-wide
     * push / pull / fetch. Called by the corresponding handlers once their operation completes.
     */
    public void refreshWorkspaceView() {
        if (isWorkspaceActive() && workspaceDashboardPanel != null) {
            workspaceDashboardPanel.reloadActiveTab();
            updateWorkspaceRemoteActions();
        }

    }

    /**
     * Reloads the sidebar branches/tags/stashes subtree for every project a workspace-wide
     * operation touched successfully. Shared by handlers whose per-project operation can change
     * refs (create branch, fetch, pull, …) so the tree doesn't go stale until the next full rebuild.
     */
    public void refreshWorkspaceProjectBranches(List<? extends ProjectOperationResult<?>> results) {
        for (ProjectOperationResult<?> result : results) {
            if (result.isSuccess()) {
                treePanel.refreshProjectBranches(result.getProject());
            }
        }
    }



    /**
     * Shows or hides the toolbar's Back button depending on whether the active repository is
     * a submodule. Called on every repository change.
     */
    public void updateSuperprojectNavigation() {
        toolBar.setSuperproject(Context.isWorkspaceMode() ? null
                : Context.getCurrentProject().flatMap(Project::getSuperprojectFolder).orElse(null));
    }

    /** Re-opens the superproject of the active submodule; does nothing for a top-level repo. */
    public void openSuperproject() {
        Context.getCurrentProject()
                .flatMap(Project::getSuperprojectFolder)
                .ifPresent(this::openProjectFolder);
    }

    private void openProjectFolder(String folder) {
        new ReopenRepoHandler(this).accept(new Project(folder, new java.util.Date()));
    }

    public void updateTitle() {
        String path = Context.getProjectFolder();
        ScmBranch branch = Context.getWorkingBranch();
        if (getActiveView() == ActiveView.WORKSPACE) {
            setTitle("Gitember - " + Context.getWorkspace().getName());
        } else if (StringUtils.isNoneEmpty(path)) {
            String folder = Context.getProjectFolder();
            String branchName = branch != null ? " [" + branch.getShortName() + "]" : "";
            setTitle("Gitember - " + folder + branchName);
        } else {
            setTitle("Gitember");
        }
    }

    private Optional<Project> getProject(DefaultMutableTreeNode node) {
        for (TreeNode current = node; current != null; current = current.getParent()) {
            if (current instanceof DefaultMutableTreeNode treeNode) {
                Object userObject = treeNode.getUserObject();

                if (userObject instanceof TreeNodeData treeNodeData) {
                    Object data = treeNodeData.data();

                    // A repository node carries its Project directly.
                    if (data instanceof Project project) {
                        return Optional.of(project);
                    }

                    // Category nodes carry a Supplier<Optional<Project>>.
                    if (data instanceof Supplier<?> supplier
                            && supplier.get() instanceof Optional<?> optional) {
                        return optional
                                .filter(Project.class::isInstance)
                                .map(Project.class::cast);
                    }
                }
            }
        }

        return Optional.empty();
    }

    /** Projects are interned (Settings#internAll), so identity is a valid, O(1) test. */
    private boolean isCurrentProject(Project p) {
        return p == Context.getActiveProject();
    }

    private void onTreeSelection(TreeSelectionEvent e) {
        DefaultMutableTreeNode node = (DefaultMutableTreeNode) treePanel.getTree().getLastSelectedPathComponent();
        if (node == null)  return;
        getProject(node).ifPresent(
                p-> {
                    // Re-initializing an already-open project reloads branches/tags and rebuilds
                    // the tree nodes, which clears the selection just made. Only switch context
                    // when the click actually targets a different project (workspace mode).
                    if (!isCurrentProject(p)) {
                        try {
                            Context.init(p);
                        } catch (Exception ex) {
                            throw new RuntimeException(ex);
                        }
                    }
                }

        );

        Object userObject = node.getUserObject();
        if (userObject instanceof TreeNodeData data) {


            boolean isWorkSpace = data.type() == CellRenderer.NodeType.WORKSPACE;
            boolean isWorkingCopy = data.type() == CellRenderer.NodeType.WORKING_COPY;
            boolean isAllHistory  = data.type() == CellRenderer.NodeType.HISTORY;
            boolean isPullRequest = data.type() == CellRenderer.NodeType.PULL_REQUEST;
            boolean isReflog = data.type() == CellRenderer.NodeType.REFLOG;

            if (isWorkSpace) {
                toolBar.mergeWorkSpaceToolbar(ensureWorkspaceDashboardPanel());
            } else {
                toolBar.unmergeWorkSpaceToolbar();
            }

            if (isWorkingCopy) {
                toolBar.mergeWorkingCopyToolbar(ensureWorkingCopyPanel());
            } else {
                toolBar.unmergeWorkingCopyToolbar();
            }

            if (isAllHistory) {
                toolBar.mergeHistoryToolbar(ensureHistoryPanel());
            } else {
                toolBar.unmergeHistoryToolbar();
            }

            if (isPullRequest) {
                toolBar.mergePullRequestToolbar(ensurePullRequestPanel());
            } else {
                toolBar.unmergePullRequestToolbar();
            }

            if (isReflog) {
                toolBar.mergeReflogToolbar(ensureReflogPanel());
            } else {
                toolBar.unmergeReflogToolbar();
            }

            switch (data.type()) {
                case WORKSPACE -> {
                    Context.setRepositoryPath(null);
                    WorkspaceDashboardPanel dashboard = ensureWorkspaceDashboardPanel();
                    contentPanel.setContent(dashboard);
                    dashboard.refreshButtonStates();
                    dashboard.refresh();
                    setActiveView(ActiveView.WORKSPACE);
                    updateWorkspaceRemoteActions();
                    updateTitle();
                }
                case REPOSITORY -> {
                    // Clicking a workspace repository opens that project's working copy.
                    activateProjectWorkingCopy();
                }
                case WORKING_COPY -> {
                    activateProjectWorkingCopy();
                }
                case HISTORY -> {
                    HistoryPanel panel = ensureHistoryPanel();
                    contentPanel.setContent(panel);
                    panel.loadHistory(null, true);
                    setActiveView(ActiveView.HISTORY);
                }
                case BRANCH -> {
                    if (data.data() instanceof ScmBranch branch) {
                        HistoryPanel panel = ensureHistoryPanel();
                        contentPanel.setContent(panel);
                        panel.loadHistory(branch.getFullName(), false);
                        setActiveView(ActiveView.HISTORY);
                    }
                }
                case TAG -> {
                    if (data.data() instanceof ScmBranch tag) {
                        HistoryPanel panel = ensureHistoryPanel();
                        contentPanel.setContent(panel);
                        panel.loadHistory(tag.getFullName(), false);
                        setActiveView(ActiveView.HISTORY);
                    }
                }
                case STASH -> {
                    if (data.data() instanceof ScmRevisionInformation stash) {
                        contentPanel.setContent(ensureStashDetailPanel());
                        loadStashDetail(stash);
                        setActiveView(ActiveView.STASH);
                    }
                }
                case PULL_REQUEST -> {
                    if (data.data() instanceof PullRequest pr) {
                        PullRequestPanel panel = ensurePullRequestPanel();
                        contentPanel.setContent(panel);
                        panel.showPullRequest(pr);
                        setActiveView(ActiveView.PULL_REQUEST);
                    }
                }
                case REFLOG -> {
                    ReflogPanel panel = ensureReflogPanel();
                    contentPanel.setContent(panel);
                    panel.reload();
                    setActiveView(ActiveView.REFLOG);
                }
                case SUBMODULES, SUBMODULE -> {
                    SubmodulePanel panel = ensureSubmodulePanel();
                    contentPanel.setContent(panel);
                    panel.setSubmodules(Context.getSubmodules());
                    setActiveView(ActiveView.SUBMODULES);
                }
                case WORKTREE -> { /* handled via context menu */ }
                case SUPERPROJECT -> {
                    if (data.data() instanceof String folder) {
                        openProjectFolder(folder);
                    }
                }
                default -> {
                    contentPanel.setContent(null);
                }
            }
        }
    }

    public void activateProjectWorkingCopy() {
        swithToTheProjectView();
        WorkingCopyPanel panel = ensureWorkingCopyPanel();
        contentPanel.setContent(panel);
        setActiveView(ActiveView.WORKING_COPY);
        List<ScmItem> cachedStatus = Context.getStatusList();
        panel.setItems(cachedStatus); // show cached immediately
        boolean commitEnabled = isCommitEnabled();
        toolBar.setCommitEnabled(commitEnabled);
        menuBar.setCommitEnabled(commitEnabled);
        menuBar.setCreateDiffEnabled(cachedStatus != null && !cachedStatus.isEmpty());
        new SwingWorker<Void, Void>() {
            @Override protected Void doInBackground() {
                Context.updateStatus(null, true);
                return null;
            }
        }.execute();
    }

    /** Loads icon images from classpath resources, silently skipping any that are missing. */
    private java.util.List<Image> loadIcons(String... paths) {
        java.util.List<Image> icons = new java.util.ArrayList<>();
        for (String path : paths) {
            try {
                java.net.URL url = getClass().getResource(path);
                if (url != null) icons.add(new ImageIcon(url).getImage());
            } catch (Exception ignored) {
            }
        }
        // Fallback to the original single icon if none were found
        if (icons.isEmpty()) {
            try {
                java.net.URL url = getClass().getResource("/icon/gitember.png");
                if (url != null) icons.add(new ImageIcon(url).getImage());
            } catch (Exception ignored) {
            }
        }
        return icons;
    }

    /**
     * Switches the main content area to the history view and selects the commit
     * whose full SHA starts with {@code sha} (7-char short SHA is sufficient).
     * History is (re-)loaded from scratch so that the commit is always found.
     */
    public void showCommitInHistory(String sha) {
        HistoryPanel panel = ensureHistoryPanel();
        contentPanel.setContent(panel);
        toolBar.mergeHistoryToolbar(panel);
        setActiveView(ActiveView.HISTORY);
        panel.loadHistoryAndSelect(sha);
    }

    /**
     * Switches the main content area to the working copy view.
     * Used after a pull that produced conflicts so the user immediately sees
     * which files need resolution.
     */
    public void showWorkingCopy() {
        WorkingCopyPanel panel = ensureWorkingCopyPanel();
        contentPanel.setContent(panel);
        toolBar.mergeWorkingCopyToolbar(panel);
        setActiveView(ActiveView.WORKING_COPY);
        Context.updateStatus(null, true);
    }


    // ── Terminal launcher ─────────────────────────────────────────────────────

    private void openExplorerInRepo() {
        String path = Context.getProjectFolder();
        if (path == null || path.isEmpty()) {
            statusBar.setStatus(I18n.t("noRepositoryOpen"));
            return;
        }
        File dir = new File(path);
        try {
            if (GitemberUtil.isWindows()) {
                new ProcessBuilder("explorer.exe", dir.getAbsolutePath()).start();
            } else if (GitemberUtil.isMac()) {
                new ProcessBuilder("open",  dir.getAbsolutePath()).start();
            } else {
                new ProcessBuilder("xdg-open", dir.getAbsolutePath()).start();
            }
            statusBar.setStatus(I18n.t("fileManagerOpenedIn", path));
        } catch (Exception ex) {
            log.log(Level.WARNING, "Cannot open file manager", ex);
            statusBar.setStatus(I18n.t("cannotOpenFileManager", ex.getMessage()));
            JOptionPane.showMessageDialog(this,
                    I18n.t("couldNotOpenFileManager", ex.getMessage()),
                    I18n.t("openFileManager"), JOptionPane.ERROR_MESSAGE);
        }
    }

    private void openTerminalInRepo() {
        String path = Context.getProjectFolder();
        if (path == null || path.isEmpty()) {
            statusBar.setStatus(I18n.t("noRepositoryOpen"));
            return;
        }
        File dir = new File(path);
        try {
            if (GitemberUtil.isWindows()) {
                openTerminalWindows(dir);
            } else if (GitemberUtil.isMac()) {
                // open -a Terminal <path>  works for Terminal.app
                new ProcessBuilder("open", "-a", "Terminal", dir.getAbsolutePath()).start();
            } else {
                openTerminalLinux(dir);
            }
            statusBar.setStatus(I18n.t("terminalOpenedIn", path));
        } catch (Exception ex) {
            log.log(Level.WARNING, "Cannot open terminal", ex);
            statusBar.setStatus(I18n.t("cannotOpenTerminal", ex.getMessage()));
            JOptionPane.showMessageDialog(this,
                    I18n.t("couldNotOpenTerminal", ex.getMessage()),
                    I18n.t("openTerminal"), JOptionPane.ERROR_MESSAGE);
        }
    }

    private void openTerminalWindows(File dir) throws java.io.IOException {
        // Try Windows Terminal (wt.exe) first, fall back to cmd.exe
        try {
            new ProcessBuilder("wt", "-d", dir.getAbsolutePath()).start();
        } catch (java.io.IOException ignored) {
            new ProcessBuilder("cmd", "/c", "start", "cmd.exe")
                    .directory(dir).start();
        }
    }

    private void openTerminalLinux(File dir) throws java.io.IOException {
        // Try common terminal emulators in preference order
        String[][] candidates = {
            { "x-terminal-emulator" },
            { "gnome-terminal", "--working-directory=" + dir.getAbsolutePath() },
            { "xfce4-terminal", "--working-directory=" + dir.getAbsolutePath() },
            { "konsole", "--workdir", dir.getAbsolutePath() },
            { "xterm" }
        };
        for (String[] cmd : candidates) {
            try {
                new ProcessBuilder(cmd).directory(dir).start();
                return;
            } catch (java.io.IOException ignored) {
            }
        }
        throw new java.io.IOException(
                I18n.t("noTerminalEmulatorFoundInstall"));
    }
}
