package com.az.gitember.service;

import com.az.gitember.data.*;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Triple;
import org.eclipse.jgit.api.*;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.attributes.FilterCommandRegistry;
import org.eclipse.jgit.blame.BlameResult;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.dircache.DirCacheIterator;
import org.eclipse.jgit.errors.ConfigInvalidException;
import org.eclipse.jgit.lfs.CleanFilter;
import org.eclipse.jgit.lfs.Lfs;
import org.eclipse.jgit.lfs.LfsPointer;
import org.eclipse.jgit.lfs.SmudgeFilter;
import org.eclipse.jgit.lfs.lib.LfsPointerFilter;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.merge.MergeStrategy;
import org.eclipse.jgit.merge.ResolveMerger;
import org.eclipse.jgit.revplot.PlotCommit;
import org.eclipse.jgit.revplot.PlotCommitList;
import org.eclipse.jgit.revplot.PlotLane;
import org.eclipse.jgit.revplot.PlotWalk;
import org.eclipse.jgit.notes.Note;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.submodule.SubmoduleStatus;
import org.eclipse.jgit.transport.*;
import org.eclipse.jgit.transport.sshd.IdentityPasswordProvider;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;
import org.eclipse.jgit.transport.sshd.SshdSessionFactoryBuilder;
import org.eclipse.jgit.submodule.SubmoduleWalk;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.treewalk.FileTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.eclipse.jgit.treewalk.filter.TreeFilter;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;
import org.eclipse.jgit.util.io.DisabledOutputStream;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.text.MessageFormat;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;


//TODO move LFS part into separate service
public class GitRepoService implements AutoCloseable {

    public static final String SMUDGE_NAME = org.eclipse.jgit.lib.Constants.BUILTIN_FILTER_PREFIX
            + org.eclipse.jgit.lfs.lib.Constants.ATTR_FILTER_DRIVER_PREFIX
            + org.eclipse.jgit.lib.Constants.ATTR_FILTER_TYPE_SMUDGE;

    public static final String CLEAN_NAME = org.eclipse.jgit.lib.Constants.BUILTIN_FILTER_PREFIX
            + org.eclipse.jgit.lfs.lib.Constants.ATTR_FILTER_DRIVER_PREFIX
            + org.eclipse.jgit.lib.Constants.ATTR_FILTER_TYPE_CLEAN;


    private final static Logger log = Logger.getLogger(GitRepoService.class.getName());

    private final static List<File> tempFiles = new ArrayList<>();

    private final Repository repository;

    private final BranchLiveTimeAdapter branchLiveTimeAdapter = new BranchLiveTimeAdapter();

    /**
     * The {@link Project} this service was opened for, or {@code null} for a transient/anonymous
     * service (e.g. {@link #of(String)}, the test-only {@link #GitRepoService(Repository)}, or
     * the no-repository {@link #GitRepoService()}). Backs {@link #revCache()} and
     * {@link #projectFolder()} so a service opened for a non-active project reads and caches
     * against its OWN repo rather than silently falling back to whichever repo happens to be
     * active in {@link Context}.
     */
    private final Project owner;

    /** Per-instance commit-detail cache, used only when {@link #owner} is {@code null}. */
    private final Map<String, ScmRevisionInformation> localRevCache = new ConcurrentHashMap<>();

    /** How many painted commits may hold their raw body -- see {@link #ensureBodyForPainting}. */
    private static final int PAINTING_BODY_LIMIT = 512;

    /** Commits whose body was re-attached for painting, oldest first. Guards the walk below. */
    private final Deque<RevCommit> paintingBodies = new ArrayDeque<>();

    /** Reused by {@link #ensureBodyForPainting}; guarded by {@link #paintingBodies}. */
    private RevWalk paintingWalk;

    private DocGenService docGen = new DocGenService();

    private List<String> commandLine = new ArrayList<>();

    static {
        FilterCommandRegistry.register(GitRepoService.SMUDGE_NAME, SmudgeFilter.FACTORY);
        FilterCommandRegistry.register(GitRepoService.CLEAN_NAME, CleanFilter.FACTORY);
    }


    /**
     * Opens a transient (uncached, unowned) service for {@code projectHome}. Prefer
     * {@code project.getGitRepoService()} when a {@link Project} is available -- that returns
     * the project's own cached, owned instance instead of opening a new one on every call.
     */
    public static GitRepoService of(final String projectHome) throws IOException {
        String gitFolder = Project.normalizeHome(projectHome) + File.separator + Const.GIT_FOLDER;
        return  new GitRepoService(gitFolder);
    }


    /**
     * Construct service, which work with git. Each service designated to work with the one repo.
     *
     * @param gitFolder folder with git repository, for example "~/project/.git"
     * @throws IOException in case of error
     */
    public GitRepoService(final String gitFolder) throws IOException {
        this(gitFolder, null);
    }

    /**
     * Construct a service bound to {@code owner}, so per-repo state ({@link #getSearchService()},
     * the commit-detail cache, LFS path resolution) is read from and written to {@code owner}
     * rather than the ambient {@link Context}.
     *
     * @param gitFolder folder with git repository, for example "~/project/.git"
     * @param owner     the {@link Project} this service belongs to, or {@code null}
     * @throws IOException in case of error
     */
    public GitRepoService(final String gitFolder, final Project owner) throws IOException {
        this.owner = owner;
        File gitDirFile = new File(gitFolder);
        if (gitDirFile.isFile()) {
            // Linked worktree: .git is a FILE containing a "gitdir: <path>" pointer to the
            // worktree-specific git dir (.git/worktrees/<name>), whose "commondir" file points
            // back to the main .git. JGit 7 supports this layout natively: HEAD, index and other
            // per-worktree files are read from the worktree git dir, while refs, objects and
            // config come from the common dir. Opening the MAIN .git as gitDir instead would make
            // every HEAD lookup (diff base, commit, amend, LFS, ...) use the main checkout's
            // branch -- see GitHub issue #90.
            File resolvedWorktreeGitDir = resolveGitDirFromFile(gitDirFile);
            this.repository = new FileRepositoryBuilder()
                    .readEnvironment()
                    .setGitDir(resolvedWorktreeGitDir)
                    .setGitCommonDir(resolveCommonDir(resolvedWorktreeGitDir))
                    .setWorkTree(gitDirFile.getParentFile())
                    .build();
        } else {
            this.repository = new FileRepositoryBuilder()
                    .readEnvironment()
                    .setGitDir(gitDirFile)
                    .findGitDir()
                    .build();
        }
    }

    /**
     * Create new git repository.
     *
     * @param absPath path to repository.
     */
    public static Repository createRepository(final String absPath,
                                              final boolean withReadme,
                                              final boolean withGitIgnore,
                                              final boolean withLfs,
                                              final String defaultBranch) throws Exception {
        InitCommand initCommand = Git.init();
        initCommand
                .setDirectory(new File(absPath))
                .setInitialBranch(defaultBranch);
        try (final Git git = initCommand.call()) {

            if (withReadme) {
                final String readmeInitialContent = String.format(
                        "# Project %s \n\n Created at %s \n folder %s",
                        (new File(absPath)).getName(), GitemberUtil.formatDate(new Date()), absPath);
                final Path readmePath = Paths.get(absPath + File.separator + Const.GIT_README_NAME);
                Files.write(
                        readmePath,
                        readmeInitialContent.getBytes(), StandardOpenOption.CREATE);
                AddCommand command = git.add();
                command.addFilepattern(Const.GIT_README_NAME);

                command.call();
            }

            if (withGitIgnore) {
                final Path ignorePath = Paths.get(absPath + File.separator + Const.GIT_IGNORE_NAME);
                Files.write(ignorePath,
                        gitIgnoreContent.getBytes(), StandardOpenOption.CREATE);
                AddCommand command = git.add();
                command.addFilepattern(Const.GIT_IGNORE_NAME);
                command.call();
            }

            if (withLfs) {
                addLFSSupport(git);
            }

            CommitCommand command = git.commit();
            command.setMessage("Init");
            command.call();
            log.log(Level.INFO, "Created new repository {0}", absPath);
            return git.getRepository();

        }

    }



    public static void addLFSSupport(Git git) throws IOException, GitAPIException {
        StoredConfig config = git.getRepository().getConfig();
        config.setString("filter", "lfs", "clean", CLEAN_NAME);
        config.setString("filter", "lfs", "smudge", SMUDGE_NAME);
        config.save();

        final String gitFolder = git.getRepository().getDirectory().getAbsolutePath();
        final String absPath = gitFolder.replace(Const.GIT_FOLDER, "");
        final String lfsTmpPath = gitFolder + File.separator + "lfs" + File.separator + "tmp";

        final Path attrPath = Paths.get(absPath + File.separator + Const.GIT_ATTR_NAME);
        Files.write(attrPath,
                gitAttributesContent.getBytes(), StandardOpenOption.CREATE);
        AddCommand command = git.add();
        command.addFilepattern(Const.GIT_ATTR_NAME);
        command.call();
        new File(lfsTmpPath).mkdirs();
    }

    /**
     * Reads a .git file (as found in a linked worktree) and returns the worktree-specific
     * git directory it points to via the "gitdir: <path>" line.
     */
    private static File resolveGitDirFromFile(File dotGitFile) throws IOException {
        String content = Files.readString(dotGitFile.toPath()).trim();
        if (!content.startsWith("gitdir:")) {
            throw new IOException(I18n.t("notValidGitFileMissing", dotGitFile));
        }
        String path = content.substring("gitdir:".length()).trim();
        File resolved = new File(path);
        if (!resolved.isAbsolute()) {
            resolved = new File(dotGitFile.getParentFile(), path);
        }
        return resolved.getCanonicalFile();
    }

    /**
     * Reads the {@code commondir} file inside a worktree-specific git directory and returns
     * the main (common) git directory.  The commondir file typically contains {@code ../..}
     * (relative) or an absolute path.
     */
    private static File resolveCommonDir(File worktreeGitDir) throws IOException {
        File commondirFile = new File(worktreeGitDir, "commondir");
        if (commondirFile.isFile()) {
            String path = Files.readString(commondirFile.toPath()).trim();
            File resolved = new File(path);
            if (!resolved.isAbsolute()) {
                resolved = new File(worktreeGitDir, path);
            }
            return resolved.getCanonicalFile();
        }
        // No commondir file: this is not a linked worktree but a submodule (.git/modules/<path>)
        // or a --separate-git-dir checkout, whose git dir is self-contained. Only fall back to the
        // parent's parent for the standard .git/worktrees/<name>/ layout; otherwise a submodule
        // would read the SUPERPROJECT's refs, so HEAD resolves to the parent's commit and the
        // working copy shows parent files as deleted and submodule files as added.
        File parent = worktreeGitDir.getParentFile();
        if (parent != null && "worktrees".equals(parent.getName()) && parent.getParentFile() != null) {
            return parent.getParentFile().getCanonicalFile();
        }
        return worktreeGitDir.getCanonicalFile();
    }

    public GitRepoService(final Repository repo) {
        this.repository = repo;
        this.owner = null;
    }

    public GitRepoService() {
        super();
        repository = null;
        this.owner = null;
    }

    /** The {@link Project} this service belongs to, or {@code null} for a transient/anonymous service. */
    public Project getOwner() {
        return owner;
    }

    public void shutdown() {
        if (service != null) {
            service.close();
            service = null;
        }
        synchronized (paintingBodies) {
            paintingBodies.forEach(RevCommit::disposeBody);
            paintingBodies.clear();
            if (paintingWalk != null) {
                paintingWalk.close();
                paintingWalk = null;
            }
        }
        if (repository != null) {
            repository.close();
        }
        cleanUpTempFiles();
    }

    /** Allows use in try-with-resources; delegates to {@link #shutdown()}. */
    @Override
    public void close() {
        shutdown();
    }

    public String  createDiff() {
        return createDiff(null, null);
    }

    /**
     * Apply a patch file to the working copy.
     *
     * @param patchStream input stream of the unified diff / patch file
     * @return list of paths that were patched
     * @throws Exception if the patch cannot be applied
     */
    public java.util.List<String> applyDiff(java.io.InputStream patchStream) throws Exception {
        try (Git git = new Git(repository)) {
            ApplyCommand command = git.apply();
            command.setPatch(patchStream);
            addCommandLine(docGen.commandLine(command));
            ApplyResult result = command.call();
            return result.getUpdatedFiles().stream()
                    .map(f -> f.getPath())
                    .collect(java.util.stream.Collectors.toList());
        }
    }

    public String createDiff(AbstractTreeIterator oldTreeParser, AbstractTreeIterator newTreeParser) {
        try (Git git = new Git(repository)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4098);
            DiffCommand command = git.diff();
            command
                    .setOutputStream( bos );
            addCommandLine(docGen.commandLine(command));
            command.call();
            return  bos.toString();
        } catch (GitAPIException e) {

            log.log(Level.WARNING, "Cannot create diff", e);
            return e.getMessage();

        }
    }


    /**
     * Add file to stage before commit.
     *
     * @param fileName given name
     * @throws GitAPIException in case of error
     */
    public DirCache addFileToCommitStage(final String fileName) throws GitAPIException {
        try (Git git = new Git(repository)) {
            AddCommand command = git.add();
            command.addFilepattern(fileName);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        } catch (GitAPIException e) {
            log.log(Level.WARNING, "Cannot add file to stage", e);
            throw e;
        }
    }

    /**
     * Git reset HEAD ...
     *
     * @param fileName fiven file name
     * @throws GitAPIException in case of error
     */
    public Ref removeFileFromCommitStage(final String fileName) throws GitAPIException {
        try (Git git = new Git(repository)) {
            ResetCommand command = git.reset();
            command.addPath(fileName);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        } catch (GitAPIException e) {
            log.log(Level.WARNING, "Cannot unstage ", e);
            throw e;
        }
    }


    /**
     * Rename file. Used for undo original renaming, which is happens outside of gitember
     *
     * @param fileNameOld old file name
     * @param fileNameNew new file name
     * @throws Exception in case of error
     */
    public void renameFile(final String fileNameOld, final String fileNameNew) throws Exception {
        try (Git git = new Git(repository)) {
            Path workingDir = repository.getWorkTree().toPath();
            Files.move(workingDir.resolve(fileNameOld), workingDir.resolve(fileNameNew));
            AddCommand command = git.add();
            command.addFilepattern(fileNameNew);
            addCommandLine(docGen.commandLine(command));
            command.call();

            RmCommand rmCommand = git.rm();
            rmCommand.addFilepattern(fileNameOld);
            addCommandLine(docGen.commandLine(rmCommand));
            rmCommand.call();
        } catch (IOException e) {
            log.log(Level.WARNING, "Cannot rename  file", e);
            throw e;
        }
    }

    /**
     * Commit changes.
     *
     * @param message commit message
     * @return result.
     * @throws GitAPIException in case of error
     */
    public RevCommit commit(final String message, final String name, final String email) throws GitAPIException, IOException {
        return commit(message, name, email, "", false, "");
    }

    public RevCommit commit(final String message, final String name, final String email,
                            String signOption,  boolean signCommit, String pathToKey) throws GitAPIException, IOException {
        return commit(message, name, email, null, null, signOption, signCommit, pathToKey);
    }

    public RevCommit commit(final String message,
                            final String authorName, final String authorEmail,
                            final String committerName, final String committerEmail,
                            String signOption,  boolean signCommit, String pathToKey) throws GitAPIException, IOException {
        return commit(message, authorName, authorEmail, committerName, committerEmail,
                signOption, signCommit, pathToKey, false);
    }

    /*
    git cat-file -p  851c98c8bf29c7649030f79dd451b692d788944e show raw headers
     */
    public RevCommit commit(final String message,
                            final String authorName, final String authorEmail,
                            final String committerName, final String committerEmail,
                            String signOption, boolean signCommit, String pathToKey,
                            boolean amend) throws GitAPIException, IOException {
        configureSigner(signOption, signCommit, pathToKey);
        try (Git git = new Git(repository)) {

            CommitCommand cmd = git.commit();
            cmd.setSign(signCommit).setAmend(amend);

            if (StringUtils.isNotBlank(authorName) && StringUtils.isNotBlank(authorEmail)) {
                cmd.setAuthor(authorName, authorEmail);
            }
            if (StringUtils.isNotBlank(committerName) && StringUtils.isNotBlank(committerEmail)) {
                cmd.setCommitter(committerName, committerEmail);
            }
            cmd.setMessage(message);
            addCommandLine(docGen.commandLine(cmd));
            return cmd.call();
        } catch (GitAPIException e) {
            log.log(Level.SEVERE, "Cannot commit", e);
            throw e;
        }
    }

    /**
     * Amend is allowed only in a normal (SAFE) repository with an existing HEAD commit.
     */
    public boolean canAmend() {
        boolean allowed = false;
        if (repository != null) {
            try {
                if (repository.getRepositoryState() == RepositoryState.SAFE) {
                    allowed = repository.resolve(Constants.HEAD) != null;
                }
            } catch (Exception ex) {
                log.log(Level.FINE, "Cannot determine amend eligibility", ex);
            }
        }
        return allowed;
    }

    /** Full message of HEAD, or empty when HEAD is unborn / unreadable. */
    public String getHeadCommitFullMessage() {
        String message = "";
        if (repository != null) {
            try {
                ObjectId head = repository.resolve(Constants.HEAD);
                if (head != null) {
                    try (RevWalk walk = new RevWalk(repository)) {
                        String full = walk.parseCommit(head).getFullMessage();
                        if (full != null) {
                            message = full;
                        }
                    }
                }
            } catch (Exception ex) {
                log.log(Level.FINE, "Cannot read HEAD commit message", ex);
            }
        }
        return message;
    }

    /**
     * {@code true} when the current branch tracks a remote and HEAD is not ahead of it
     * (the last commit is already on the remote).
     */
    public boolean isHeadPublished() {
        boolean published = false;
        if (repository != null) {
            try {
                String branch = repository.getBranch();
                if (StringUtils.isNotBlank(branch)) {
                    BranchTrackingStatus status = BranchTrackingStatus.of(repository, branch);
                    if (status != null && status.getAheadCount() == 0) {
                        published = true;
                    }
                }
            } catch (Exception ex) {
                log.log(Level.FINE, "Cannot determine whether HEAD is published", ex);
            }
        }
        return published;
    }


    /**
     * Get all files in head
     *
     * @return all files in head
     * @throws IOException in case of error
     */
    public Set<String> getAllFiles() throws IOException {
        return getAllFiles(Constants.HEAD);
    }

    /**
     * Get all files in given name
     *
     * @return all files in head
     * @throws IOException in case of error
     */
    public Set<String> getAllFiles(String name) throws IOException {
        final Set<String> rez = new TreeSet<>();

        final Ref head = repository.exactRef(name);
        if (head == null) {
            throw new IOException(I18n.t("referenceNotFound", name));
        }

        try (RevWalk walk = new RevWalk(repository)) {
            final RevCommit commit = walk.parseCommit(head.getObjectId());
            final RevTree tree = commit.getTree();
            final TreeWalk treeWalk = new TreeWalk(repository);

            treeWalk.addTree(tree);
            treeWalk.setRecursive(true);

            while (treeWalk.next()) {
                if (treeWalk.isSubtree()) {
                    treeWalk.enterSubtree();
                } else {
                    final String path = treeWalk.getPathString();
                    rez.add(path);
                }
            }
            treeWalk.close();
        }
        return rez;
    }

    /**
     * Rename a remote branch by pushing the existing remote-tracking ref under the
     * new heads name, then deleting the old remote branch.
     *
     * @param oldName remote-tracking ref, e.g. {@code refs/remotes/origin/oldName}
     * @param newName remote-tracking ref, e.g. {@code refs/remotes/origin/newName}
     * @return the updated remote-tracking ref at {@code newName}
     * @throws IOException in case of error
     */
    public Ref renameRemoteBranch(String oldName, String newName) throws IOException {
        Ref renamed = null;
        try {
            RemoteRepoParameters params = RemoteRepoParameters.forProject(
                    Context.getCurrentProject().orElse(null), this);
            String oldHeads = remoteTrackingToHeads(oldName);
            String newHeads = remoteTrackingToHeads(newName);

            remoteRepositoryPush(params, new RefSpec(oldName + ":" + newHeads), false, null);
            remoteRepositoryPush(params,
                    new RefSpec().setSource(null).setDestination(oldHeads), false, null);

            renamed = repository.exactRef(newName);
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot rename remote branch " + oldName + "->" + newName, e);
            throw new IOException(I18n.t("cannotRenameRemoteBranch", oldName, newName), e);
        }
        return renamed;
    }

    /**
     * Maps {@code refs/remotes/&lt;remote&gt;/branch} to {@code refs/heads/branch}.
     */
    private static String remoteTrackingToHeads(String remoteTrackingRef) {
        return remoteTrackingRef.replaceFirst("^refs/remotes/[^/]+/", Constants.R_HEADS);
    }

    public Ref renameBranch(String oldName, String newName) throws IOException {
        try (Git git = new Git(repository)) {
            RenameBranchCommand command = git.branchRename();
            command
                    .setOldName(oldName)
                    .setNewName(newName);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot rename branch " + oldName + "->" + newName, e);
            throw new IOException(I18n.t("cannotRenameBranch", oldName, newName), e);
        }

    }

    /**
     * Create new branch.
     *
     * @param parent from
     * @param name   new name
     * @return ref to new branch
     * @throws IOException in case of error
     */
    public Ref createBranch(String parent, String name) throws IOException {
        try (Git git = new Git(repository)) {
            CreateBranchCommand command = git.branchCreate();
            command
                    .setStartPoint(parent)
                    .setName(name);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot create branch " + name, e);
            throw new IOException(I18n.t("cannotCreateBranch", name), e);
        }

    }

    /**
     * Checkout branch.
     *
     * @param name branch name.
     * @return ref to branch
     * @throws IOException in case of error
     */
    public Ref checkoutBranch(final String name, final ProgressMonitor defaultProgressMonitor) throws IOException {
        return checkoutBranch(name, null, defaultProgressMonitor);
    }

    /**
     * Create <code>newName</code> branch from <code>name</code> and checkout it.
     *
     * @param name    given parent name
     * @param newName given new branch name
     * @return ref to branch
     * @throws IOException in case of error
     */
    public Ref checkoutBranch(final String name, final String newName, final ProgressMonitor defaultProgressMonitor) throws IOException {
        try (Git git = new Git(repository)) {
            if (newName == null) { //existing
                CheckoutCommand command = git.checkout();
                command
                        .setCreateBranch(false)
                        .setName(name)
                        .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.SET_UPSTREAM)
                        .setProgressMonitor(defaultProgressMonitor);
                addCommandLine(docGen.commandLine(command));
                return command.call();
            } else {
                CheckoutCommand command = git.checkout();
                command
                        .setCreateBranch(true)
                        .setName(newName)
                        .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK)
                        .setStartPoint(name)
                        .setProgressMonitor(defaultProgressMonitor);
                addCommandLine(docGen.commandLine(command));
                return command.call();
            }
        } catch (Exception e) {
            throw new IOException(I18n.t("gitRepoService.cannotCheckout", name, newName), e);
        }

    }

    /**
     * Create difference between branches
     *
     * @param leftBranchName         left branch name
     * @param rihtBranchName         right branch name
     * @param defaultProgressMonitor optional monitor
     * @return list of DiffEntry
     * @throws IOException in case of errors
     */
    public List<DiffEntry> branchDiff(final String leftBranchName, final String rihtBranchName,
                                      final ProgressMonitor defaultProgressMonitor) throws IOException {
        AbstractTreeIterator oldTreeParser = prepareTreeParser(repository, leftBranchName);
        AbstractTreeIterator newTreeParser = prepareTreeParser(repository, rihtBranchName);
        try (Git git = new Git(repository)) {
            try {
                DiffCommand command = git.diff();
                command
                        .setProgressMonitor(defaultProgressMonitor)
                        .setOldTree(oldTreeParser)
                        .setNewTree(newTreeParser);
                addCommandLine(docGen.commandLine(command));
                return command.call();
            } catch (GitAPIException e) {
                throw new IOException(I18n.t("cannotCreatDifferenceBetween", leftBranchName, rihtBranchName), e);
            }
        }
    }

    private static AbstractTreeIterator prepareTreeParser(Repository repository, String ref) throws IOException {
        // from the commit we can build the tree which allows us to construct the TreeParser
        Ref head = repository.exactRef(ref);
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = walk.parseCommit(head.getObjectId());
            RevTree tree = walk.parseTree(commit.getTree().getId());

            CanonicalTreeParser treeParser = new CanonicalTreeParser();
            try (ObjectReader reader = repository.newObjectReader()) {
                treeParser.reset(reader, tree.getId());
            }

            walk.dispose();

            return treeParser;
        }
    }

    public Ref checkoutRevCommit(final RevCommit revCommit, final String newBranchName,
                                 final ProgressMonitor defaultProgressMonitor) throws IOException {
        try (Git git = new Git(repository)) {
            if (StringUtils.isBlank(newBranchName)) {
                CheckoutCommand command = git.checkout();
                command
                        .setName(revCommit.getName())
                        .setProgressMonitor(defaultProgressMonitor);
                addCommandLine(docGen.commandLine(command));
                return command.call();
            } else {
                CheckoutCommand command = git.checkout();
                command
                        .setName(newBranchName)
                        .setCreateBranch(true)
                        .setStartPoint(revCommit)
                        .setProgressMonitor(defaultProgressMonitor);
                addCommandLine(docGen.commandLine(command));
                return command.call();
            }

        } catch (Exception e) {
            throw new IOException(I18n.t("gitRepoService.cannotCheckout2", revCommit), e);
        }
    }

    public Ref checkoutRevCommit(final RevCommit revCommit, final ProgressMonitor defaultProgressMonitor) throws IOException {
        return checkoutRevCommit(revCommit, null, defaultProgressMonitor);
    }


    /**
     * Delete local branch
     *
     * @param name branch name
     * @throws IOException c
     */
    public void deleteLocalBranch(final String name) throws IOException {
        try (Git git = new Git(repository)) {
            DeleteBranchCommand command = git.branchDelete();
            command
                    .setBranchNames(name)
                    .setForce(true);
            addCommandLine(docGen.commandLine(command));
            command.call();
        } catch (Exception e) {
            throw new IOException(I18n.t("cannotDeleteBranch", name), e);
        }
    }

    public void deleteRemoteTrackingBranch(final String fullName) throws IOException {
        try {
            final org.eclipse.jgit.lib.RefUpdate update = repository.updateRef(fullName);
            update.setForceUpdate(true);
            update.delete();
        } catch (Exception e) {
            throw new IOException(I18n.t("cannotDeleteRemoteTrackingBranch", fullName), e);
        }
    }

    /**
     * Merge two branches. The "to" must be checkouted.
     *
     * @param from    branch name
     * @param message merge message
     * @throws Exception * @throws IOException in case of error
     */
    public MergeResult mergeBranch(final String from, final String message,
                                   boolean squash, MergeCommand.FastForwardMode mode) throws Exception {
        try (Git git = new Git(repository)) {
            MergeCommand command = git.merge();

            command
                    .include(repository.exactRef(from))
                    .setMessage(message)
                    .setSquash(squash)
                    .setFastForward(mode);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        }
    }

    public Ref abortMerge(ProgressMonitor monitor) throws IOException {
        try (Git git = new Git(repository)) {
            try {
                ResetCommand cmd = git.reset();
                cmd
                        .setMode(ResetCommand.ResetType.HARD)
                        .setRef(Constants.HEAD);
                if (monitor != null) {
                    cmd.setProgressMonitor(monitor);
                }
                addCommandLine(docGen.commandLine(cmd));
                return cmd.call();
            } catch (Exception e) {
                log.log(Level.WARNING, "Cannot abort merge", e);
                throw new IOException(I18n.t("cannotAbortMerge"), e);
            }
        }
    }

    /** Returns the JGit {@link RepositoryState} (e.g. {@link RepositoryState#REBASING_INTERACTIVE}). */
    public RepositoryState getRepositoryState() {
        return repository != null ? repository.getRepositoryState() : RepositoryState.SAFE;
    }

    /**
     * A no-op {@link RebaseCommand.InteractiveHandler} that leaves the existing
     * todo-list steps and commit messages untouched.  Required for
     * {@code --continue} and {@code --skip} so JGit does not NPE when it
     * processes SQUASH / FIXUP steps whose handler reference is {@code null}.
     */
    private static final RebaseCommand.InteractiveHandler PASSTHROUGH_HANDLER =
            new RebaseCommand.InteractiveHandler() {
                @Override
                public void prepareSteps(List<org.eclipse.jgit.lib.RebaseTodoLine> steps) {
                    // leave the existing plan unchanged
                }
                @Override
                public String modifyCommitMessage(String msg) {
                    return msg;
                }
            };

    /** Runs {@code git rebase --continue} after conflicts are staged. */
    public RebaseResult rebaseContinue() throws Exception {
        try (Git git = new Git(repository)) {
            RebaseCommand command = git.rebase();
            command
                    .setOperation(RebaseCommand.Operation.CONTINUE)
                    .runInteractively(PASSTHROUGH_HANDLER);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        }
    }

    /** Runs {@code git rebase --abort} and restores the original branch state. */
    public RebaseResult rebaseAbort() throws Exception {
        try (Git git = new Git(repository)) {
            RebaseCommand command = git.rebase();
            command.setOperation(RebaseCommand.Operation.ABORT);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        }
    }

    /**
     * Runs {@code git rebase --skip}, discarding the current commit and continuing
     * with the next one.  Use this when {@link #rebaseContinue()} returns
     * {@link RebaseResult.Status#NOTHING_TO_COMMIT} (the conflict was resolved by
     * accepting the upstream version, producing an empty commit).
     */
    public RebaseResult rebaseSkip() throws Exception {
        try (Git git = new Git(repository)) {
            RebaseCommand command = git.rebase();
            command
                    .setOperation(RebaseCommand.Operation.SKIP)
                    .runInteractively(PASSTHROUGH_HANDLER);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        }
    }

    /**
     * @param upstream the name of the upstream branch
     * @return rebase result
     * @throws Exception * @throws IOException in case of error
     */
    public RebaseResult rebaseBranch(final String upstream) throws Exception {
        try (Git git = new Git(repository)) {
            RebaseCommand command = git.rebase();
            command
                    .setUpstream(upstream)
                    .setPreserveMerges(true);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        }
    }

    /**
     * Returns all commits reachable from HEAD that are <em>not</em> reachable
     * from {@code baseCommitSha}, in newest-first order (HEAD first).
     * These are the commits that would be rebased in an interactive rebase
     * with the given commit as the upstream.
     *
     * @param baseCommitSha full or abbreviated SHA of the upstream/base commit
     * @return ordered list of commits to rebase (newest first), empty if none
     * @throws Exception on JGit errors
     */
    public List<RevCommit> getCommitsInRange(final String baseCommitSha) throws Exception {
        try (Git git = new Git(repository)) {
            ObjectId headId = repository.resolve(Constants.HEAD);
            ObjectId baseId = repository.resolve(baseCommitSha);
            if (headId == null || baseId == null) return Collections.emptyList();
            List<RevCommit> result = new ArrayList<>();
            LogCommand command = git.log();
            command.addRange(baseId, headId);
            addCommandLine(docGen.commandLine(command));
            for (RevCommit c : command.call()) {
                result.add(c);
            }
            return result;
        }
    }

    /**
     * Returns commits reachable from {@code branchFullName} that are NOT reachable from HEAD,
     * i.e. the commits that would be brought in by merging that branch, newest first.
     */
    public List<RevCommit> getCommitsToMerge(final String branchFullName) throws Exception {
        try (Git git = new Git(repository)) {
            ObjectId headId  = repository.resolve(Constants.HEAD);
            ObjectId branchId = repository.resolve(branchFullName);
            if (headId == null || branchId == null) return Collections.emptyList();
            List<RevCommit> result = new ArrayList<>();
            LogCommand command = git.log();
            command.addRange(headId, branchId);
            addCommandLine(docGen.commandLine(command));
            for (RevCommit c : command.call()) {
                result.add(c);
            }
            return result;
        }
    }

    /**
     * Performs an interactive rebase of the current branch onto {@code upstream}.
     *
     * <p>The {@code steps} list must be in <em>newest-first display order</em>
     * (as returned by {@link com.az.gitember.dialog.InteractiveRebaseDialog#getSteps()}).
     * This method reverses the list internally before handing it to JGit, which
     * applies commits oldest-first.
     *
     * <p>Steps marked {@code DROP} are excluded from the rebase plan entirely.
     * For {@code REWORD} steps, the commit message in the step is used as the
     * new message.  For {@code SQUASH}, the default combined message is kept.
     *
     * @param upstream full SHA of the base/upstream commit
     * @param steps    ordered rebase plan from the interactive rebase dialog
     * @return the result of the rebase operation
     * @throws Exception on JGit errors
     */
    public RebaseResult interactiveRebase(
            final String upstream,
            final List<com.az.gitember.dialog.InteractiveRebaseDialog.RebaseStep> steps)
            throws Exception {

        // Reverse to oldest-first (JGit applies from oldest commit to newest)
        final List<com.az.gitember.dialog.InteractiveRebaseDialog.RebaseStep> plan =
                new ArrayList<>(steps);
        Collections.reverse(plan);

        // Queue of new messages for REWORD steps, in execution order
        final java.util.Deque<String> rewordQueue = new java.util.ArrayDeque<>();
        for (com.az.gitember.dialog.InteractiveRebaseDialog.RebaseStep s : plan) {
            if (s.getAction() == com.az.gitember.dialog.InteractiveRebaseDialog.RebaseAction.REWORD) {
                rewordQueue.add(s.getMessage());
            }
        }

        try (Git git = new Git(repository)) {
            RebaseCommand command = git.rebase();
            command
                    .setUpstream(upstream)
                    .runInteractively(new RebaseCommand.InteractiveHandler() {

                        /**
                         * Replace JGit's default plan with the user's plan.
                         * Matches dialog steps to JGit steps by SHA prefix, reorders
                         * them, sets the appropriate action, and skips DROP steps.
                         */
                        @Override
                        public void prepareSteps(
                                List<org.eclipse.jgit.lib.RebaseTodoLine> jgitSteps) {

                            // Build lookup: abbreviated-sha-from-JGit → RebaseTodoLine
                            Map<String, org.eclipse.jgit.lib.RebaseTodoLine> lookup =
                                    new LinkedHashMap<>();
                            for (org.eclipse.jgit.lib.RebaseTodoLine line : jgitSteps) {
                                lookup.put(line.getCommit().name(), line);
                            }

                            List<org.eclipse.jgit.lib.RebaseTodoLine> reordered =
                                    new ArrayList<>();
                            for (com.az.gitember.dialog.InteractiveRebaseDialog.RebaseStep s
                                    : plan) {
                                // DROP: simply omit the step from the plan
                                if (s.getAction() ==
                                        com.az.gitember.dialog.InteractiveRebaseDialog.RebaseAction.DROP) {
                                    continue;
                                }

                                // Match by SHA prefix (dialog stores full SHA, JGit abbreviates)
                                org.eclipse.jgit.lib.RebaseTodoLine matched = null;
                                for (Map.Entry<String, org.eclipse.jgit.lib.RebaseTodoLine>
                                        entry : lookup.entrySet()) {
                                    String jSha = entry.getKey();
                                    String dSha = s.getFullSha();
                                    if (dSha.startsWith(jSha) || jSha.startsWith(dSha)) {
                                        matched = entry.getValue();
                                        break;
                                    }
                                }
                                if (matched != null) {
                                    org.eclipse.jgit.lib.RebaseTodoLine.Action jgitAction =
                                            toJGitAction(s.getAction());
                                    try {
                                        matched.setAction(jgitAction);
                                    } catch (org.eclipse.jgit.errors.IllegalTodoFileModification ex) {
                                        log.log(Level.WARNING,
                                                "Could not set rebase action to " + jgitAction, ex);
                                    }
                                    reordered.add(matched);
                                }
                            }

                            jgitSteps.clear();
                            jgitSteps.addAll(reordered);
                        }

                        /**
                         * Called for REWORD steps (returns the user's new message) and
                         * SQUASH steps (returns the combined template unchanged).
                         */
                        @Override
                        public String modifyCommitMessage(String currentMessage) {
                            // Squash/fixup combined messages start with a JGit comment header
                            if (currentMessage != null
                                    && currentMessage.contains("# This is a combination")) {
                                return currentMessage;
                            }
                            return rewordQueue.isEmpty() ? currentMessage : rewordQueue.poll();
                        }
                    });
            addCommandLine(docGen.commandLine(command));
            return command.call();
        }
    }

    /**
     * Maps a {@link com.az.gitember.dialog.InteractiveRebaseDialog.RebaseAction} to the
     * corresponding JGit {@link org.eclipse.jgit.lib.RebaseTodoLine.Action}.
     * {@code DROP} is handled externally by excluding the step; this method
     * must not be called for DROP.
     */
    private static org.eclipse.jgit.lib.RebaseTodoLine.Action toJGitAction(
            com.az.gitember.dialog.InteractiveRebaseDialog.RebaseAction action) {
        return switch (action) {
            case PICK   -> org.eclipse.jgit.lib.RebaseTodoLine.Action.PICK;
            case REWORD -> org.eclipse.jgit.lib.RebaseTodoLine.Action.REWORD;
            case SQUASH -> org.eclipse.jgit.lib.RebaseTodoLine.Action.SQUASH;
            case FIXUP  -> org.eclipse.jgit.lib.RebaseTodoLine.Action.FIXUP;
            case DROP   -> org.eclipse.jgit.lib.RebaseTodoLine.Action.PICK; // fallback, never reached
        };
    }

    public ScmBranch getCurrentScmBranch() {
        try {
            String branch = getEffectiveBranch();
            String sha = getHead().getSha();
            return new ScmBranch(branch, branch, ScmBranch.BranchType.LOCAL, sha);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Get list of branches.
     *
     * @return list of local branches.
     */
    public List<ScmBranch> getBranches() throws Exception {
        return getBranches(ListBranchCommand.ListMode.ALL,
                Constants.R_HEADS, ScmBranch.BranchType.LOCAL);
    }

    /**
     * Get list of branches.
     *
     * @return list of local branches.
     */
    public List<ScmBranch> getRemoteBranches() throws Exception {

        return getBranches(ListBranchCommand.ListMode.REMOTE,
                Constants.R_REMOTES + Constants.DEFAULT_REMOTE_NAME + '/', ScmBranch.BranchType.REMOTE);
    }


    private List<ScmBranch> getBranches(final ListBranchCommand.ListMode listMode,
                                        final String prefix,
                                        final ScmBranch.BranchType branchType) throws Exception {

        try (Git git = new Git(repository)) {

            CommitInfo head = this.getHead();

            ListBranchCommand command = git.branchList();
            command.setListMode(listMode);
            addCommandLine(docGen.commandLine(command));
            List<Ref> branchLst = command.call();

            List<ScmBranch> rez = branchLst
                    .stream()
                    .filter(r -> r != null && r.getName() != null && (r.getName().startsWith(prefix) || ("HEAD".equals(r.getName()) && Constants.R_HEADS.equals(prefix))))
                    .map(r -> getScmBranch(prefix, branchType, r))
                    .filter(Objects::nonNull)
                    .map(i -> {
                        i.setHead(i.getFullName().equals(head.getName()));
                        return i;
                    })
                    .sorted(Comparator.comparing(ScmBranch::getShortName))
                    .collect(Collectors.toList());


            // Just check is local branch has remote part
            if (Constants.R_HEADS.equals(prefix)) {
                Config cfg = repository.getConfig();
                for (ScmBranch item : rez) {
                    checkIsTrackingRemoteBranch(cfg, item);
                }

            }
            return rez;
        }
    }

    private ScmBranch getScmBranch(String prefix, ScmBranch.BranchType branchType, Ref r) {
        if (r == null || r.getName() == null) {
            log.log(Level.WARNING, "Invalid ref provided to getScmBranch");
            return null;
        }

        int aheadCount = 0;
        int behindCount = 0;

        try {
            BranchTrackingStatus trackingStatus = BranchTrackingStatus.of(repository, r.getName());
            if (trackingStatus != null) {
                aheadCount = trackingStatus.getAheadCount();
                behindCount = trackingStatus.getBehindCount();
            }
        } catch (IOException e) {
            log.log(Level.WARNING, "Cannot get branch tracking status for " + r.getName(), e);
        }

        return new ScmBranch(
                "HEAD".equals(r.getName()) ? r.getName() : r.getName().substring(prefix.length()),
                r.getName(),
                branchType,
                r.getObjectId() != null ? r.getObjectId().getName() : "",
                aheadCount,
                behindCount
        );
    }

    private void checkIsTrackingRemoteBranch(Config cfg, ScmBranch item) {
        String remote = cfg.getString("branch", item.getShortName(), ConfigConstants.CONFIG_KEY_REMOTE);
        if (remote != null) {
            String mergeRef = cfg.getString("branch", item.getShortName(), "merge");
            String shortRemoteName = mergeRef.substring(Constants.R_HEADS.length());
            item.setRemoteName(shortRemoteName);
            item.setRemoteMergeName(mergeRef);
        }
    }


    /**
     * Get list of revision, where given file was changed
     *
     * @param fileName given fileName
     * @return list of revisions where file was changed.
     * @throws Exception
     */
    public List<ScmRevisionInformation> getFileHistory(final String fileName, final String commitIdToStartFrom) throws Exception {
        final ArrayList<ScmRevisionInformation> rez = new ArrayList<>();
        try (Git git = new Git(repository)) {
            final LogCommand cmd = git.log();
            cmd
                    .setRevFilter(RevFilter.ALL)
                    .addPath(fileName);
            if (commitIdToStartFrom != null) {
                cmd.add(repository.resolve(commitIdToStartFrom));
            }
            final Iterable<RevCommit> revCommits = cmd.call();
            for (RevCommit revCommit : revCommits) {
                final ScmRevisionInformation info = adapt(revCommit, fileName);
                rez.add(info);
                if (rez.size() >= 1024) {
                    break;
                }
            }
        }
        return rez;
    }

    /**
     * Get list of revision, where given file was changed
     *
     * @param fileName given fileName
     * @return list of revisions where file was changed.
     * @throws Exception in case of errors
     */
    public List<ScmRevisionInformation> getFileHistory(final String fileName) throws Exception {

        return getFileHistory(fileName, null);

    }

    public Map<String, Set<String>> search(List<PlotCommit> commits, String term, boolean luceneIndexed) {
        Map<String, Set<String>> searchResultMap = new ConcurrentHashMap<>();
        String searchString = term.toLowerCase();

        Thread threadSearch1 = new Thread(() -> {
            commits.forEach(
                    plotCommit -> {

                        // adapt() re-reads the body of this one commit, so the message and the
                        // author are taken from the information it built rather than from the
                        // (body-less) commit itself.
                        final ScmRevisionInformation info = adapt(plotCommit);
                        final List<ScmItem> affectedItems = info.getAffectedItems();

                        if (
                                contains(info.getShortMessage(), searchString)
                                        || contains(info.getFullMessage(), searchString)
                                        || plotCommit.getName().toLowerCase().contains(searchString)
                                        || contains(info.getAuthorEmail(), searchString)
                                        || prersonIndentContains(committerOf(plotCommit), searchString)
                                        || affectedItems.stream().anyMatch(scmItem -> scmItem.getShortName().toLowerCase().contains(searchString))
                        ) {

                            Set<String> affectedFiles = searchResultMap.computeIfAbsent(plotCommit.getName(), s -> new HashSet<String>());

                            affectedItems.stream().forEach(
                                    item -> {
                                        if (item.getShortName().toLowerCase().contains(searchString)) {
                                            affectedFiles.add(item.getShortName());
                                        }
                                    }
                            );
                        }
                    }
            );

        });

        Thread threadSearch2 = new Thread(() -> {
            if (luceneIndexed) {
                SearchService service = getSearchService();
                try {
                    Map<String, Set<String>> lucineMap = service.search(term);
                    lucineMap.keySet().forEach(key -> {
                        Set<String> affectedFiles = searchResultMap.computeIfAbsent(key, s -> new HashSet<>());
                        affectedFiles.addAll(lucineMap.get(key));
                        lucineMap.get(key).clear();
                    });
                } catch (RuntimeException ex) {
                    log.log(Level.WARNING, "Cannot perform lucene search operation ", ex);
                    log.log(Level.WARNING, "Will try to drop index and disable search using lucine");

                    getSearchService().dropIndex();
                    if (owner != null) {
                        owner.setIndexed(false);
                        Context.saveSettings();
                    }
                }

            }
        });

        threadSearch2.start();
        threadSearch1.start();

        try {
            threadSearch2.join();
            threadSearch1.join();
        } catch (InterruptedException e) {
            log.log(Level.SEVERE, "thread join excption ", e);
        }

        return searchResultMap;
    }

    SearchService service = null;

    public synchronized SearchService getSearchService() {
        if (service == null) {
            service = new SearchService(projectFolder());
        }
        return service;
    }

    /**
     * Work-tree path WITH a trailing separator — byte-compatible with the legacy
     * {@code Context.getProjectFolder()} expression that {@code SearchService} has always
     * md5-hashed to locate its Lucene index directory; changing it would silently orphan
     * every existing history index.
     */
    private String projectFolder() {
        if (owner != null) {
            return owner.getProjectFolder();
        }
        try {
            File wt = repository != null ? repository.getWorkTree() : null;
            return wt != null ? wt.getAbsolutePath() + File.separator : "";
        } catch (RuntimeException e) {
            // NoWorkTreeException on a bare repository
            return "";
        }
    }

    /** Per-project when {@link #owner} is set, per-instance otherwise -- never a single
     *  process-wide map shared by every repo. */
    /*private Map<String, ScmRevisionInformation> revCache() {
        return owner != null ? owner.getScmRevisionInformationCache() : localRevCache;
    }*/

    /**
     * Builds a Lucene index over the most recent {@code maxCommits} commits
     * (pass {@code 0} or negative to index all commits).
     *
     * @param commits          full PlotCommit list (already loaded in Context)
     * @param maxCommits       upper bound; ≤0 means "all"
     * @param progressCallback receives (processedCount, totalCount) on the calling thread
     */
    @SuppressWarnings("unchecked")
    public void indexHistory(java.util.List<org.eclipse.jgit.revplot.PlotCommit> commits,
                             int maxCommits,
                             java.util.function.BiConsumer<Integer, Integer> progressCallback)
            throws Exception {
        SearchService svc = getSearchService();
        svc.dropIndex();       // wipe any previous index
        // Re-create after drop
        service = new SearchService(projectFolder());
        svc = service;

        int total = (maxCommits > 0) ? Math.min(maxCommits, commits.size()) : commits.size();
        int filesIndexed = 0;

        for (int i = 0; i < total; i++) {
            org.eclipse.jgit.revplot.PlotCommit pc = commits.get(i);
            try {
                com.az.gitember.data.ScmRevisionInformation rev = adapt(pc, null);
                for (com.az.gitember.data.ScmItem item : rev.getAffectedItems()) {
                    try {
                        com.az.gitember.data.ScmItemDocument doc =
                                new com.az.gitember.data.ScmItemDocument(item);
                        svc.submitItemToReindex(doc);
                        filesIndexed++;
                    } catch (Exception ex) {
                        log.log(Level.FINE, "Skip indexing item: " + item.getShortName(), ex);
                    }
                }
            } catch (Exception ex) {
                log.log(Level.FINE, "Skip indexing commit: " + pc.getName(), ex);
            }
            if (progressCallback != null) progressCallback.accept(i + 1, total);
        }

        svc.commitIndex();

        // Persist the indexed flag
        if (owner != null) {
            owner.setIndexed(true);
            Context.saveSettings();
        }
        log.info("Lucene indexing complete: " + total + " commits, " + filesIndexed + " file versions");
    }

    private static boolean contains(final String value, final String lowerCaseTerm) {
        return value != null && value.toLowerCase().contains(lowerCaseTerm);
    }

    /** The committer of {@code commit}, or {@code null} when its body cannot be read. */
    private PersonIdent committerOf(final RevCommit commit) {
        RevCommit withBody = bodyOf(commit);
        if (withBody == null || withBody.getRawBuffer() == null) {
            return null;
        }
        return withBody.getCommitterIdent();
    }

    private boolean prersonIndentContains(PersonIdent prersonIndent, String searchString) {
        return prersonIndent != null
                && (prersonIndent.getEmailAddress() != null
                && prersonIndent.getEmailAddress().toLowerCase().contains(searchString.toLowerCase()));

    }


    /**
     * Gt list of tags.
     *
     * @return
     */
    public List<ScmBranch> getTags() {
        try (Git git = new Git(repository)) {
            ListTagCommand command = git.tagList();
            List<Ref> branchLst = command.call();
            return branchLst
                    .stream()
                    .map(r -> new ScmBranch(r.getName(), r.getName(), ScmBranch.BranchType.TAG, r.getObjectId().getName()))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot get tags", e);
        }
        return Collections.emptyList();
    }

    /**
     * Create new tag
     *
     * @param tagName tag name
     */
    public Ref createTag(String tagName,
                         String signOption,  boolean signTag, String pathToKey) throws IOException {
        configureSigner(signOption, signTag, pathToKey);
        try (Git git = new Git(repository)) {
            TagCommand command = git.tag();
            command
                    .setSigned(signTag)
                    .setName(tagName)
                    .setForceUpdate(true)
                    .setAnnotated(true);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot create tag " + tagName, e);
            throw new IOException(e.getMessage());
        }
    }




    /**
     * Create new tag at a specific commit.
     *
     * @param tagName   tag name
     * @param commitSha full or abbreviated commit SHA
     */
    public Ref createTag(String tagName, String commitSha,
                            String signOption,  boolean signTag, String pathToKey
    ) throws IOException {
        configureSigner(signOption, signTag, pathToKey);
        try (Git git = new Git(repository)) {
            ObjectId objectId = repository.resolve(commitSha);
            if (objectId == null) {
                throw new IOException(I18n.t("cannotResolveCommit", commitSha));
            }
            try (RevWalk revWalk = new RevWalk(repository))  {
                RevObject revObject = revWalk.parseAny(objectId);
                TagCommand command = git.tag();
                command
                        .setSigned(signTag)
                        .setName(tagName)
                        .setObjectId(revObject)
                        .setForceUpdate(true)
                        .setAnnotated(true);
                addCommandLine(docGen.commandLine(command));
                return command.call();
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot create tag " + tagName, e);
            throw new IOException(e.getMessage());
        }
    }



    /**
     * Delete a local tag.
     *
     * @param fullTagRef full ref name ({@code refs/tags/v1.0}) or short name ({@code v1.0})
     * @throws IOException on error
     */
    public void deleteLocalTag(String fullTagRef) throws IOException {
        String shortName = fullTagRef.startsWith("refs/tags/")
                ? fullTagRef.substring("refs/tags/".length()) : fullTagRef;
        try (Git git = new Git(repository)) {
            DeleteTagCommand command = git.tagDelete();
            command.setTags(shortName);
            addCommandLine(docGen.commandLine(command));
            command.call();
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot delete local tag " + shortName, e);
            throw new IOException(I18n.t("cannotDeleteTag", shortName), e);
        }
    }

    /**
     * Reads the Git note for {@code commitSha} from {@code refs/notes/commits}.
     * Returns {@code null} when the commit has no note or the notes ref is absent.
     * Notes live outside the commit object, so adding one does not change the SHA.
     */
    public String getCommitNote(String commitSha) {
        String noteText = null;
        if (repository != null && commitSha != null && !commitSha.isBlank()) {
            try (Git git = new Git(repository);
                 RevWalk walk = new RevWalk(repository)) {
                ObjectId id = repository.resolve(commitSha);
                if (id != null) {
                    RevCommit commit = walk.parseCommit(id);
                    ShowNoteCommand command = git.notesShow();
                    command.setObjectId(commit);
                    addCommandLine(docGen.commandLine(command));
                    Note note = command.call();
                    if (note != null && note.getData() != null) {
                        ObjectLoader loader = repository.open(note.getData());
                        noteText = new String(loader.getBytes(), StandardCharsets.UTF_8);
                    }
                }
            } catch (Exception e) {
                log.log(Level.FINE, "Cannot read git note for " + commitSha, e);
            }
        }
        return noteText;
    }

    /**
     * Adds or replaces the Git note on {@code commitSha} ({@code git notes add -f}).
     * Stored under {@code refs/notes/commits} via JGit's NoteMap.
     */
    public void addCommitNote(String commitSha, String message) throws IOException {
        if (repository == null) {
            throw new IOException(I18n.t("noRepository"));
        }
        if (commitSha == null || commitSha.isBlank()) {
            throw new IOException(I18n.t("commitIsRequired"));
        }
        if (message == null) {
            throw new IOException(I18n.t("noteMessageIsRequired"));
        }
        try (Git git = new Git(repository);
             RevWalk walk = new RevWalk(repository)) {
            ObjectId id = repository.resolve(commitSha);
            if (id == null) {
                throw new IOException(I18n.t("gitRepoService.cannotResolveCommit", commitSha));
            }
            RevCommit commit = walk.parseCommit(id);
            AddNoteCommand command = git.notesAdd();
            command.setObjectId(commit).setMessage(message);
            addCommandLine(docGen.commandLine(command));
            command.call();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot add git note for " + commitSha, e);
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Removes the Git note from {@code commitSha} ({@code git notes remove}).
     */
    public void removeCommitNote(String commitSha) throws IOException {
        if (repository == null) {
            throw new IOException(I18n.t("noRepository"));
        }
        if (commitSha == null || commitSha.isBlank()) {
            throw new IOException(I18n.t("commitIsRequired"));
        }
        try (Git git = new Git(repository);
             RevWalk walk = new RevWalk(repository)) {
            ObjectId id = repository.resolve(commitSha);
            if (id == null) {
                throw new IOException(I18n.t("gitRepoService.cannotResolveCommit", commitSha));
            }
            RevCommit commit = walk.parseCommit(id);
            RemoveNoteCommand command = git.notesRemove();
            command.setObjectId(commit);
            addCommandLine(docGen.commandLine(command));
            command.call();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot remove git note for " + commitSha, e);
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Push a local tag to the remote ({@code origin}).
     *
     * @param fullTagRef      full ref name ({@code refs/tags/v1.0})
     * @param progressMonitor progress monitor, may be {@code null}
     * @return push result summary
     * @throws Exception on error
     */
    public String pushTag(String fullTagRef, ProgressMonitor progressMonitor) throws Exception {
        com.az.gitember.data.RemoteRepoParameters params =
                com.az.gitember.data.RemoteRepoParameters.forCurrentRepo();
        RefSpec refSpec = new RefSpec(fullTagRef + ":" + fullTagRef);
        return remoteRepositoryPush(params, refSpec, false, progressMonitor);
    }

    /**
     * Delete a tag from the remote (the local tag is kept intact).
     *
     * @param fullTagRef full ref name ({@code refs/tags/v1.0})
     * @return push result summary
     * @throws Exception on error
     */
    public String deleteRemoteTag(String fullTagRef) throws Exception {
        com.az.gitember.data.RemoteRepoParameters params =
                com.az.gitember.data.RemoteRepoParameters.forCurrentRepo();
        RefSpec refSpec = new RefSpec().setSource(null).setDestination(fullTagRef);
        return remoteRepositoryPush(params, refSpec,  false, null);
    }

    public CommitInfo getHead() throws Exception {
        final Ref head = repository.exactRef(Constants.HEAD);
        if (head == null) {
            return new CommitInfo(null, null);
        }
        final String name = head.isSymbolic() ? head.getTarget().getName() : head.getName();
        return new CommitInfo(
                name,
                head.getObjectId() == null ? null : head.getObjectId().getName()
        );
    }

    /**
     * Returns the short branch name of the current checkout (the linked worktree's own HEAD
     * when the service was opened on a worktree).
     */
    private String getEffectiveBranch() throws IOException {
        return repository.getBranch();
    }

    /**
     * Create stash.
     *
     * @throws IOException in case of error.
     */
    public void stash(String msg) throws IOException {
        try (Git git = new Git(repository)) {
            StashCreateCommand cmd = git.stashCreate();
            if (StringUtils.isNotBlank(msg)) {
                cmd.setWorkingDirectoryMessage(msg);
            }
            cmd.call();
        } catch (GitAPIException e) {
            log.log(Level.SEVERE, "Cannot stash", e);
            throw new IOException(e.getMessage(), e.getCause());
        }
    }

    /**
     * Get stash list.
     *
     * @return list of stashed changes
     */
    public List<ScmRevisionInformation> getStashList() {

        try (Git git = new Git(repository)) {
            StashListCommand command = git.stashList();
            addCommandLine(docGen.commandLine(command));
            List<ScmRevisionInformation> rez = command.call()
                    .stream()
                    .map(revCommit -> adapt(revCommit, null))
                    .collect(Collectors.toList());
            for (int i = 0; i < rez.size(); i++) {
                rez.get(i).setStashIndex(i);
            }
            return rez;
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot get stash list", e);
        }


        return Collections.emptyList();
    }

    /**
     * Delete stash.
     *
     * @param stashRef stash reference id.
     * @throws IOException in case of errors.
     */
    public void deleteStash(int stashRef) throws IOException {
        try (Git git = new Git(repository)) {
            StashDropCommand command = git.stashDrop();
            command
                    .setStashRef(stashRef);
            addCommandLine(docGen.commandLine(command));
            command.call();
        } catch (GitAPIException e) {
            log.log(Level.SEVERE, "Cannot delete stash " + stashRef, e);
            throw new IOException(e.getMessage(), e.getCause());
        }
    }

    /**
     * Apply stash.
     *
     * @param stashRef stash ref
     * @throws IOException in case of errors.
     */
    public void applyStash(String stashRef) throws IOException {
        try (Git git = new Git(repository)) {
            StashApplyCommand command = git.stashApply();
            command
                    .setStashRef(stashRef);
            addCommandLine(docGen.commandLine(command));
            command.call();
        } catch (GitAPIException e) {
            log.log(Level.SEVERE, "Cannot spply stash " + stashRef, e);
            throw new IOException(e.getMessage(), e.getCause());
        }
    }

    /**
     * Renames a stash entry by rewriting the corresponding reflog line.
     * Git stores stash messages as reflog messages in {@code .git/logs/refs/stash};
     * stash@{0} is the last line, stash@{N} is at {@code size-1-N}.
     *
     * @param stashIndex 0-based stash index (stash@{N})
     * @param newMessage new message to store
     */
    public void renameStash(int stashIndex, String newMessage) throws IOException {
        // Stash reflog is shared by all worktrees, so it lives in the common git dir.
        File logFile = new File(repository.getCommonDirectory(), "logs/refs/stash");
        if (!logFile.exists()) throw new IOException(I18n.t("noStashLogFound"));

        List<String> lines = Files.readAllLines(logFile.toPath(), StandardCharsets.UTF_8);
        int lineIndex = lines.size() - 1 - stashIndex;
        if (lineIndex < 0 || lineIndex >= lines.size())
            throw new IOException(I18n.t("invalidStashIndex", stashIndex));

        String line = lines.get(lineIndex);
        int tabIdx = line.indexOf('\t');
        if (tabIdx < 0) throw new IOException(I18n.t("malformedStashLogLineAt", stashIndex));

        lines.set(lineIndex, line.substring(0, tabIdx + 1) + newMessage);
        Files.write(logFile.toPath(), lines, StandardCharsets.UTF_8);
    }

    /**
     * Reads reflog entries from HEAD, every local branch, and {@code refs/stash},
     * newest first.
     */
    public List<ScmReflogEntry> getReflogEntries() {
        List<ScmReflogEntry> entries = new ArrayList<>();
        try {
            addReflogEntries(entries, Constants.HEAD);
            Collection<Ref> heads = repository.getRefDatabase().getRefsByPrefix(Constants.R_HEADS);
            for (Ref ref : heads) {
                addReflogEntries(entries, ref.getName());
            }
            addReflogEntries(entries, Constants.R_STASH);
            entries.sort((a, b) -> {
                long wa = a.getWhen() != null ? a.getWhen().getTime() : 0L;
                long wb = b.getWhen() != null ? b.getWhen().getTime() : 0L;
                int cmp = Long.compare(wb, wa);
                if (cmp == 0) {
                    String sa = a.getSelector() != null ? a.getSelector() : "";
                    String sb = b.getSelector() != null ? b.getSelector() : "";
                    cmp = sa.compareTo(sb);
                }
                return cmp;
            });
        } catch (Exception e) {
            log.log(Level.WARNING, "Cannot read reflog", e);
        }
        return entries;
    }

    /**
     * Recreates a local branch pointing at {@code commitId} (deleted-branch recovery).
     */
    public Ref recoverDeletedBranch(String name, String commitId) throws IOException {
        return createBranch(commitId, name);
    }

    /**
     * Hard-resets HEAD and the working tree to {@code commitId} (undo a previous reset).
     */
    public Ref recoverHardReset(String commitId, ProgressMonitor progressMonitor) throws IOException {
        ObjectId id = repository.resolve(commitId);
        Ref result = null;
        if (id != null) {
            try (RevWalk walk = new RevWalk(repository)) {
                RevCommit commit = walk.parseCommit(id);
                result = resetBranch(commit, ResetCommand.ResetType.HARD, progressMonitor);
            }
        }
        if (result == null) {
            throw new IOException(I18n.t("gitRepoService.cannotResolveCommit", commitId));
        }
        return result;
    }

    /**
     * Recreates a local branch at a dangling / reset-away commit.
     */
    public Ref recoverDeletedCommit(String name, String commitId) throws IOException {
        return createBranch(commitId, name);
    }

    /**
     * Puts a dangling stash commit back on {@code refs/stash} (same idea as
     * {@code git stash store}).
     */
    public void recoverStash(String commitId) throws IOException {
        ObjectId id = repository.resolve(commitId);
        if (id == null) {
            throw new IOException(I18n.t("cannotResolveStashCommit", commitId));
        }
        try (RevWalk walk = new RevWalk(repository)) {
            walk.parseCommit(id);
        }
        RefUpdate ru = repository.updateRef(Constants.R_STASH);
        ru.setNewObjectId(id);
        ru.setForceUpdate(true);
        ru.setForceRefLog(true);
        ru.setRefLogMessage("recovered stash", false);
        RefUpdate.Result updateResult = ru.forceUpdate();
        if (updateResult == RefUpdate.Result.LOCK_FAILURE
                || updateResult == RefUpdate.Result.IO_FAILURE
                || updateResult == RefUpdate.Result.REJECTED
                || repository.resolve(Constants.R_STASH) == null) {
            throw new IOException(I18n.t("cannotRestoreStash", updateResult));
        }
    }

    private void addReflogEntries(List<ScmReflogEntry> target, String refName) {
        try {
            ReflogReader reader = repository.getReflogReader(refName);
            if (reader != null) {
                List<ReflogEntry> list = reader.getReverseEntries();
                String shortRef = shortReflogName(refName);
                for (int i = 0; i < list.size(); i++) {
                    ReflogEntry re = list.get(i);
                    ScmReflogEntry row = new ScmReflogEntry();
                    row.setRefName(refName);
                    row.setSelector(shortRef + "@{" + i + "}");
                    row.setNewId(re.getNewId() != null ? re.getNewId().getName() : "");
                    row.setOldId(re.getOldId() != null ? re.getOldId().getName() : "");
                    row.setComment(re.getComment() != null ? re.getComment() : "");
                    PersonIdent who = re.getWho();
                    if (who != null) {
                        row.setWhoName(who.getName());
                        row.setWhen(who.getWhen());
                    }
                    row.setKind(ScmReflogEntry.classify(refName, row.getComment()));
                    target.add(row);
                }
            }
        } catch (Exception e) {
            log.log(Level.FINE, "No reflog for " + refName, e);
        }
    }

    private static String shortReflogName(String refName) {
        String name = refName;
        if (Constants.HEAD.equals(refName)) {
            name = "HEAD";
        } else if (refName.startsWith(Constants.R_HEADS)) {
            name = refName.substring(Constants.R_HEADS.length());
        } else if (Constants.R_STASH.equals(refName)) {
            name = "stash";
        }
        return name;
    }

    /**
     * Revert changes or reolve conflict
     *
     * @param fileName file name
     * @param stage    stage
     */
    public void checkoutFile(final String fileName, CheckoutCommand.Stage stage) throws IOException {

        try (Git git = new Git(repository)) {
            try {
                CheckoutCommand cmd = git.checkout();
                cmd.addPath(fileName);
                if (stage != null) {
                    cmd.setStage(stage);
                }
                cmd.call();
            } catch (Exception e) {
                log.log(Level.WARNING, "Cannot checkout file " + fileName, e);
                throw new IOException(I18n.t("gitRepoService.cannotCheckout2", fileName), e);
            }
        }
    }

    /**
     * Returns the full text content of a conflicted file at the specified git stage:
     * <ul>
     *   <li>1 – BASE (common ancestor)</li>
     *   <li>2 – OURS  (our HEAD version)</li>
     *   <li>3 – THEIRS (incoming branch version)</li>
     * </ul>
     * Returns {@code null} if no staged entry exists for the given path and stage.
     *
     * @param relativePath path relative to the repository root (forward slashes)
     * @param stage        git stage index (1, 2, or 3)
     */
    public String getStagedFileContent(String relativePath, int stage) throws IOException {
        DirCache dirCache = repository.readDirCache();
        for (int i = 0; i < dirCache.getEntryCount(); i++) {
            DirCacheEntry entry = dirCache.getEntry(i);
            if (entry.getStage() == stage && entry.getPathString().equals(relativePath)) {
                ObjectLoader loader = repository.open(entry.getObjectId());
                return new String(loader.getBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    public CherryPickResult cherryPick(RevCommit revCommit) throws IOException {
        try (Git git = new Git(repository)) {
            try {
                CherryPickCommand cherryPickCommand = git.cherryPick();
                cherryPickCommand
                        .include(revCommit)
                        .setNoCommit(true)
                        .setStrategy(MergeStrategy.RECURSIVE);
                return cherryPickCommand.call();
            } catch (Exception e) {
                log.log(Level.WARNING, "Cannot cherry pick   " + revCommit, e);
                throw new IOException(I18n.t("cannotCherryPick", revCommit), e);
            }
        }

    }

    /**
     * {@code true} when the working copy or index has any change (staged, unstaged or untracked).
     */
    public boolean hasWorkingCopyChanges() {
        return !getStatuses(null).isEmpty();
    }

    /**
     * {@code true} when {@code sha} is HEAD of the current branch.
     */
    public boolean isHeadCommit(String sha) {
        boolean head = false;
        if (repository != null && sha != null) {
            try {
                ObjectId headId = repository.resolve(Constants.HEAD);
                ObjectId commitId = repository.resolve(sha);
                head = headId != null && commitId != null && headId.equals(commitId);
            } catch (Exception ex) {
                log.log(Level.FINE, "Cannot compare commit with HEAD", ex);
            }
        }
        return head;
    }

    /**
     * {@code true} when {@code sha} is reachable from HEAD (on the current branch, including HEAD).
     */
    public boolean isCommitOnHeadBranch(String sha) {
        boolean onBranch = false;
        if (repository != null && sha != null) {
            try {
                ObjectId headId = repository.resolve(Constants.HEAD);
                ObjectId commitId = repository.resolve(sha);
                if (headId != null && commitId != null) {
                    try (RevWalk walk = new RevWalk(repository)) {
                        onBranch = walk.isMergedInto(walk.parseCommit(commitId), walk.parseCommit(headId));
                    }
                }
            } catch (Exception ex) {
                log.log(Level.FINE, "Cannot determine whether commit is on HEAD branch", ex);
            }
        }
        return onBranch;
    }

    /**
     * Local undo of an unpushed commit on the current branch. HEAD is reset mixed to its parent
     * (changes stay in the working copy). An older unpushed commit is dropped with a rebase.
     */
    public void undoUnpushedCommit(RevCommit commit) throws Exception {
        if (commit != null && commit.getParentCount() > 0) {
            if (isHeadCommit(commit.getName())) {
                resetBranch(commit.getParent(0), ResetCommand.ResetType.MIXED, null);
            } else {
                String parentSha = commit.getParent(0).getName();
                List<RevCommit> range = getCommitsInRange(parentSha);
                List<com.az.gitember.dialog.InteractiveRebaseDialog.RebaseStep> steps = new ArrayList<>();
                for (RevCommit c : range) {
                    boolean drop = c.getName().equals(commit.getName());
                    steps.add(new com.az.gitember.dialog.InteractiveRebaseDialog.RebaseStep(
                            drop ? com.az.gitember.dialog.InteractiveRebaseDialog.RebaseAction.DROP
                                    : com.az.gitember.dialog.InteractiveRebaseDialog.RebaseAction.PICK,
                            c.getName(),
                            c.getShortMessage()));
                }
                RebaseResult result = interactiveRebase(parentSha, steps);
                if (result == null || !result.getStatus().isSuccessful()) {
                    String status = result == null ? "unknown" : String.valueOf(result.getStatus());
                    throw new IOException(I18n.t("undoFailedRebaseStatus", status));
                }
            }
        } else {
            throw new IOException(I18n.t("cannotUndoInitialCommit"));
        }
    }

    /**
     * Reset branch to given commit.
     * @param revCommit
     * @throws IOException
     */
    public Ref resetBranch(RevCommit revCommit, ResetCommand.ResetType mode, ProgressMonitor defaultProgressMonitor) throws IOException {
        try (Git git = new Git(repository)) {
            try {
                ResetCommand cmd = git.reset();
                cmd
                        .setRef(revCommit.getName())
                        .setProgressMonitor(defaultProgressMonitor)
                        .setMode(mode);
                return cmd.call();
            } catch (Exception e) {
                log.log(Level.WARNING, "Cannot reset to" + revCommit, e);
                throw new IOException(I18n.t("cannotResetTo", revCommit), e);
            }
        }
    }

    public List<Ref> revertCommit(RevCommit revCommit, ProgressMonitor defaultProgressMonitor) throws IOException {
        try (Git git = new Git(repository)) {
            try {
                RevertCommand revertCommand = git.revert();
                revertCommand
                        .setProgressMonitor(defaultProgressMonitor)
                        .include(revCommit);
                revertCommand.call();

                return revertCommand.getRevertedRefs();

            } catch (Exception e) {
                log.log(Level.WARNING, "Cannot revert " + revCommit, e);
                throw new IOException(I18n.t("cannotRevert", revCommit), e);
            }
        }
    }


    public boolean isLfsRepo() { //TODO make lazy
        return isLfsRepo(repository);
    }

    boolean isLfsRepo(Repository repo) {
        boolean lfs = false;
        if (repo != null && repo.getDirectory() != null) {
            Path attrPath = repo.isBare() ? null
                    : repo.getWorkTree().toPath().resolve(Const.GIT_ATTR_NAME);
            if (attrPath != null && Files.exists(attrPath)) {
                try {
                    String content = Files.readString(attrPath);
                    if (content.toLowerCase(Locale.ROOT).contains("filter=lfs")
                            || content.toLowerCase(Locale.ROOT).contains("lfs")) {
                        lfs = true;
                    }
                } catch (IOException e) {
                    log.log(Level.FINE, "Cannot read .gitattributes while detecting LFS", e);
                }
            }
            if (!lfs) {
                // JGit LFS stores objects under the (worktree) git dir; git-lfs uses the common dir.
                lfs = Files.exists(repo.getDirectory().toPath().resolve(Const.GIT_LFS_FOLDER))
                        || (repo.getCommonDirectory() != null
                            && Files.exists(repo.getCommonDirectory().toPath().resolve(Const.GIT_LFS_FOLDER)));
            }
        }
        return lfs;
    }


    /**
     * Save given fileName at given revision into given file name.
     *
     * @param revisionName revision name sha
     * @param fileName     file name
     * @return absolute path to saved file
     */
    public String saveFile(String revisionName, String fileName) throws IOException {

        final ObjectId lastCommitId = repository.resolve(revisionName);
        final String fileNameExtension = FilenameUtils.getExtension(fileName);
        final File temp = File.createTempFile(
                Const.TEMP_FILE_PREFIX,
                fileNameExtension.isEmpty() ? fileNameExtension : "." + fileNameExtension);
        deleteOnExit(temp);

        try (RevWalk revWalk = new RevWalk(repository);
             OutputStream outputStream = new FileOutputStream(temp)) {

            RevCommit commit = revWalk.parseCommit(lastCommitId);
            // and using commit's tree find the path
            RevTree tree = commit.getTree();

            // now try to find a specific file
            try (TreeWalk treeWalk = new TreeWalk(repository)) {
                treeWalk.addTree(tree);
                treeWalk.setRecursive(true);
                treeWalk.setFilter(PathFilter.create(fileName));
                if (!treeWalk.next()) {
                    throw new IllegalStateException("Did not find expected file " + fileName);
                }
                ObjectId objectId = treeWalk.getObjectId(0);
                ObjectLoader loader = repository.open(objectId);
                // and then one can the loader to read the file
                loader.copyTo(outputStream);
            }
            revWalk.dispose();
        }
        return temp.getAbsolutePath();
    }


    /**
     * Save given fileName at tree/revision into output stream.
     *
     * @param revisionName revision name
     * @param fileName     file name in repository
     * @return absolute path to saved diff file
     */
    public String getRawDiff(String revisionName,
                             String fileName) {

        String str;

        try (Git git = new Git(repository);
             PlotWalk plotWalk = new PlotWalk(repository)) {

            final ObjectId objId = repository.resolve(revisionName);
            final RevCommit root = plotWalk.parseCommit(objId);
            final RevCommit parent = root.getParent(0); //TODO is this correct parent ?

            OutputStream out = new ByteArrayOutputStream();
            DiffCommand diff = git.diff();
            diff
                    .setPathFilter(StringUtils.isNotBlank(fileName) ? PathFilter.create(fileName) : TreeFilter.ALL)
                    .setOutputStream(out)
                    .setSourcePrefix("old:")
                    .setDestinationPrefix("new:")
                    .setNewTree(getTreeIterator(repository, revisionName))
                    .setOldTree(getTreeIterator(repository, parent.name()));
            diff.call();
            str = out.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return str;
    }

    private AbstractTreeIterator getTreeIterator(Repository repo, String name) throws IOException {
        final ObjectId id = repo.resolve(name);
        final CanonicalTreeParser p = new CanonicalTreeParser();

        if (id == null) {
            throw new IllegalArgumentException(name);
        }

        try (ObjectReader or = repo.newObjectReader();
             RevWalk revWalk = new RevWalk(repo)) {
            p.reset(or, revWalk.parseTree(id));
            return p;
        }
    }


    public void removeFile(final String fileName) throws Exception {
        try (Git git = new Git(repository)) {
            RmCommand command = git.rm();
            command.addFilepattern(fileName);
            addCommandLine(docGen.commandLine(command));
            command.call();
        }
    }

    /**
     * Appends {@code fileName} to the repository-root {@code .gitignore} so Git stops listing
     * it. If the path is already in the index it is removed with {@code git rm --cached},
     * leaving the working-tree file in place. Calling this for {@code .gitignore} itself is a
     * no-op.
     *
     * @param fileName repo-relative path as reported by status (forward slashes)
     */
    public void addToGitIgnore(final String fileName) throws Exception {
        if (StringUtils.isNotBlank(fileName)) {
            String gitPath = fileName.replace('\\', '/');
            if (!isRootGitIgnore(gitPath)) {
                String pattern = toGitIgnorePattern(gitPath);
                Path ignorePath = repository.getWorkTree().toPath().resolve(Const.GIT_IGNORE_NAME);
                if (!gitIgnoreContains(ignorePath, pattern)) {
                    appendGitIgnorePattern(ignorePath, pattern);
                    log.log(Level.INFO, "Added {0} to {1}", new Object[]{pattern, Const.GIT_IGNORE_NAME});
                }
                if (isTrackedPath(gitPath)) {
                    try (Git git = new Git(repository)) {
                        RmCommand command = git.rm();
                        command.setCached(true).addFilepattern(gitPath);
                        addCommandLine(docGen.commandLine(command));
                        command.call();
                    }
                }
            }
        }
    }

    private boolean isRootGitIgnore(String gitPath) {
        return Const.GIT_IGNORE_NAME.equals(gitPath);
    }

    private String toGitIgnorePattern(String gitPath) {
        String pattern = gitPath;
        Path workPath = repository.getWorkTree().toPath().resolve(gitPath);
        if (Files.isDirectory(workPath) && !pattern.endsWith("/")) {
            pattern = pattern + "/";
        }
        if (!pattern.startsWith("/")) {
            pattern = "/" + pattern;
        }
        return pattern;
    }

    private boolean gitIgnoreContains(Path ignorePath, String pattern) throws IOException {
        boolean contains = false;
        if (Files.exists(ignorePath)) {
            String unanchored = pattern.startsWith("/") ? pattern.substring(1) : pattern;
            for (String line : Files.readAllLines(ignorePath)) {
                String trimmed = line.trim();
                if (trimmed.equals(pattern) || trimmed.equals(unanchored)) {
                    contains = true;
                }
            }
        }
        return contains;
    }

    private void appendGitIgnorePattern(Path ignorePath, String pattern) throws IOException {
        String prefix = "";
        if (Files.exists(ignorePath)) {
            String existing = Files.readString(ignorePath);
            if (!existing.isEmpty() && !existing.endsWith("\n")) {
                prefix = "\n";
            }
        }
        Files.writeString(ignorePath, prefix + pattern + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private boolean isTrackedPath(String gitPath) throws IOException {
        boolean tracked = false;
        DirCache index = repository.readDirCache();
        if (index.findEntry(gitPath) >= 0) {
            tracked = true;
        } else {
            String prefix = gitPath.endsWith("/") ? gitPath : gitPath + "/";
            for (int i = 0; i < index.getEntryCount() && !tracked; i++) {
                if (index.getEntry(i).getPathString().startsWith(prefix)) {
                    tracked = true;
                }
            }
        }
        return tracked;
    }


    /**
     * @param defaultProgressMonitor optional
     */
    public void compressDatabase(ProgressMonitor defaultProgressMonitor) throws IOException {
        try (Git git = new Git(repository)) {
            try {
                GarbageCollectCommand command = git.gc();
                command.setProgressMonitor(defaultProgressMonitor);
                addCommandLine(docGen.commandLine(command));
                command.call();
            } catch (GitAPIException e) {
                log.log(Level.SEVERE, "Cannot clean up db", e);
                throw new IOException(e);
            }
        }
    }

    /**
     * Get statuses
     *
     * @return list of ScmItem
     */
    public List<ScmItem> getStatuses(ProgressMonitor progressMonitor) {
        final List<ScmItem> scmItems = new ArrayList<>();
        try {
            final String headRevStr = Constants.HEAD;
            ObjectId headId = repository.resolve(headRevStr);

            FileTreeIterator workingTreeIt = new FileTreeIterator(repository);
            IndexDiff diff = new IndexDiff(repository, headId, workingTreeIt);
            diff.diff();

            diff.getRemoved().forEach(item ->
                    scmItems.add(new ScmItem(item, new ScmItemAttribute().withStatus(ScmItem.Status.REMOVED))));
            diff.getMissing().forEach(item ->
                    scmItems.add(new ScmItem(item, new ScmItemAttribute().withStatus(ScmItem.Status.MISSED))));
            diff.getAdded().forEach(item ->
                    scmItems.add(new ScmItem(item, new ScmItemAttribute().withStatus(ScmItem.Status.ADDED))));
            diff.getUntracked().forEach(item ->
                    scmItems.add(new ScmItem(item, new ScmItemAttribute().withStatus(ScmItem.Status.UNTRACKED))));
            diff.getModified().forEach(item ->
                    scmItems.add(new ScmItem(item, new ScmItemAttribute().withStatus(ScmItem.Status.MODIFIED))));
            diff.getChanged().forEach(item ->
                    scmItems.add(new ScmItem(item, new ScmItemAttribute().withStatus(ScmItem.Status.CHANGED))));
            diff.getConflicting().forEach(item ->
                    scmItems.add(new ScmItem(item, new ScmItemAttribute().withStatus(ScmItem.Status.CONFLICT))));

            if (isLfsRepo()) {
                mergeLfs(scmItems, getLfsFiles(headRevStr));
            }

        } catch (Exception e) {
            System.out.println(e.getMessage() + " " + repository.getDirectory());
            e.printStackTrace();
            log.log(Level.SEVERE, "Cannot get statuses", e);
        }

        Collections.sort(scmItems);
        return scmItems;
    }

    /**
     * Returns every file the working copy is aware of — the tracked files (from the git index)
     * plus untracked, non-ignored files (from status) — as repo-relative, forward-slash paths.
     * Ignored files (build output, {@code .git}, …) are excluded. Used to feed the workspace
     * working-copy content index.
     */
    public java.util.Set<String> getWorkingTreeFiles() throws Exception {
        java.util.Set<String> files = new java.util.TreeSet<>();
        org.eclipse.jgit.dircache.DirCache dirCache = repository.readDirCache();
        for (int i = 0; i < dirCache.getEntryCount(); i++) {
            files.add(dirCache.getEntry(i).getPathString());
        }
        try (Git git = new Git(repository)) {
            StatusCommand command = git.status();
            files.addAll(command.call().getUntracked());
        }
        return files;
    }


    List<ScmItem> mergeLfs(final List<ScmItem> status, final List<ScmItem> lfs) {
        for (ScmItem scmItem : status) {
            for (ScmItem scmItemLfs : lfs) {
                if (scmItem.getShortName().equals(scmItemLfs.getShortName())) {
                    String lfsSub = scmItemLfs.getAttribute().getSubstatus();
                    scmItem.getAttribute().setSubstatus(lfsSub);
                    // JGit IndexDiff often reports pointer stubs as Modified because
                    // the LFS clean filter rewrites the working-tree pointer. That is
                    // not a real content change — show LFS:lfs_pointer instead.
                    String currentStatus = scmItem.getAttribute().getStatus();
                    if (ScmItem.Status.LFS_POINTER.equals(lfsSub)
                            && currentStatus != null
                            && !currentStatus.startsWith("Conflict")) {
                        scmItem.getAttribute().setStatus(ScmItem.Status.LFS);
                    }
                    lfs.remove(scmItemLfs);
                    break;
                }
            }
        }
        status.addAll(lfs);
        return status;
    }

    public List<ScmItem> getLfsFiles(String name) throws IOException {
        final List<ScmItem> rez = new ArrayList<>();
        final Ref head = repository.exactRef(name);
        try (RevWalk walk = new RevWalk(repository)) {
            final RevCommit commit = walk.parseCommit(head.getObjectId());
            final RevTree tree = commit.getTree();
            try (TreeWalk treeWalk = new TreeWalk(repository)) {
                final LfsPointerFilter filter = new LfsPointerFilter();

                treeWalk.addTree(tree);
                treeWalk.setRecursive(true);
                treeWalk.setFilter(filter);

                while (treeWalk.next()) {
                    if (treeWalk.isSubtree()) {
                        treeWalk.enterSubtree();
                    } else {
                        final String path = treeWalk.getPathString();
                        final Path filePath = Paths.get(projectFolder(), path);
                        final long sizeOnDisk = Files.size(filePath);
                        final String subStatus = (sizeOnDisk > LfsPointer.SIZE_THRESHOLD) ? ScmItem.Status.LFS_FILE : ScmItem.Status.LFS_POINTER;
                        final ScmItem scmItem = new ScmItem(
                                path, new ScmItemAttribute().withStatus(ScmItem.Status.LFS).withSubStatus(subStatus)
                        );
                        rez.add(scmItem);
                    }
                }
            }
        }
        return rez;
    }


    /**
     * Enables LFS on an existing repository by writing filter entries to .git/config
     * and creating the .git/lfs/tmp directory. Does not modify .gitattributes.
     */
    public void enableLfsOnExistingRepo() throws IOException {
        StoredConfig config = repository.getConfig();
        config.setString("filter", "lfs", "clean", CLEAN_NAME);
        config.setString("filter", "lfs", "smudge", SMUDGE_NAME);
        config.save();
        new File(repository.getDirectory().getAbsolutePath()
                + File.separator + Const.GIT_LFS_FOLDER
                + File.separator + "tmp").mkdirs();
    }

    /**
     * Returns the list of LFS-tracked patterns from .gitattributes.
     */
    public List<String> getLfsTrackedPatterns() throws IOException {
        Path attrPath = getGitAttrPath();
        if (!Files.exists(attrPath)) return Collections.emptyList();
        return GitAttributesUtil.getLsfPatters(Files.readString(attrPath));
    }

    /**
     * Adds an LFS tracking pattern to .gitattributes and stages the file.
     */
    public void lfsTrack(String pattern) throws IOException, GitAPIException {
        Path attrPath = getGitAttrPath();
        String existing = Files.exists(attrPath) ? Files.readString(attrPath) : "";
        String updated = GitAttributesUtil.addLfsPattern(existing, pattern);
        Files.writeString(attrPath, updated);
        try (Git git = new Git(repository)) {
            AddCommand command = git.add();
            command.addFilepattern(Const.GIT_ATTR_NAME);
            addCommandLine(docGen.commandLine(command));
            command.call();
        }
    }

    /**
     * Removes an LFS tracking pattern from .gitattributes and stages the file.
     */
    public void lfsUntrack(String pattern) throws IOException, GitAPIException {
        Path attrPath = getGitAttrPath();
        if (!Files.exists(attrPath)) return;
        String existing = Files.readString(attrPath);
        String updated = GitAttributesUtil.removeLfsPattern(existing, pattern);
        Files.writeString(attrPath, updated);
        try (Git git = new Git(repository)) {
            AddCommand command = git.add();
            command.addFilepattern(Const.GIT_ATTR_NAME);
            addCommandLine(docGen.commandLine(command));
            command.call();
        }
    }

    /**
     * Downloads all LFS objects referenced by HEAD that are missing from
     * the local LFS object store, then re-checks out each LFS path so the
     * smudge filter replaces pointer files with real content in the working tree.
     *
     * @param params credentials used for the LFS HTTPS transfer (token / user+pwd)
     */
    public void fetchLfsObjects(RemoteRepoParameters params) throws IOException {
        fetchLfsObjects(params, null);
    }

    /**
     * Downloads LFS objects referenced by HEAD. When {@code path} is not blank,
     * only that working-tree path is fetched; otherwise every LFS pointer on HEAD
     * is fetched.
     *
     * @param params credentials used for the LFS HTTPS transfer (token / user+pwd)
     * @param path   repo-relative path to fetch, or {@code null} for every LFS file
     */
    public void fetchLfsObjects(RemoteRepoParameters params, String path) throws IOException {
        Ref head = repository.exactRef(Constants.HEAD);
        Lfs lfs = null;
        List<LfsPointer> pointers = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        if (head != null && head.getObjectId() != null) {
            lfs = new Lfs(repository);
            try (RevWalk walk = new RevWalk(repository)) {
                RevCommit commit = walk.parseCommit(head.getObjectId());
                RevTree tree = commit.getTree();
                try (TreeWalk treeWalk = new TreeWalk(repository)) {
                    LfsPointerFilter filter = new LfsPointerFilter();
                    treeWalk.addTree(tree);
                    treeWalk.setRecursive(true);
                    treeWalk.setFilter(filter);
                    while (treeWalk.next()) {
                        LfsPointer pointer = filter.getPointer();
                        if (pointer != null) {
                            String treePath = treeWalk.getPathString();
                            if (StringUtils.isBlank(path) || path.equals(treePath)) {
                                pointers.add(pointer);
                                paths.add(treePath);
                            }
                        }
                    }
                }
            }
        }

        if (!pointers.isEmpty()) {
            // LfsConnectionFactory.getLfsUrl() checks lfs.url first; if absent it tries
            // SSH discovery (git-lfs-authenticate via JSch) which fails on SSH remotes.
            // Inject the HTTPS URL into the in-memory config so discovery is bypassed.
            StoredConfig repoCfg = repository.getConfig();
            boolean tempLfsUrl = false;
            if (repoCfg.getString("lfs", null, "url") == null) {
                String httpsUrl = sshRemoteToHttps(params.getUrl());
                if (httpsUrl != null) {
                    // LfsConnectionFactory appends /objects/batch to lfs.url, so the
                    // base URL must end with /info/lfs (GitHub LFS endpoint convention).
                    String lfsUrl = httpsUrl.endsWith("/info/lfs")
                            ? httpsUrl : httpsUrl + "/info/lfs";
                    repoCfg.setString("lfs", null, "url", lfsUrl);
                    tempLfsUrl = true;
                }
            }

            if (repoCfg.getString("lfs", null, "url") == null && !tempLfsUrl) {
                throw new LfsException(LfsException.Kind.NO_REMOTE,
                        I18n.t("cannotDownloadLfsFilesNo"));
            }

            // SmudgeFilter uses CredentialsProvider.getDefault() for the LFS HTTPS call.
            CredentialsProvider prevCp = CredentialsProvider.getDefault();
            try {
                if (StringUtils.isNotBlank(params.getAccessToken())) {
                    CredentialsProvider.setDefault(
                            new UsernamePasswordCredentialsProvider("oauth2", params.getAccessToken()));
                } else if (StringUtils.isNotBlank(params.getUserName())) {
                    CredentialsProvider.setDefault(
                            new UsernamePasswordCredentialsProvider(params.getUserName(), params.getUserPwd()));
                }
                SmudgeFilter.downloadLfsResource(lfs, repository,
                        pointers.toArray(new LfsPointer[0]));
            } catch (LfsException e) {
                throw e;
            } catch (Exception e) {
                throw wrapLfsError(I18n.t("downloadLfsFilesFailed"), e);
            } finally {
                CredentialsProvider.setDefault(prevCp);
                if (tempLfsUrl) {
                    repoCfg.unset("lfs", null, "url");
                }
            }

            // Write the real content from the LFS store directly into the working tree,
            // then refresh the index stat entries so that git status quick-check (mtime/size
            // comparison) treats these files as clean — matching what "git lfs checkout" does.
            List<String> updated = new ArrayList<>();
            for (int i = 0; i < paths.size(); i++) {
                Path lfsObjPath = lfs.getMediaFile(pointers.get(i).getOid());
                if (Files.exists(lfsObjPath)) {
                    Path workingPath = repository.getWorkTree().toPath().resolve(paths.get(i));
                    Files.createDirectories(workingPath.getParent());
                    Files.copy(lfsObjPath, workingPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    updated.add(paths.get(i));
                }
            }

            if (!updated.isEmpty()) {
                DirCache dc = repository.lockDirCache();
                try {
                    DirCacheEditor editor = dc.editor();
                    for (String p : updated) {
                        editor.add(new DirCacheEditor.PathEdit(p) {
                            @Override
                            public void apply(DirCacheEntry ent) {
                                File f = new File(repository.getWorkTree(), p);
                                if (f.exists()) {
                                    ent.setLastModified(java.time.Instant.ofEpochMilli(f.lastModified()));
                                    ent.setLength((int) f.length());
                                    // ObjectId (pointer hash) is intentionally left unchanged.
                                }
                            }
                        });
                    }
                    editor.commit();
                    dc.unlock();
                } catch (Exception e) {
                    log.log(Level.WARNING, "Could not refresh index stat after LFS checkout", e);
                    dc.unlock();
                }
            }
        }
    }

    /**
     * Uploads LFS objects for the current branch via the Git LFS Batch API.
     */
    public void uploadLfsObjects(RemoteRepoParameters params) throws IOException {
        resolveLfsApiBase(params);
        try {
            uploadLfsObjectsDirect(params, null);
        } catch (LfsException e) {
            throw e;
        } catch (Exception e) {
            throw wrapLfsError(I18n.t("uploadLfsFilesFailed"), e);
        }
    }

    /**
     * Git-style summary of an LFS path: HEAD pointer versus the working-tree
     * pointer (or downloaded content).
     */
    public String getLfsDiff(String path) throws IOException {
        LfsPointer headPtr = readLfsPointerFromRevision(Constants.HEAD, path);
        Path workPath = repository.getWorkTree().toPath().resolve(path);
        LfsPointer workPtr = null;
        boolean downloaded = false;
        long workSize = -1;
        if (Files.exists(workPath)) {
            workSize = Files.size(workPath);
            try (InputStream in = Files.newInputStream(workPath)) {
                workPtr = LfsPointer.parseLfsPointer(in);
            }
            if (workPtr == null && workSize > LfsPointer.SIZE_THRESHOLD) {
                downloaded = true;
            }
        }
        return formatLfsDiff(path, headPtr, workPtr, downloaded, workSize);
    }

    /**
     * Parses a Git LFS pointer file. Returns {@code null} when {@code text} is not a pointer.
     */
    public static LfsPointer parseLfsPointerText(String text) throws IOException {
        LfsPointer pointer = null;
        if (text != null) {
            pointer = LfsPointer.parseLfsPointer(
                    new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        }
        return pointer;
    }

    static String formatLfsDiff(String path, LfsPointer headPtr, LfsPointer workPtr,
                                boolean workDownloaded, long workSize) {
        StringBuilder sb = new StringBuilder();
        sb.append("LFS: ").append(path).append('\n');
        if (headPtr == null && workPtr == null && !workDownloaded) {
            sb.append("  Not an LFS pointer on HEAD or in the working tree.\n");
        } else {
            sb.append("  HEAD     ").append(describeLfsSide(headPtr, false, -1)).append('\n');
            sb.append(I18n.t("working")).append(describeLfsSide(workPtr, workDownloaded, workSize)).append('\n');
            if (headPtr != null && workPtr != null && headPtr.getOid().equals(workPtr.getOid())) {
                sb.append(I18n.t("pointersMatch")).append(headPtr.getOid().getName()).append(")\n");
            } else if (headPtr != null && workPtr != null) {
                sb.append(I18n.t("size")).append(headPtr.getSize())
                        .append(" \u2192 ").append(workPtr.getSize()).append('\n');
            }
        }
        return sb.toString();
    }

    private static String describeLfsSide(LfsPointer pointer, boolean downloaded, long size) {
        String text;
        if (pointer != null) {
            text = I18n.t("pointerOidSha256Size", pointer.getOid().getName(), pointer.getSize());
        } else if (downloaded) {
            text = I18n.t("downloadedContentSize", size);
        } else {
            text = "missing";
        }
        return text;
    }

    private LfsPointer readLfsPointerFromRevision(String revision, String path) throws IOException {
        LfsPointer pointer = null;
        ObjectId commitId = repository.resolve(revision);
        if (commitId != null) {
            try (RevWalk revWalk = new RevWalk(repository);
                 TreeWalk treeWalk = new TreeWalk(repository)) {
                RevCommit commit = revWalk.parseCommit(commitId);
                treeWalk.addTree(commit.getTree());
                treeWalk.setRecursive(true);
                treeWalk.setFilter(PathFilter.create(path));
                if (treeWalk.next()) {
                    ObjectLoader loader = repository.open(treeWalk.getObjectId(0));
                    if (loader.getSize() <= 8192) {
                        try (InputStream in = loader.openStream()) {
                            pointer = LfsPointer.parseLfsPointer(in);
                        }
                    }
                }
            }
        }
        return pointer;
    }

    /**
     * Creates a lock on {@code path} via the Git LFS locking API.
     */
    public LfsLock lockLfsFile(String path, RemoteRepoParameters params) throws IOException {
        try {
            String ref = currentLfsRefName();
            String body = "{\"path\":\"" + jsonEscape(path) + "\",\"ref\":{\"name\":\""
                    + jsonEscape(ref) + "\"}}";
            JsonNode response = lfsLockRequest("POST", "/locks", body, params);
            JsonNode lockNode = response.path("lock");
            if (lockNode.isMissingNode() || lockNode.path("id").asText("").isEmpty()) {
                throw new LfsException(LfsException.Kind.SERVER,
                        I18n.t("lockResponseDidNotInclude", path));
            }
            return parseLfsLock(lockNode);
        } catch (LfsException e) {
            throw e;
        } catch (Exception e) {
            throw wrapLfsError(I18n.t("lockLfsFileFailed", path), e);
        }
    }

    /**
     * Releases the lock on {@code path}. When {@code force} is true the lock is
     * broken even if another user owns it.
     */
    public void unlockLfsFile(String path, boolean force, RemoteRepoParameters params) throws IOException {
        try {
            LfsLock existing = findLfsLock(path, params);
            if (existing == null) {
                throw new LfsException(LfsException.Kind.NOT_LOCKED,
                        I18n.t("noLfsLockFound", path));
            }
            String ref = currentLfsRefName();
            String body = "{\"force\":" + force + ",\"ref\":{\"name\":\""
                    + jsonEscape(ref) + "\"}}";
            lfsLockRequest("POST", "/locks/" + existing.getId() + "/unlock", body, params);
        } catch (LfsException e) {
            throw e;
        } catch (Exception e) {
            throw wrapLfsError(I18n.t("unlockLfsFileFailed", path), e);
        }
    }

    /**
     * Lists locks from the remote LFS locking API.
     */
    public List<LfsLock> listLfsLocks(RemoteRepoParameters params) throws IOException {
        List<LfsLock> locks = new ArrayList<>();
        try {
            JsonNode response = lfsLockRequest("GET", "/locks", null, params);
            for (JsonNode node : response.path("locks")) {
                locks.add(parseLfsLock(node));
            }
        } catch (LfsException e) {
            throw e;
        } catch (Exception e) {
            throw wrapLfsError(I18n.t("listLfsLocksFailed"), e);
        }
        return locks;
    }

    private LfsLock findLfsLock(String path, RemoteRepoParameters params) throws IOException {
        LfsLock found = null;
        for (LfsLock lock : listLfsLocks(params)) {
            if (path.equals(lock.getPath())) {
                found = lock;
            }
        }
        return found;
    }

    private JsonNode lfsLockRequest(String method, String relativePath, String jsonBody,
                                    RemoteRepoParameters params) throws IOException {
        String base = resolveLfsApiBase(params);
        String authHeader = buildLfsAuthHeader(params);
        HttpURLConnection conn = openLfsHttp(base + relativePath, method, authHeader);
        conn.setRequestProperty("Accept", "application/vnd.git-lfs+json");
        if (jsonBody != null) {
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setRequestProperty("Content-Type", "application/vnd.git-lfs+json");
            conn.setFixedLengthStreamingMode(bytes.length);
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
        }
        int status = conn.getResponseCode();
        if (status == 401 || status == 403) {
            throw new LfsException(LfsException.Kind.AUTH,
                    I18n.t("lfsAuthenticationFailed", status, readHttpError(conn)));
        }
        if (status == 409) {
            throw new LfsException(LfsException.Kind.LOCKED,
                    I18n.t("fileIsAlreadyLocked", readHttpError(conn)));
        }
        if (status >= 400) {
            throw new LfsException(LfsException.Kind.SERVER,
                    I18n.t("lfsLockRequestFailed", status, readHttpError(conn)));
        }
        try (InputStream in = conn.getInputStream()) {
            return new ObjectMapper().readTree(in);
        }
    }

    private String resolveLfsApiBase(RemoteRepoParameters params) throws LfsException {
        String configured = repository.getConfig().getString("lfs", null, "url");
        String raw = configured;
        if (StringUtils.isBlank(raw) && params != null) {
            raw = params.getUrl();
        }
        if (StringUtils.isBlank(raw)) {
            raw = getOriginUrl();
        }
        if (StringUtils.isBlank(raw)) {
            throw new LfsException(LfsException.Kind.NO_REMOTE,
                    I18n.t("cannotTalkGitLfsNo"));
        }
        String httpsUrl = sshRemoteToHttps(raw);
        if (httpsUrl == null) {
            httpsUrl = raw;
        }
        if (httpsUrl.startsWith("file:") || httpsUrl.startsWith("/")) {
            throw new LfsException(LfsException.Kind.NO_REMOTE,
                    I18n.t("gitLfsRequiresHttpS"));
        }
        String lfsBase = httpsUrl.endsWith("/info/lfs") ? httpsUrl : httpsUrl + "/info/lfs";
        return lfsBase;
    }

    private String currentLfsRefName() throws IOException {
        String ref = Constants.R_HEADS + "master";
        String branch = getEffectiveBranch();
        if (StringUtils.isNotBlank(branch)) {
            ref = Constants.R_HEADS + branch;
        }
        return ref;
    }

    private static LfsLock parseLfsLock(JsonNode node) {
        String owner = node.path("owner").path("name").asText("");
        if (owner.isEmpty()) {
            owner = node.path("owner").path("id").asText("");
        }
        return new LfsLock(
                node.path("id").asText(""),
                node.path("path").asText(""),
                owner,
                node.path("locked_at").asText(""));
    }

    private static String jsonEscape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static LfsException wrapLfsError(String message, Exception e) {
        LfsException wrapped;
        if (e instanceof LfsException lfs) {
            wrapped = lfs;
        } else {
            String msg = e.getMessage() != null ? e.getMessage().toLowerCase(Locale.ROOT) : "";
            LfsException.Kind kind = LfsException.Kind.OTHER;
            if (msg.contains("401") || msg.contains("403")
                    || msg.contains("unauthorized") || msg.contains("authentication")) {
                kind = LfsException.Kind.AUTH;
            } else if (msg.contains("lock")) {
                kind = LfsException.Kind.LOCKED;
            }
            wrapped = new LfsException(kind, message + ": " + e.getMessage(), e);
        }
        return wrapped;
    }

    /**
     * Converts an SSH remote URL to its HTTPS equivalent, or returns the URL
     * unchanged if it is already HTTPS.  Returns {@code null} for unrecognised formats.
     *
     * <ul>
     *   <li>{@code git@github.com:user/repo.git} → {@code https://github.com/user/repo.git}</li>
     *   <li>{@code ssh://git@github.com/user/repo.git} → {@code https://github.com/user/repo.git}</li>
     * </ul>
     */
    private static String sshRemoteToHttps(String remoteUrl) {
        if (remoteUrl == null) return null;
        if (remoteUrl.startsWith("https://")) return remoteUrl;
        // SCP-style: git@host:path/repo.git
        if (remoteUrl.startsWith("git@")) {
            String rest = remoteUrl.substring(4);      // host:path/repo.git
            int colon = rest.indexOf(':');
            if (colon > 0) {
                return "https://" + rest.substring(0, colon) + "/" + rest.substring(colon + 1);
            }
        }
        // ssh://[user@]host/path/repo.git
        if (remoteUrl.startsWith("ssh://")) {
            try {
                java.net.URI uri = java.net.URI.create(remoteUrl);
                return "https://" + uri.getHost() + uri.getPath();
            } catch (IllegalArgumentException ignored) {
                // fall through
            }
        }
        return null;
    }

    private Path getGitAttrPath() {
        return repository.getWorkTree().toPath().resolve(Const.GIT_ATTR_NAME);
    }


    public int getCommitsCountByTree(final String treeName, final ProgressMonitor progressMonitor) {
        try (Git git = new Git(repository)) {
            int count = 0;
            Iterable<RevCommit> commits = Collections.emptyList();
            try {
                if (progressMonitor != null) {
                    progressMonitor.beginTask(I18n.t("countingRevisionOf", treeName), 0);
                }
                ObjectId head = repository.resolve(Constants.HEAD);
                LogCommand command = git.log();
                command
                        .add(head);
                addCommandLine(docGen.commandLine(command));
                commits = command.call();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            for (RevCommit ignored : commits) {
                count++;
            }
            if (progressMonitor != null) {
                progressMonitor.endTask();
            }
            return count;
        }

    }


    /**
     * Get revisions to visualize.
     *
     * <p>The returned commits carry no raw body -- {@link ScmPlotWalk} keeps only the short
     * message and author name the history table paints, which is what makes a full history of a
     * large repository affordable to hold open. Read the messages and idents of these commits
     * through {@link ScmPlotCommit#shortMessageOf(RevCommit)} /
     * {@link ScmPlotCommit#authorNameOf(RevCommit)}, or get everything from
     * {@link #adapt(RevCommit, String)}, which re-reads the body of the one commit asked about.
     *
     * @param treeName tree name
     * @param all      to visualize with merges
     * @return PlotCommitList<PlotLane>
     */
    public PlotCommitList<PlotLane> getCommitsByTree(final String treeName, final boolean all, final int qtyRevs, final ProgressMonitor progressMonitor) {


        final PlotCommitList<PlotLane> plotCommitList = new PlotCommitList<>();

        try (PlotWalk revWalk = new ScmPlotWalk(repository)) {

            if (treeName != null) {
                final ObjectId rootId = repository.resolve(treeName);
                final RevCommit root = revWalk.parseCommit(rootId);
                revWalk.markStart(root);
            }

            if (all) {
                revWalk.setTreeFilter(TreeFilter.ALL);

                Collection<Ref> allRefs = repository.getAllRefs().values();
                int idx = 0;
                if (progressMonitor != null) {
                    progressMonitor.beginTask(I18n.t("collectingRevision"), allRefs.size());
                }
                for (Ref ref : allRefs) {
                    revWalk.markStart(revWalk.parseCommit(ref.getObjectId()));
                    if (progressMonitor != null) {
                        idx++;
                        progressMonitor.update(idx);
                    }
                }
            }

            plotCommitList.source(revWalk);
            if (qtyRevs == -1) {
                plotCommitList.fillTo(Integer.MAX_VALUE);
            } else {
                plotCommitList.fillTo(qtyRevs);
            }

            revWalk.dispose();

            if (progressMonitor != null) {
                progressMonitor.endTask();
            }

        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot get commit to draw ", e);
        }

        return plotCommitList;
    }


    public List<AverageLiveTime> calculateAverageperMonth(final List<BranchLiveTime> brandLiveTimes, final StatWPParameters params) {
        if (params.isWorkingHours()) {
            brandLiveTimes.stream().forEach(BranchLiveTime::calculateDiff);
        }
        return branchLiveTimeAdapter.adapt(brandLiveTimes);
    }

    private Set<RevCommit> getRevCommits(PlotCommitList<PlotLane> treeNameHistory) {
        final Set<RevCommit> treeOnlyCommits = new HashSet<>();
        for (PlotCommit<PlotLane> plotLane : treeNameHistory) {
            for (int i = 0; i < plotLane.getChildCount(); i++) {
                PlotCommit plotCommit = plotLane.getChild(i);
                if (plotCommit.getLane().getPosition() == 0) {
                    treeOnlyCommits.add(plotCommit);
                }
            }
        }
        return treeOnlyCommits;
    }

    private RevCommit findParrent(RevCommit revCommit, Set<RevCommit> treeOnlyCommits) {

        if (revCommit.getParentCount() == 0) {
            return null;
        }
        RevCommit parrent = revCommit.getParent(0);
        if (treeOnlyCommits.contains(parrent)) {
            return parrent;
        }
        return findParrent(parrent, treeOnlyCommits);

    }


    /*TODO is it really need ? */
    private String getConflictSubStatus(String key, Map<String, IndexDiff.StageState> conflictingStageState) {

        return adaptConflictingState(conflictingStageState.get(key));
    }

    private String adaptConflictingState(IndexDiff.StageState stageState) {
        if (stageState == null) {
            return null;
        }
        switch (stageState) {

            case BOTH_DELETED:
                return ScmItem.Status.CONFLICT_BOTH_DELETED;
            case ADDED_BY_US:
                return ScmItem.Status.CONFLICT_ADDED_BY_US;
            case DELETED_BY_THEM:
                return ScmItem.Status.CONFLICT_DELETED_BY_THEM;
            case ADDED_BY_THEM:
                return ScmItem.Status.CONFLICT_ADDED_BY_THEM;
            case DELETED_BY_US:
                return ScmItem.Status.CONFLICT_DELETED_BY_US;
            case BOTH_ADDED:
                return ScmItem.Status.CONFLICT_BOTH_ADDED;
            case BOTH_MODIFIED:
                return ScmItem.Status.CONFLICT_BOTH_MODIFIED;
            default:
                return null;

        }
    }


    public Repository getRepository() {
        return repository;
    }

    public boolean isRepositoryHasRemoteUrl() {
        return getRepositoryRemoteUrl() != null;
    }

    public String getRepositoryRemoteUrl() {
        return getRepository().getConfig().getString(ConfigConstants.CONFIG_KEY_REMOTE, Constants.DEFAULT_REMOTE_NAME, ConfigConstants.CONFIG_KEY_URL);
    }


    //----------------------------------- Remote section ---------------------------------

    /**
     * Clone remote repository.
     *
     * @param params clone parameters
     */
    public void cloneRepository(final RemoteRepoParameters params,
                                final ProgressMonitor progressMonitor) throws Exception {

        final String reporitoryUrl = params.getUrl();

        final CloneCommand cmd = Git.cloneRepository();
        cmd
                .setURI(reporitoryUrl)
                .setDirectory(new File(params.getDestinationFolder()))
                .setCloneAllBranches(true)
                .setCloneSubmodules(params.withSubmodules())
                //.setNoCheckout(true)   // 🔥 important
                .setProgressMonitor(progressMonitor);

        if (StringUtils.isNotEmpty(params.getBranch())) {
            List<String> branches = Arrays.asList(params.getBranch().split(","));
            cmd
                    .setBranchesToClone(branches)
                    .setBranch(branches.getFirst())
                    .setCloneAllBranches(false);
        }

        if (params.getDepth() > 0) {
            cmd
                    .setDepth(params.getDepth())
                    .setCloneAllBranches(false);
        }
        configureTransportCommand(cmd, params);

        Git result = null;

        // Suppress the external git-lfs smudge/clean commands in the user config
        // for the duration of the clone checkout so JGit does not invoke the
        // external git-lfs binary during the initial checkout pass.
        // After clone the repo config is written with gitember's built-in filter
        // commands so subsequent checkouts use JGit's SmudgeFilter.
        // Note: we do NOT touch the system config — it may be read-only
        // (e.g. C:\Program Files\Git\etc\gitconfig on Windows requires admin).
        // If a system-wide git-lfs is active, clone will download actual LFS
        // content during checkout; that is acceptable (same as native git clone).
        Pair<String, String> smudgeAndCleanUser = configureLfsSupport(SystemReader.getInstance().getUserConfig());

        try {
            result = cmd.call();
            String rez = result.getRepository().getDirectory().getAbsolutePath();
            log.log(Level.INFO, MessageFormat.format("Clone {0} result {1}", reporitoryUrl, rez));
        } catch (TransportException te) {
            log.log(Level.WARNING, MessageFormat.format("Clone {0} error {1}", reporitoryUrl, te.getMessage()));
            throw te;
        } finally {
            if (result != null && isLfsRepo(result.getRepository())) {
                StoredConfig repoCfg = result.getRepository().getConfig();
                repoCfg.setString("filter", "lfs", "clean", GitRepoService.CLEAN_NAME);
                repoCfg.setString("filter", "lfs", "smudge", GitRepoService.SMUDGE_NAME);
                repoCfg.save();
                log.log(Level.INFO, MessageFormat.format("Repo {0} configured  with LFS support by gitember", reporitoryUrl));
            }
            rollbackLfsSupport(SystemReader.getInstance().getUserConfig(), smudgeAndCleanUser);
        }
    }


    /**
     * Temporally configure in the user config internal LFS
     *
     * @return pait of smugde and clean filterf for LFS
     * @throws Exception in case of error.
     */
    private Pair<String, String> configureLfsSupport(StoredConfig config) throws Exception {

        String smudge = config.getString("filter", "lfs", "smudge");
        String clean = config.getString("filter", "lfs", "clean");

        config.unset("filter", "lfs", "smudge");
        config.unset("filter", "lfs", "clean");

        config.save();
        return new Pair<>(smudge, clean);
    }

    private void rollbackLfsSupport(StoredConfig config, Pair<String, String> smudgeAndClean) throws Exception {
        if (smudgeAndClean == null) {
            log.log(Level.WARNING, "Null smudgeAndClean pair provided to rollbackLfsSupport");
            return;
        }

        String smudge = smudgeAndClean.getFirst();
        String clean = smudgeAndClean.getSecond();


        if (clean == null) {
            config.unset("filter", "lfs", "clean");
        } else {
            config.setString("filter", "lfs", "clean", clean);
        }

        if (smudge == null) {
            config.unset("filter", "lfs", "smudge");
        } else {
            config.setString("filter", "lfs", "smudge", smudge);
        }
        config.save();
    }


    public String getOriginUrl() {
        return repository.getConfig().getString("remote", "origin", "url");
    }

    public void setRemoteUrl(String remoteUrl) throws Exception {
        try (Git git = new Git(repository)) {
            RemoteSetUrlCommand remoteSetUrlCommand = git.remoteSetUrl();
            remoteSetUrlCommand.setRemoteUri(new URIish(remoteUrl));
            remoteSetUrlCommand.setRemoteName("origin");
            remoteSetUrlCommand.call();
        }
    }


    /**
     * Push to remote repo
     *
     * @param refSpec         spec
     * @param progressMonitor progress monitor
     * @return string with push details
     * @throws Exception in case of error
     */
    public String remoteRepositoryPush(final RemoteRepoParameters parameters,
                                       final RefSpec refSpec,
                                       final boolean force,
                                       final ProgressMonitor progressMonitor) throws Exception {
        try (Git git = new Git(repository)) {
            if(isRepositoryHasRemoteUrl()) {
                final PushCommand pushCommand = git.push();
                pushCommand
                        .setForce(force)
                        .setProgressMonitor(progressMonitor);
                if (refSpec != null) {
                    pushCommand.setRefSpecs(refSpec);
                }

                configureTransportCommand(pushCommand, parameters);

                final String projectRemoteUrl = git.getRepository()
                        .getConfig()
                        .getString("remote", "origin", "url");
                log.log(Level.INFO, "Pushing to " + projectRemoteUrl + " ref: " + refSpec);

                // Upload LFS objects via the batch API before the git push.
                // LfsPrePushHook in JGit 6.x does not honour CredentialsProvider.getDefault()
                // for its internal HTTP requests, so we implement the batch protocol directly.
                if (isLfsRepo()) {
                    uploadLfsObjectsDirect(parameters, refSpec);
                }

                addCommandLine(docGen.commandLine(pushCommand));

                Iterable<PushResult> pushResults = pushCommand.call();

                final FetchCommand fetchCommand = git.fetch();
                fetchCommand
                        .setCheckFetchedObjects(true)
                        .setRemoveDeletedRefs(true)
                        .setProgressMonitor(progressMonitor);

                configureTransportCommand(fetchCommand, parameters);

                addCommandLine(docGen.commandLine(fetchCommand));
                fetchCommand.call();

                StringBuilder stringBuilder = new StringBuilder();
                pushResults.forEach(pushResult -> {
                    pushResult.getRemoteUpdates().forEach(update -> {
                        stringBuilder.append(update.getRemoteName())
                                .append(": ")
                                .append(update.getStatus())
                                .append("\n");
                    });
                    String msgs = pushResult.getMessages();
                    if (msgs != null && !msgs.isBlank()) {
                        stringBuilder.append(msgs);
                    }
                    log.log(Level.INFO,
                            "Pushed " + pushResult.getMessages() + " " + pushResult.getURI()
                                    + " updates: " + pushResult.getRemoteUpdates());
                });
                return stringBuilder.toString();
            } else {
                return I18n.t("hasNoRemoteUrl", parameters.getDestinationFolder());
            }


        } catch (Exception e) {
            //} catch (CheckoutConflictException conflictException) {
            //.TransportException: https://github.com/iazarny/jmicroscope.git: Authentication is required but no CredentialsProvider has been registered
            log.log(Level.WARNING,
                    MessageFormat.format("Not pushed {0} ", e.getMessage()), e);
            throw e;
        }
    }


    /**
     * Returns all files that differ between two branch (or ref) tips.
     *
     * @param branchARef full ref name of the "old" branch (e.g. "refs/heads/main")
     * @param branchBRef full ref name of the "new" branch (e.g. "refs/heads/feature")
     * @return list of DiffEntry objects describing each changed file
     */
    public List<DiffEntry> getBranchDiff(String branchARef, String branchBRef) throws Exception {
        ObjectId aId = repository.resolve(branchARef);
        ObjectId bId = repository.resolve(branchBRef);
        if (aId == null) throw new IllegalArgumentException("Cannot resolve ref: " + branchARef);
        if (bId == null) throw new IllegalArgumentException("Cannot resolve ref: " + branchBRef);

        try (RevWalk walk = new RevWalk(repository);
             ObjectReader reader = repository.newObjectReader()) {

            RevCommit aCommit = walk.parseCommit(aId);
            RevCommit bCommit = walk.parseCommit(bId);

            CanonicalTreeParser oldTree = new CanonicalTreeParser();
            oldTree.reset(reader, aCommit.getTree());

            CanonicalTreeParser newTree = new CanonicalTreeParser();
            newTree.reset(reader, bCommit.getTree());

            try (Git git = new Git(repository)) {
                DiffCommand command = git.diff();
                command
                        .setOldTree(oldTree)
                        .setNewTree(newTree);
                addCommandLine(docGen.commandLine(command));
                return command.call();
            }
        }
    }

    /**
     * Returns a unified-diff text between two refs, truncated to {@code maxBytes}.
     * Suitable for feeding to an LLM for diff description.
     */
    public String getBranchDiffText(String branchARef, String branchBRef, int maxBytes) throws Exception {
        ObjectId aId = repository.resolve(branchARef);
        ObjectId bId = repository.resolve(branchBRef);
        if (aId == null) throw new IllegalArgumentException("Cannot resolve ref: " + branchARef);
        if (bId == null) throw new IllegalArgumentException("Cannot resolve ref: " + branchBRef);

        try (RevWalk walk = new RevWalk(repository);
             ObjectReader reader = repository.newObjectReader()) {

            RevCommit aCommit = walk.parseCommit(aId);
            RevCommit bCommit = walk.parseCommit(bId);

            CanonicalTreeParser oldTree = new CanonicalTreeParser();
            oldTree.reset(reader, aCommit.getTree());

            CanonicalTreeParser newTree = new CanonicalTreeParser();
            newTree.reset(reader, bCommit.getTree());

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (DiffFormatter df = new DiffFormatter(out)) {
                df.setRepository(repository);
                df.setContext(3);
                df.setDetectRenames(true);
                df.format(oldTree, newTree);
                df.flush();
            }
            byte[] bytes = out.toByteArray();
            if (bytes.length <= maxBytes) return out.toString(java.nio.charset.StandardCharsets.UTF_8);
            return new String(bytes, 0, maxBytes, java.nio.charset.StandardCharsets.UTF_8)
                    + "\n... [diff truncated] ...";
        }
    }

    /**
     * Returns a unified-diff text of the staged changes (index vs HEAD), truncated to
     * {@code maxBytes}. Suitable for feeding to an LLM for commit message generation.
     * On a brand-new repository with no commits yet, an empty-tree iterator is used as
     * the base so the full index is shown as additions.
     */
    public String getStagedDiffText(int maxBytes) throws Exception {
        try (ObjectReader reader = repository.newObjectReader()) {
            AbstractTreeIterator oldTree;
            ObjectId headId = repository.resolve(Constants.HEAD);
            if (headId != null) {
                try (RevWalk walk = new RevWalk(repository)) {
                    RevCommit headCommit = walk.parseCommit(headId);
                    CanonicalTreeParser tp = new CanonicalTreeParser();
                    tp.reset(reader, headCommit.getTree());
                    oldTree = tp;
                }
            } else {
                oldTree = new EmptyTreeIterator();
            }

            DirCacheIterator newTree = new DirCacheIterator(repository.readDirCache());

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (DiffFormatter df = new DiffFormatter(out)) {
                df.setRepository(repository);
                df.setContext(3);
                df.setDetectRenames(true);
                df.format(oldTree, newTree);
                df.flush();
            }
            byte[] bytes = out.toByteArray();
            if (bytes.length <= maxBytes) return out.toString(StandardCharsets.UTF_8);
            return new String(bytes, 0, maxBytes, StandardCharsets.UTF_8)
                    + "\n... [diff truncated] ...";
        }
    }

    /**
     * Returns files changed in a pull/merge request: diff between targetBranch (base) and
     * sourceBranch (head). Tries remote-tracking refs before local refs.
     *
     * @param sourceBranch PR head branch (e.g. "feature/my-feature")
     * @param targetBranch PR base branch (e.g. "main")
     * @return list of ScmItems describing each changed file
     */
    public List<ScmItem> getPrChangedFiles(String sourceBranch, String targetBranch) throws Exception {
        String sourceRef = resolveAnyRef(sourceBranch);
        String targetRef = resolveAnyRef(targetBranch);

        ObjectId sourceId = repository.resolve(sourceRef);
        ObjectId targetId = repository.resolve(targetRef);

        try (RevWalk walk = new RevWalk(repository);
             ObjectReader reader = repository.newObjectReader()) {

            RevCommit sourceCommit = walk.parseCommit(sourceId);
            RevCommit targetCommit = walk.parseCommit(targetId);

            // Find the merge base (common ancestor) — what GitHub/GitLab use for PR diffs
            walk.setRevFilter(RevFilter.MERGE_BASE);
            walk.markStart(sourceCommit);
            walk.markStart(targetCommit);
            RevCommit mergeBase = walk.next();

            RevCommit baseCommit = mergeBase != null ? mergeBase : targetCommit;

            CanonicalTreeParser baseTree = new CanonicalTreeParser();
            baseTree.reset(reader, walk.parseCommit(baseCommit.getId()).getTree());

            CanonicalTreeParser sourceTree = new CanonicalTreeParser();
            sourceTree.reset(reader, sourceCommit.getTree());

            try (Git git = new Git(repository)) {
                DiffCommand command = git.diff();
                command
                        .setOldTree(baseTree)
                        .setNewTree(sourceTree);
                addCommandLine(docGen.commandLine(command));
                return command.call()
                        .stream()
                        .map(this::adaptDiffEntry)
                        .collect(java.util.stream.Collectors.toList());
            }
        }
    }

    /**
     * Returns the SHA of the merge base (common ancestor) of two branches,
     * or null if the branches are not available locally.
     */
    public String getMergeBaseSha(String sourceBranch, String targetBranch) {
        try {
            ObjectId sourceId = repository.resolve(resolveAnyRef(sourceBranch));
            ObjectId targetId = repository.resolve(resolveAnyRef(targetBranch));
            try (RevWalk walk = new RevWalk(repository)) {
                RevCommit sourceCommit = walk.parseCommit(sourceId);
                RevCommit targetCommit = walk.parseCommit(targetId);
                walk.setRevFilter(RevFilter.MERGE_BASE);
                walk.markStart(sourceCommit);
                walk.markStart(targetCommit);
                RevCommit mergeBase = walk.next();
                return mergeBase != null ? mergeBase.getName() : null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    private String resolveAnyRef(String branchName) throws Exception {
        String[] candidates = {
            "refs/remotes/origin/" + branchName,
            "refs/heads/" + branchName,
            branchName
        };
        for (String ref : candidates) {
            if (repository.resolve(ref) != null) return ref;
        }
        throw new IllegalArgumentException("Cannot resolve branch: " + branchName);
    }

    /**
     * Returns the raw text content of a file at a given ref (branch / commit SHA).
     * Returns an empty string if the file does not exist in that ref.
     *
     * @param ref      branch full name or commit SHA
     * @param filePath path within the repository (e.g. "src/Main.java")
     */
    public String getFileContentAtRef(String ref, String filePath) throws Exception {
        ObjectId id = repository.resolve(ref);
        if (id == null) {
            // Plain branch name may not resolve — try remote-tracking and local ref variants
            try {
                id = repository.resolve(resolveAnyRef(ref));
            } catch (Exception ignored) {
                return ""; // branch genuinely not available locally
            }
        }
        if (id == null) return "";
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = walk.parseCommit(id);
            try (TreeWalk tw = TreeWalk.forPath(repository, filePath, commit.getTree())) {
                if (tw == null) return ""; // file absent in this ref
                return new String(repository.open(tw.getObjectId(0)).getBytes(), "UTF-8");
            }
        }
    }

    /**
     * Set track remote branch
     *
     * @param localBranch  local branch name
     * @param remoteBranch remote branch name
     * @return full remote name
     * @throws Exception in case of error
     */
    public String trackRemote(String localBranch, String remoteBranch) throws IOException {
        try (Git git = new Git(repository)) {
            final StoredConfig config = git.getRepository().getConfig();
            config.setString(ConfigConstants.CONFIG_BRANCH_SECTION, localBranch,
                    ConfigConstants.CONFIG_KEY_REMOTE, Constants.DEFAULT_REMOTE_NAME);
            config.setString(ConfigConstants.CONFIG_BRANCH_SECTION, localBranch,
                    ConfigConstants.CONFIG_KEY_MERGE, Constants.R_HEADS + remoteBranch);
            config.save();

            return git.getRepository().getConfig().getString(
                    ConfigConstants.CONFIG_BRANCH_SECTION,
                    localBranch,
                    ConfigConstants.CONFIG_KEY_MERGE);

        }
    }


    /**
     * Pull changes.
     *
     * @param remoteBranch optional name on remote repo,
     *                     i.e. with ref/heads/ prefix, if not provided command will fetch all
     * @return result of opertion
     * @throws Exception
     */
    public PullOperationResult remoteRepositoryPull(final RemoteRepoParameters parameters,
                                                    final String remoteBranch,
                                                    final ProgressMonitor progressMonitor) throws Exception {

        boolean lfsrepo = isLfsRepo();
        Pair<String, String> smudgeAndCleanRepo = null;
        Pair<String, String> smudgeAndCleanUser = null;

        try (Git git = new Git(repository)) {

            if (lfsrepo) { //TODO check ir required=false may help
                smudgeAndCleanRepo = configureLfsSupport(repository.getConfig());
                smudgeAndCleanUser = configureLfsSupport(SystemReader.getInstance().getUserConfig());
            }

            ObjectId oldHead = remoteBranch != null ? repository.resolve(remoteBranch) : repository.resolve("HEAD");

            PullCommand pullCommand = git.pull();
            pullCommand
                    .setRemoteBranchName(remoteBranch)
                    .setProgressMonitor(progressMonitor);
            configureTransportCommand(pullCommand, parameters);
            addCommandLine(docGen.commandLine(pullCommand));
            PullResult pullRez = pullCommand.call();

            // Prune stale remote-tracking refs that the pull's implicit fetch may not remove
            try {
                FetchCommand pruneCmd = git.fetch();
                pruneCmd.setRemoveDeletedRefs(true);
                configureTransportCommand(pruneCmd, parameters);
                pruneCmd.call();
            } catch (Exception ignored) {
                // Non-fatal: prune failure should not fail the pull
            }

            ObjectId head = remoteBranch != null ? repository.resolve(remoteBranch) : repository.resolve("HEAD");

            String serverMessages = pullRez.getFetchResult() != null
                    ? pullRez.getFetchResult().getMessages() : "";

            String headSha = head != null ? head.getName() : null;
            if (pullRez.isSuccessful()) {
                Triple<List<String>,List<String>,List<String>> rez = (oldHead != null && head != null)
                        ? getPullInfo(oldHead, head, git, remoteBranch)
                        : Triple.of(Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
                String status = pullRez.getMergeResult().getMergeStatus().toString();
                return new PullOperationResult(status, serverMessages,
                        rez.getLeft(), rez.getMiddle(), rez.getRight(), headSha);
            }
            String status = pullRez.getMergeResult().getMergeStatus().toString();
            return new PullOperationResult(status, serverMessages, null, null, null, headSha);
        } finally {
            if (smudgeAndCleanRepo != null) {
                rollbackLfsSupport(repository.getConfig(), smudgeAndCleanRepo);
                rollbackLfsSupport(SystemReader.getInstance().getUserConfig(), smudgeAndCleanUser);
            }
        }
    }



    private Triple<List<String>,List<String>,List<String>> getPullInfo(
            ObjectId oldHead,
            ObjectId newHead,
            Git git,
            String remoteBranch) throws IOException {

        RevCommit oldCommit;
        RevCommit newCommit;
        ObjectId oldRevTreeId;
        ObjectId newRevTreeId;


        try (RevWalk walk = new RevWalk(repository)) {
            oldCommit = walk.parseCommit(oldHead);
            oldRevTreeId = oldCommit.getTree().getId();

            newCommit = walk.parseCommit(newHead);
            newRevTreeId = newCommit.getTree().getId();
        }

        List<DiffEntry> diffs;
        try (ObjectReader reader = git.getRepository().newObjectReader()) {

            CanonicalTreeParser newTreeIter = new CanonicalTreeParser();
            newTreeIter.reset(reader, newRevTreeId);

            CanonicalTreeParser oldTreeIter = new CanonicalTreeParser();
            oldTreeIter.reset(reader, oldRevTreeId);


            try (DiffFormatter diffFormatter = new DiffFormatter(System.out)) {
                diffFormatter.setRepository(git.getRepository());
                diffs = diffFormatter.scan(oldTreeIter, newTreeIter);
            }
        }

        List<String> addedFiles = new ArrayList<>();
        List<String> deletedFiles = new ArrayList<>();
        List<String> updatedFiles = new ArrayList<>();

        for (DiffEntry diff : diffs) {
            switch (diff.getChangeType()) {
                case ADD:
                    addedFiles.add(diff.getNewPath());
                    break;
                case DELETE:
                    deletedFiles.add(diff.getOldPath());
                    break;
                case MODIFY:
                    updatedFiles.add(diff.getNewPath());
                    break;
                case RENAME:
                    updatedFiles.add(diff.getNewPath());
                    break;
                default:
                    break;
            }
        }

        return Triple.of(addedFiles,deletedFiles,updatedFiles);
    }
    private Optional<String> formatPullResult(Triple<List<String>,List<String>,List<String>> diffResult) {
        if (CollectionUtils.isNotEmpty(diffResult.getLeft())
                || CollectionUtils.isNotEmpty(diffResult.getMiddle())
                || CollectionUtils.isNotEmpty(diffResult.getRight())) {
            StringBuilder sb = new StringBuilder();
            fillInfo(sb, I18n.t("gitRepoService.added"), diffResult.getLeft());
            fillInfo(sb, I18n.t("gitRepoService.deleted"), diffResult.getMiddle());
            fillInfo(sb, I18n.t("gitRepoService.changed"), diffResult.getRight());
            return Optional.of(sb.toString());
        }
        return Optional.empty();
    }


    private void  fillInfo(StringBuilder sb, String sectionName, List<String> content) {
        if (CollectionUtils.isNotEmpty(content)) {
            sb.append(sectionName);
            sb.append("\n");
            content.forEach(s -> sb.append("  ").append(s).append("\n"));
        }
    }


    /**
     * Fetch all or particular branch.
     * <p>
     * //http://stackoverflow.com/questions/16319807/determine-if-a-branch-is-remote-or-local-using-jgit
     * //http://stackoverflow.com/questions/12927163/jgit-checkout-a-remote-branch
     *
     * @param remoteBranch    optional name on remote repo,
     *                        i.e. with ref/heads/ prefix, if not provided command will fetch all
     * @param progressMonitor optional progress
     * @return result of operation
     */
    public String remoteRepositoryFetch(final RemoteRepoParameters parameters,
                                        final String remoteBranch,
                                        final ProgressMonitor progressMonitor) throws Exception {

        try (Git git = new Git(repository)) {

            final FetchCommand cmd = git.fetch();
            cmd
                    .setCheckFetchedObjects(true)
                    .setRemoveDeletedRefs(true)
                    .setProgressMonitor(progressMonitor);

            configureTransportCommand(cmd, parameters);

            if (remoteBranch != null) {
                cmd.setRefSpecs(new RefSpec(remoteBranch));
            }
            addCommandLine(docGen.commandLine(cmd));
            final FetchResult fetchResult = cmd.call();
            String rezMsg = I18n.t("message", fetchResult.getMessages());
            rezMsg += I18n.t("tracking", fetchResult.getTrackingRefUpdates()
                    .stream()
                    .map(tr -> String.format("%s local %s remote %s", tr.getResult().toString(), tr.getLocalName(), tr.getRemoteName()))
                    .collect(Collectors.joining("\n")));

            rezMsg += I18n.t("advertised", fetchResult.getAdvertisedRefs()
                    .stream()
                    .map(r -> r.getName())
                    .collect(Collectors.joining("\n")));

            return rezMsg;
        }

    }

    public String getMessage(final MergeResult mergeResult) {

        final StringBuilder stringBuilder = new StringBuilder();
        final String indent = "\n    ";

        if (mergeResult.getMergeStatus().isSuccessful()) {

            if (mergeResult.getNewHead() != null) {
                stringBuilder.append(I18n.t("newHead")).append(mergeResult.getNewHead().getName()).append("\n");
            }

            if (mergeResult.getBase() != null) {
                stringBuilder.append(I18n.t("base")).append(mergeResult.getBase().getName()).append("\n");
            }

            String merged = Arrays.stream(mergeResult.getMergedCommits())
                    .map(o -> ObjectId.toString(o))
                    .collect(Collectors.joining(indent)); //TODO message

            stringBuilder.append(I18n.t("merged")).append(indent).append(merged).append("\n");

        } else {

            String mergeConflicts = mergeResult.getConflicts().entrySet().stream()
                    .map(es -> es.getKey())
                    .collect(Collectors.joining(indent));

            stringBuilder.append(I18n.t("conflict")).append(indent).append(mergeConflicts).append("\n");

            if (mergeResult.getFailingPaths() != null) {
                String failures = mergeResult.getFailingPaths().entrySet().stream()
                        .map(es -> es.getKey())
                        .collect(Collectors.joining(indent));
                stringBuilder.append(I18n.t("gitRepoService.failed")).append(indent).append(failures).append("\n");
            }


        }
        return stringBuilder.toString();
    }


    /**
     * Uploads all LFS objects referenced by the current HEAD directly via the
     * Git LFS Batch API, using explicit {@code Authorization} headers.
     * This bypasses {@link LfsPrePushHook} which does not forward credentials
     * in JGit 6.x.
     */
    private void uploadLfsObjectsDirect(RemoteRepoParameters params,
                                        RefSpec refSpec) throws IOException {
        // Collect LFS pointers present in the commit being pushed
        Lfs lfs = new Lfs(repository);
        List<LfsPointer> toUpload = new ArrayList<>();

        Collection<RemoteRefUpdate> refs = buildPushRefs(refSpec);
        try (RevWalk walk = new RevWalk(repository)) {
            for (RemoteRefUpdate rru : refs) {
                ObjectId newId = repository.resolve(rru.getSrcRef());
                if (newId == null) continue;
                RevCommit commit = walk.parseCommit(newId);
                try (TreeWalk treeWalk = new TreeWalk(repository)) {
                    LfsPointerFilter filter = new LfsPointerFilter();
                    treeWalk.addTree(commit.getTree());
                    treeWalk.setRecursive(true);
                    treeWalk.setFilter(filter);
                    while (treeWalk.next()) {
                        LfsPointer ptr = filter.getPointer();
                        if (ptr != null && Files.exists(lfs.getMediaFile(ptr.getOid()))) {
                            toUpload.add(ptr);
                        }
                    }
                }
            }
        } catch (Exception e) {
            throw new IOException(I18n.t("failedCollectLfsObjectsUpload"), e);
        }

        if (toUpload.isEmpty()) return;

        // LFS batch endpoint
        String httpsUrl = sshRemoteToHttps(params != null ? params.getUrl() : getOriginUrl());
        if (httpsUrl == null && params != null) {
            httpsUrl = params.getUrl();
        }
        if (httpsUrl == null || httpsUrl.isBlank()
                || httpsUrl.startsWith("file:") || httpsUrl.startsWith("/")) {
            throw new LfsException(LfsException.Kind.NO_REMOTE,
                    I18n.t("cannotUploadLfsFilesNo"));
        }
        String lfsBase = httpsUrl.endsWith("/info/lfs") ? httpsUrl : httpsUrl + "/info/lfs";
        String batchUrl = lfsBase + "/objects/batch";

        // Build Basic auth header directly — the only reliable mechanism for
        // plain HttpURLConnection without JGit's credential-provider plumbing.
        String authHeader = buildLfsAuthHeader(params);

        // ── 1. POST batch-upload request ──────────────────────────────────────
        StringBuilder sb = new StringBuilder(
                "{\"operation\":\"upload\",\"transfers\":[\"basic\"],\"objects\":[");
        for (int i = 0; i < toUpload.size(); i++) {
            LfsPointer p = toUpload.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"oid\":\"").append(p.getOid().getName())
              .append("\",\"size\":").append(p.getSize()).append('}');
        }
        sb.append("]}");
        byte[] batchBody = sb.toString().getBytes(StandardCharsets.UTF_8);

        HttpURLConnection batchConn = openLfsHttp(batchUrl, "POST", authHeader);
        batchConn.setRequestProperty("Content-Type",  "application/vnd.git-lfs+json");
        batchConn.setRequestProperty("Accept",        "application/vnd.git-lfs+json");
        batchConn.setFixedLengthStreamingMode(batchBody.length);
        batchConn.setDoOutput(true);
        try (OutputStream out = batchConn.getOutputStream()) { out.write(batchBody); }

        int batchStatus = batchConn.getResponseCode();
        if (batchStatus != 200) {
            String err = readHttpError(batchConn);
            throw new IOException(I18n.t("lfsBatchUploadRequestFailed", batchStatus, err));
        }

        // ── 2. Upload each object that the server doesn't have yet ─────────────
        Map<String, LfsPointer> byOid = new HashMap<>();
        for (LfsPointer p : toUpload) byOid.put(p.getOid().getName(), p);

        ObjectMapper mapper = new ObjectMapper();
        JsonNode response = mapper.readTree(batchConn.getInputStream());

        for (JsonNode obj : response.path("objects")) {
            String oid = obj.path("oid").asText();
            JsonNode actions = obj.path("actions");
            if (actions.isMissingNode()) continue;  // already on server

            LfsPointer pointer = byOid.get(oid);
            if (pointer == null) continue;
            Path objPath = lfs.getMediaFile(pointer.getOid());

            JsonNode uploadAction = actions.path("upload");
            if (!uploadAction.isMissingNode()) {
                String uploadHref = uploadAction.path("href").asText();
                HttpURLConnection uploadConn = openLfsHttp(uploadHref, "PUT", null);
                uploadConn.setFixedLengthStreamingMode(pointer.getSize());
                uploadConn.setRequestProperty("Content-Type", "application/octet-stream");
                applyActionHeaders(uploadConn, uploadAction.path("header"));
                uploadConn.setDoOutput(true);
                try (InputStream in  = Files.newInputStream(objPath);
                     OutputStream out = uploadConn.getOutputStream()) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                }
                int uploadStatus = uploadConn.getResponseCode();
                if (uploadStatus >= 400) {
                    throw new IOException(I18n.t("lfsUploadFailedFor", oid, uploadStatus));
                }
                log.log(Level.INFO, "Uploaded LFS object " + oid
                        + " (" + pointer.getSize() + " bytes)");
            }

            // Optional verify step (GitHub LFS requires it for some objects)
            JsonNode verifyAction = actions.path("verify");
            if (!verifyAction.isMissingNode()) {
                String verifyHref   = verifyAction.path("href").asText();
                byte[] verifyBody   = ("{\"oid\":\"" + oid + "\",\"size\":"
                        + pointer.getSize() + "}").getBytes(StandardCharsets.UTF_8);
                HttpURLConnection verifyConn = openLfsHttp(verifyHref, "POST", authHeader);
                verifyConn.setRequestProperty("Content-Type", "application/vnd.git-lfs+json");
                applyActionHeaders(verifyConn, verifyAction.path("header"));
                verifyConn.setFixedLengthStreamingMode(verifyBody.length);
                verifyConn.setDoOutput(true);
                try (OutputStream out = verifyConn.getOutputStream()) { out.write(verifyBody); }
                int verifyStatus = verifyConn.getResponseCode();
                if (verifyStatus >= 400) {
                    log.log(Level.WARNING, "LFS verify failed for " + oid + ": " + verifyStatus);
                }
            }
        }
    }

    private String buildLfsAuthHeader(RemoteRepoParameters params) {
        String creds = null;
        if (StringUtils.isNotBlank(params.getAccessToken())) {
            creds = "oauth2:" + params.getAccessToken();
        } else if (StringUtils.isNotBlank(params.getUserName())) {
            creds = params.getUserName() + ":" + params.getUserPwd();
        }
        if (creds == null) return null;
        return "Basic " + Base64.getEncoder()
                .encodeToString(creds.getBytes(StandardCharsets.UTF_8));
    }

    private static HttpURLConnection openLfsHttp(String url, String method,
                                                  String authHeader) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(30_000);
        conn.setReadTimeout(300_000);
        if (authHeader != null) conn.setRequestProperty("Authorization", authHeader);
        return conn;
    }

    private static void applyActionHeaders(HttpURLConnection conn, JsonNode headerNode) {
        if (headerNode == null || headerNode.isMissingNode()) return;
        Iterator<Map.Entry<String, JsonNode>> it = headerNode.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> h = it.next();
            conn.setRequestProperty(h.getKey(), h.getValue().asText());
        }
    }

    private static String readHttpError(HttpURLConnection conn) {
        try (InputStream err = conn.getErrorStream()) {
            if (err == null) return "";
            return new String(err.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * Builds the list of {@link RemoteRefUpdate} entries that describe what is
     * about to be pushed.  This is used to tell {@link LfsPrePushHook} which
     * commits to scan for LFS objects so it can upload them before the git push.
     */
    private Collection<RemoteRefUpdate> buildPushRefs(RefSpec refSpec) {
        try {
            String branch = getEffectiveBranch();
            String localRef = (refSpec != null && refSpec.getSource() != null)
                    ? refSpec.getSource()
                    : Constants.R_HEADS + branch;
            String remoteName = (refSpec != null && refSpec.getDestination() != null)
                    ? refSpec.getDestination()
                    : Constants.R_HEADS + branch;

            ObjectId newId = repository.resolve(localRef);
            if (newId == null) return Collections.emptyList();

            // Remote tracking ref holds the last-known remote commit — used as the
            // "old" boundary so the hook only scans commits not yet on the server.
            String trackingRef = Constants.R_REMOTES + "origin/" + branch;
            ObjectId oldId = repository.resolve(trackingRef); // null for brand-new branch

            return Collections.singletonList(
                    new RemoteRefUpdate(repository, localRef, remoteName, false, trackingRef, oldId)
            );
        } catch (Exception e) {
            log.log(Level.WARNING, "Could not build push refs for LFS pre-push hook", e);
            return Collections.emptyList();
        }
    }

    private void configureTransportCommand(
            final TransportCommand cmd, RemoteRepoParameters params) throws ConfigInvalidException, IOException {

        if (StringUtils.isNotBlank(params.getAccessToken())) {
            // GitHub / GitLab / Bitbucket: personal access token used as Bearer credential.
            // "oauth2" is accepted as a dummy username by all three hosts when the
            // real secret is carried in the password field.
            cmd.setCredentialsProvider(
                    new UsernamePasswordCredentialsProvider("oauth2", params.getAccessToken())
            );
        } else if (StringUtils.isNotBlank(params.getUserName())) {
            cmd.setCredentialsProvider(
                    new UsernamePasswordCredentialsProvider(params.getUserName(), params.getUserPwd())
            );
        }

        final String reporitoryUrl = params.getUrl();
        if (StringUtils.isNotBlank(reporitoryUrl)) {
            if (reporitoryUrl.toLowerCase(Locale.ROOT).startsWith(Const.Config.SSH)
                    || reporitoryUrl.toLowerCase(Locale.ROOT).startsWith(Const.Config.GIT)) {
                File sshDir = new File(FS.DETECTED.userHome(), File.separator + SshConstants.SSH_DIR);

                SshdSessionFactory sshSessionFactory = new SshdSessionFactoryBuilder()
                        .setPreferredAuthentications("publickey")
                        .setHomeDirectory(FS.DETECTED.userHome()).setSshDirectory(sshDir)
                        .setKeyPasswordProvider(cp -> new IdentityPasswordProvider(cp) {
                            @Override
                            protected char[] getPassword(URIish uri, String message) {
                                return "".toCharArray();//passphrase.toCharArray();
                            }
                        }).build(null);

                cmd.setTransportConfigCallback(
                        transport -> ((SshTransport) transport).setSshSessionFactory(sshSessionFactory));

            }
        }

    }

    private CheckoutCommand.Stage adaptStage(Stage stage) {
        if (stage == Stage.OURS) {
            return CheckoutCommand.Stage.OURS;
        } else if (stage == Stage.THEIRS) {
            return CheckoutCommand.Stage.THEIRS;
        }
        return CheckoutCommand.Stage.BASE;
    }


    public ScmRevisionInformation adapt(final RevCommit revCommit) {
        return adapt(revCommit, null);
    }

    /**
     * A view of {@code commit} with its raw body loaded: {@code commit} itself when the body is
     * still attached, otherwise a freshly read copy of the same commit.
     *
     * <p>Commits produced by {@link #getCommitsByTree} have had their body released (see
     * {@link ScmPlotWalk}), so whoever needs the full message or the author/committer idents has
     * to read that one commit again. The copy is short-lived on purpose -- it must not be stored
     * anywhere, or the bodies are back in the heap.
     */
    private RevCommit bodyOf(final RevCommit commit) {
        if (commit == null || commit.getRawBuffer() != null) {
            return commit;
        }
        try (RevWalk revWalk = new RevWalk(repository)) {
            return revWalk.parseCommit(commit.getId());
        } catch (IOException e) {
            log.log(Level.WARNING, "Cannot read body of commit " + commit.getName(), e);
            return commit;
        }
    }

    /**
     * Re-attaches the raw body of {@code commit} so it can be painted.
     *
     * <p>JGit's own {@code AbstractPlotRenderer.paintCommit} ends by calling
     * {@code RevCommit.getShortMessage()}, and that method is {@code final}, so a commit from
     * {@link ScmPlotWalk} cannot serve it from the summary it kept -- the body has to be there.
     * Only the last {@value #PAINTING_BODY_LIMIT} commits painted keep theirs: far more than any
     * viewport needs, and bounded, so scrolling a long history does not put the whole history's
     * bodies back into the heap.
     */
    public void ensureBodyForPainting(final RevCommit commit) {
        if (commit == null || commit.getRawBuffer() != null || repository == null) {
            return;
        }
        synchronized (paintingBodies) {
            try {
                if (paintingWalk == null) {
                    paintingWalk = new RevWalk(repository);
                }
                paintingWalk.parseBody(commit);
            } catch (IOException | RuntimeException e) {
                log.log(Level.FINE, "Cannot read body of commit " + commit.getName(), e);
                return;
            }
            paintingBodies.addLast(commit);
            while (paintingBodies.size() > PAINTING_BODY_LIMIT) {
                paintingBodies.pollFirst().disposeBody();
            }
        }
    }

    /**
     * The full commit message of {@code commit}, read again from the object database when the
     * commit came from {@link #getCommitsByTree} and no longer carries its body.
     */
    public String getFullMessage(final RevCommit commit) {
        RevCommit withBody = bodyOf(commit);
        if (withBody == null || withBody.getRawBuffer() == null) {
            return null;
        }
        return withBody.getFullMessage();
    }

    /**
     * Adapt given rev commit to <code>ScmRevisionInformation</code>
     *
     * @param revCommit given <code>RevCommit</code>
     * @param fileName  optional file filter
     * @return instance of {@link ScmRevisionInformation}
     */
    public ScmRevisionInformation adapt(final RevCommit revCommit, final String fileName) {
        if (revCommit == null) {
            log.log(Level.WARNING, "Null RevCommit provided to adapt method");
            return null;
        }

        final ScmRevisionInformation info = new ScmRevisionInformation();
        info.setRevisionFullName(revCommit.getName());
        info.setDate(GitemberUtil.intToDate(revCommit.getCommitTime()));

        final RevCommit withBody = bodyOf(revCommit);
        if (withBody.getRawBuffer() != null) {
            info.setShortMessage(withBody.getShortMessage());
            info.setFullMessage(withBody.getFullMessage());
            PersonIdent authorIdent = withBody.getAuthorIdent();
            if (authorIdent != null) {
                info.setAuthorName(authorIdent.getName());
                info.setAuthorEmail(authorIdent.getEmailAddress());
            }
            byte[] signature = withBody.getRawGpgSignature();
            info.setRawGpgSignature(signature == null ? null : signature.clone());
            info.setSignatureStatus(signature == null ? SignatureStatus.UNSIGNED : SignatureStatus.SIGNED);
        } else {
            // Body unreadable (missing object) -- fall back to what the walk captured.
            info.setShortMessage(ScmPlotCommit.shortMessageOf(revCommit));
            info.setAuthorName(ScmPlotCommit.authorNameOf(revCommit));
            info.setSignatureStatus(ScmPlotCommit.signedOf(revCommit)
                    ? SignatureStatus.SIGNED : SignatureStatus.UNSIGNED);
        }

        info.setParents(
                Arrays.stream(revCommit.getParents()).map(AnyObjectId::getName).collect(Collectors.toList())
        );
        if (revCommit instanceof PlotCommit) {
            ArrayList<String> refs = new ArrayList<>();
            for (int i = 0; i < ((PlotCommit) revCommit).getRefCount(); i++) {
                Ref ref = ((PlotCommit) revCommit).getRef(i);
                if (ref != null && ref.getName() != null) {
                    refs.add(ref.getName());
                }
            }
            info.setRef(refs);

        }
        info.setAffectedItems(getScmItems(revCommit, fileName));
        info.setNote(getCommitNote(revCommit.getName()));
        return info;

        /*if (revCommit == null) {
            log.log(Level.WARNING, "Null RevCommit provided to adapt method");
            return null;
        }

        return revCache().computeIfAbsent(revCommit.getId().toString(), s -> {
            final ScmRevisionInformation info = new ScmRevisionInformation();
            info.setShortMessage(revCommit.getShortMessage());
            info.setFullMessage(revCommit.getFullMessage());
            info.setRevisionFullName(revCommit.getName());
            info.setDate(GitemberUtil.intToDate(revCommit.getCommitTime()));

            PersonIdent authorIdent = revCommit.getAuthorIdent();
            if (authorIdent != null) {
                info.setAuthorName(authorIdent.getName());
                info.setAuthorEmail(authorIdent.getEmailAddress());
            }

            info.setParents(
                    Arrays.stream(revCommit.getParents()).map(AnyObjectId::getName).collect(Collectors.toList())
            );
            if (revCommit instanceof PlotCommit) {
                ArrayList<String> refs = new ArrayList<>();
                for (int i = 0; i < ((PlotCommit) revCommit).getRefCount(); i++) {
                    Ref ref = ((PlotCommit) revCommit).getRef(i);
                    if (ref != null && ref.getName() != null) {
                        refs.add(ref.getName());
                    }
                }
                info.setRef(refs);

            }
            info.setAffectedItems(getScmItems(revCommit, fileName));
            return info;
        });

         */
    }

    public RevCommit getRevCommitBySha(String sha) {
        try (RevWalk revWalk = new RevWalk(repository)) {
            return revWalk.parseCommit(ObjectId.fromString(sha));
        } catch (IOException e) {
            log.log(Level.SEVERE, "Cannot get rev commit by sha", e);
        }
        return null;
    }

    /**
     * Get list of changed files in given revision.
     *
     * @param revCommit rev commit instance
     * @param filePath  optional value to filter list of changed files
     * @return list of files in given revision
     * @throws IOException
     */
    public ArrayList<ScmItem> getScmItems(RevCommit revCommit, String filePath) {

        try (RevWalk rw = new RevWalk(repository)) {
            ArrayList<ScmItem> rez = new ArrayList<>();
            if (revCommit != null) {
                try (DiffFormatter df = getDiffFormatter(filePath)) {
                    final List<DiffEntry> diffs;
                    diffs = df.scan(
                            revCommit.getParentCount() > 0 ? rw.parseCommit(revCommit.getParent(0).getId()).getTree() : null,
                            revCommit.getTree());
                    diffs.stream()
                            .map(this::adaptDiffEntry)
                            .collect(Collectors.toCollection(() -> rez));
                    rez.forEach(scmItem -> scmItem.setRevCommit(revCommit));
                } catch (IOException e) {
                    log.log(Level.SEVERE, "Cannot collect items from rev commit", e);
                }
            }
            return rez;
        }
    }

    public List<ScmStat> blame(final PlotCommitList<PlotLane> lastCommitPerMonth, final ProgressMonitor progressMonitor) throws Exception {
        final List<ScmStat> scmStats = new ArrayList<>(lastCommitPerMonth.size());
        for (PlotCommit pc : lastCommitPerMonth) {
            checkoutRevCommit(pc, progressMonitor);
            final Set<String> files = getAllFiles();
            final Date date = GitemberUtil.intToDate(pc.getCommitTime());
            final String taskName = new SimpleDateFormat("yyyy MMM  ").format(date);
            final ScmStat stat = blame(files, taskName, progressMonitor);
            stat.setDate(date);
            scmStats.add(stat);
        }
        return scmStats;
    }

    /**
     * Returns one representative PlotCommit per calendar month, in chronological order.
     * Commits arrive newest-first from the plot list; putIfAbsent keeps the latest per month.
     *
     * @param maxMonths   maximum number of months to return (most recent N)
     * @param allCommits  full commit list from Context.getPlotCommitList()
     */
    @SuppressWarnings("unchecked")
    public List<PlotCommit<PlotLane>> getLastCommitPerMonth(int maxMonths, List<PlotCommit> allCommits) {
        if (allCommits == null || allCommits.isEmpty()) return Collections.emptyList();
        Map<String, PlotCommit<PlotLane>> map = new LinkedHashMap<>();
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM");
        for (PlotCommit pc : allCommits) {
            map.putIfAbsent(fmt.format(GitemberUtil.intToDate(pc.getCommitTime())), (PlotCommit<PlotLane>) pc);
        }
        List<PlotCommit<PlotLane>> list = new ArrayList<>(map.values());
        Collections.reverse(list); // oldest → newest
        if (list.size() > maxMonths) list = list.subList(list.size() - maxMonths, list.size());
        return list;
    }

    /**
     * Same as {@link #blame(PlotCommitList, ProgressMonitor)} but accepts a plain {@link List}.
     */
    @SuppressWarnings("unchecked")
    public List<ScmStat> blameList(final List<PlotCommit<PlotLane>> commits,
                                   final ProgressMonitor progressMonitor) throws Exception {
        final List<ScmStat> scmStats = new ArrayList<>(commits.size());
        for (PlotCommit<PlotLane> pc : commits) {
            checkoutRevCommit(pc, progressMonitor);
            final Set<String> files = getAllFiles();
            final Date date = GitemberUtil.intToDate(pc.getCommitTime());
            final String taskName = new SimpleDateFormat("yyyy MMM  ").format(date);
            final ScmStat stat = blame(files, taskName, progressMonitor);
            stat.setDate(date);
            scmStats.add(stat);
        }
        return scmStats;
    }

    public ScmStat blame(final Set<String> files, final ProgressMonitor progressMonitor) throws Exception {
        return blame(files, "Blame", progressMonitor);
    }

    public BlameResult blame(ScmItem scmItem) throws Exception {
        final BlameCommand blamer = new BlameCommand(repository);
        if (scmItem.getRevCommit() != null) {
            blamer.setStartCommit(scmItem.getRevCommit());
        }
        blamer.setFilePath(scmItem.getShortName());
        return blamer.call();
    }

    /**
     * Returns blame annotations — one formatted string per file line.
     * Format: {@code "sha7    author-name       yyyy-MM-dd"}.
     * Returns an empty list on error.
     */
    public List<String> getBlameAnnotations(String commitSha, String filePath) {
        try {
            BlameCommand blamer = new BlameCommand(repository);
            if (commitSha != null && !commitSha.isBlank()) {
                ObjectId id = repository.resolve(commitSha);
                if (id != null) blamer.setStartCommit(id);
            }
            blamer.setFilePath(filePath);
            BlameResult result = blamer.call();
            if (result == null || result.getResultContents() == null) return List.of();
            int count = result.getResultContents().size();
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd");
            List<String> lines = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                RevCommit c      = result.getSourceCommit(i);
                PersonIdent auth = result.getSourceAuthor(i);
                String sha  = c    != null ? c.getName().substring(0, 7) : "       ";
                String name = auth != null ? auth.getName() : "";
                if (name.length() > 16) name = name.substring(0, 16);
                String date = auth != null ? sdf.format(auth.getWhen()) : "          ";
                lines.add(String.format("%-7s %-16s %s", sha, name, date));
            }
            return lines;
        } catch (Exception e) {
            log.log(Level.WARNING, "Blame failed for " + filePath, e);
            return List.of();
        }
    }

    ScmStat blame(final Set<String> files, final String taskName, final ProgressMonitor progressMonitor) throws Exception {

        final Ref head = repository.exactRef(Constants.HEAD);
        final ObjectId headId = head.getObjectId();
        final ConcurrentHashMap<String, Map> rez = new ConcurrentHashMap<>();
        final Map<String, Integer> totalLines = new TreeMap<>();
        final Map<String, Integer> commitsMap = new HashMap<>();

        int threads = Math.max(1, Math.min(files.size(), Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger done = new AtomicInteger(0);

        progressMonitor.beginTask(taskName, files.size());

        try {
            List<Future<Void>> futures = files.stream()
                    .map(path -> pool.submit((java.util.concurrent.Callable<Void>) () -> {
                        BlameCommand blamer = new BlameCommand(repository);
                        blamer.setStartCommit(headId);
                        blamer.setFilePath(path);
                        BlameResult blame = blamer.call();
                        rez.put(path, countLines(blame));
                        synchronized (progressMonitor) {
                            progressMonitor.update(1);
                        }
                        done.incrementAndGet();
                        return null;
                    }))
                    .toList();

            pool.shutdown();

            for (Future<Void> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException ex) {
                    Throwable cause = ex.getCause();
                    throw cause instanceof Exception e ? e : new RuntimeException(cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }

        rez.values().forEach(
                m -> m.forEach(
                        (author, c) -> {
                            totalLines.computeIfPresent(
                                    (String) author,
                                    (s, integer) -> integer + (Integer) c
                            );
                            totalLines.computeIfAbsent(
                                    (String) author,
                                    s -> (Integer) c
                            );
                        }
                )
        );

        progressMonitor.endTask();

        progressMonitor.beginTask("Log", 300);

        try (Git git = new Git(repository)) {
            LogCommand command = git.log();
            Iterable<RevCommit> commits = command.call();
            for (RevCommit rc : commits) {
                String author = rc.getAuthorIdent().getName();
                commitsMap.computeIfPresent(
                        author,
                        (a, i) -> i + 1
                );
                commitsMap.computeIfAbsent(
                        author,
                        s -> 1
                );
            }
        }

        progressMonitor.endTask();

        return new ScmStat(totalLines, commitsMap);

    }

    private Map<String, Integer> countLines(BlameResult blame) {
        Map<String, Integer> rez = new HashMap<>();
        if (blame != null && blame.getResultContents() != null) {
            int lines = blame.getResultContents().size();
            for (int i = 0; i < lines; i++) {
                String author = blame.getSourceAuthor(i).getName();
                Integer cnt = rez.getOrDefault(author, 0) + 1;
                rez.put(author, cnt);
            }
        }
        return rez;
    }


    /**
     * Get diff formatter.
     *
     * @param filePath optional filter for diff
     * @return diff formater
     */
    private DiffFormatter getDiffFormatter(String filePath) {
        final DiffFormatter df = new DiffFormatter(DisabledOutputStream.INSTANCE);
        df.setRepository(repository);
        df.setDiffComparator(RawTextComparator.DEFAULT);
        df.setDetectRenames(true);
        if (filePath != null) {
            df.setPathFilter(PathFilter.create(filePath));
        }
        return df;
    }

    private ScmItem adaptDiffEntry(DiffEntry diff) {
        final ScmItemAttribute attr = new ScmItemAttribute().withStatus(adaptDiffStatus(diff.getChangeType()));
        String name = diff.getOldPath();
        if (diff.getChangeType() == DiffEntry.ChangeType.RENAME) {
            name = diff.getNewPath();
            attr.withOldName(diff.getOldPath());
        } else if (diff.getChangeType() == DiffEntry.ChangeType.ADD) {
            name = diff.getNewPath();
        }
        return new ScmItem(name, attr);
    }

    private String adaptDiffStatus(DiffEntry.ChangeType diffChangeType) {
        if (diffChangeType == DiffEntry.ChangeType.ADD) {
            return ScmItem.Status.ADDED;
        } else if (diffChangeType == DiffEntry.ChangeType.MODIFY) {
            return ScmItem.Status.MODIFIED;
        } else if (diffChangeType == DiffEntry.ChangeType.DELETE) {
            return ScmItem.Status.REMOVED;
        } else if (diffChangeType == DiffEntry.ChangeType.RENAME) {
            return ScmItem.Status.RENAMED;
        }
        return ScmItem.Status.MODIFIED;
    }

    private static synchronized void deleteOnExit(File file) {
        tempFiles.add(file);
    }

    private static synchronized void cleanUpTempFiles() {
        tempFiles.forEach(f -> {
            if (f.exists()) f.delete();
        });
        tempFiles.clear();
    }

    //TODO multiple templates
    private static String gitIgnoreContent = "HELP.md\n" +
            "target/\n" +
            "!.mvn/wrapper/maven-wrapper.jar\n" +
            "!**/src/main/**/target/\n" +
            "!**/src/test/**/target/\n" +
            "\n" +
            "### STS ###\n" +
            ".apt_generated\n" +
            ".classpath\n" +
            ".factorypath\n" +
            ".project\n" +
            ".settings\n" +
            ".springBeans\n" +
            ".sts4-cache\n" +
            "\n" +
            "### IntelliJ IDEA ###\n" +
            ".idea\n" +
            "*.iws\n" +
            "*.iml\n" +
            "*.ipr\n" +
            "\n" +
            "### NetBeans ###\n" +
            "/nbproject/private/\n" +
            "/nbbuild/\n" +
            "/dist/\n" +
            "/nbdist/\n" +
            "/.nb-gradle/\n" +
            "build/\n" +
            "!**/src/main/**/build/\n" +
            "!**/src/test/**/build/\n" +
            "\n" +
            "### VS Code ###\n" +
            ".vscode/\n\n";

    private static String gitAttributesContent = "*.psd filter=lfs diff=lfs merge=lfs -text\n" +
            "*.bmp filter=lfs diff=lfs merge=lfs -text\n";

    // ── Submodule support ──────────────────────────────────────────────────────

    /**
     * Lists all submodules declared in .gitmodules, together with their current status.
     */
    public List<Submodule> getSubmodules() throws Exception {
        List<Submodule> result = new ArrayList<>();
        try (SubmoduleWalk walk = SubmoduleWalk.forIndex(repository)) {
            while (walk.next()) {
                String name     = walk.getModuleName();
                String path     = walk.getPath();
                String url      = walk.getRemoteUrl();
                String indexSha = walk.getObjectId() != null
                        ? walk.getObjectId().abbreviate(8).name() : "";

                Submodule.Status status;
                String headSha = "";
                boolean dirty = false;

                Repository subRepo = walk.getRepository();
                if (subRepo == null) {
                    status = Submodule.Status.UNINITIALIZED;
                } else {
                    try {
                        ObjectId head = subRepo.resolve(Constants.HEAD);
                        if (head == null) {
                            status = Submodule.Status.MISSING;
                        } else {
                            headSha = head.abbreviate(8).name();
                            // Like `git status` in the superproject: a submodule is not clean
                            // just because its HEAD matches the gitlink -- its own working tree
                            // may hold modified or untracked files.
                            dirty = isWorkTreeDirty(subRepo);
                            if (!head.equals(walk.getObjectId())) {
                                status = Submodule.Status.MODIFIED;
                            } else {
                                status = dirty ? Submodule.Status.DIRTY : Submodule.Status.UP_TO_DATE;
                            }
                        }
                    } finally {
                        subRepo.close();
                    }
                }

                result.add(new Submodule(
                        name != null ? name : path,
                        path,
                        url != null ? url : "",
                        status, headSha, indexSha, dirty));
            }
        }
        result.sort(Comparator.comparing(Submodule::getPath));
        return result;
    }

    /** True when {@code repo}'s working tree or index differs from its HEAD, or has untracked files. */
    private static boolean isWorkTreeDirty(Repository repo) {
        boolean dirty = false;
        if (!repo.isBare()) {
            try {
                dirty = !Git.wrap(repo).status().call().isClean();
            } catch (Exception e) {
                log.log(Level.WARNING, "Cannot read working tree status of " + repo.getWorkTree(), e);
            }
        }
        return dirty;
    }

    /**
     * Native {@code git submodule status} map keyed by submodule path.
     */
    public Map<String, SubmoduleStatus> getSubmoduleStatus() throws Exception {
        try (Git git = new Git(repository)) {
            SubmoduleStatusCommand command = git.submoduleStatus();
            return command.call();
        }
    }

    /**
     * Registers submodule URLs from {@code .gitmodules} into {@code .git/config}
     * ({@code git submodule init}).
     */
    public Collection<String> initSubmodules() throws Exception {
        try (Git git = new Git(repository)) {
            SubmoduleInitCommand command = git.submoduleInit();
            return command.call();
        }
    }

    /**
     * Initializes a single submodule path ({@code git submodule init -- <path>}).
     */
    public Collection<String> initSubmodule(String path) throws Exception {
        try (Git git = new Git(repository)) {
            SubmoduleInitCommand command = git.submoduleInit();
            command.addPath(path);
            addCommandLine(docGen.commandLine(command));
            return command.call();
        }
    }

    /**
     * Runs {@code git submodule init} followed by {@code git submodule update} for all submodules.
     */
    public void updateSubmodules(ProgressMonitor progressMonitor) throws Exception {
        updateSubmodules(progressMonitor, false);
    }

    /**
     * Initializes and updates all submodules. When {@code recursive} is true, each
     * checked-out submodule is updated the same way (nested {@code .gitmodules}).
     */
    public void updateSubmodules(ProgressMonitor progressMonitor, boolean recursive) throws Exception {
        try (Git git = new Git(repository)) {
            SubmoduleInitCommand command = git.submoduleInit();
            addCommandLine(docGen.commandLine(command));
            command.call();
            SubmoduleUpdateCommand submoduleUpdateCommand = git.submoduleUpdate();
            submoduleUpdateCommand
                    .setProgressMonitor(progressMonitor);
            addCommandLine(docGen.commandLine(submoduleUpdateCommand));
            submoduleUpdateCommand.call();
        }
        if (recursive) {
            updateNestedSubmodules(progressMonitor);
        }
    }

    /**
     * Initializes and updates one submodule path ({@code git submodule update --init -- <path>}).
     */
    public void updateSubmodule(String path, ProgressMonitor progressMonitor) throws Exception {
        try (Git git = new Git(repository)) {
            SubmoduleInitCommand command = git.submoduleInit();
            command.addPath(path);
            addCommandLine(docGen.commandLine(command));
            command.call();
            SubmoduleUpdateCommand submoduleUpdateCommand = git.submoduleUpdate();
            submoduleUpdateCommand
                    .addPath(path)
                    .setProgressMonitor(progressMonitor);
            addCommandLine(docGen.commandLine(submoduleUpdateCommand));
            submoduleUpdateCommand.call();
        }
    }

    /**
     * Clones {@code uri} into {@code path} and registers it in {@code .gitmodules}
     * and the index ({@code git submodule add <uri> <path>}).
     */
    public void addSubmodule(String uri, String path, ProgressMonitor progressMonitor) throws Exception {
        try (Git git = new Git(repository)) {
            SubmoduleAddCommand command = git.submoduleAdd();

            command
                    .setURI(uri)
                    .setPath(path)
                    .setProgressMonitor(progressMonitor);
            addCommandLine(docGen.commandLine(command));
            Repository subRepo = command.call();
            if (subRepo != null) {
                subRepo.close();
            }
        }
    }

    /**
     * De-registers a submodule, removes it from the index and working tree, and
     * deletes {@code .git/modules/<path>} ({@code git submodule deinit} + {@code git rm}).
     *
     * @param force when true, discard local modifications inside the submodule
     */
    public void removeSubmodule(String path, boolean force) throws Exception {
        try (Git git = new Git(repository)) {
            String moduleName = path;
            try (SubmoduleWalk walk = SubmoduleWalk.forIndex(repository)) {
                while (walk.next()) {
                    if (path.equals(walk.getPath()) && walk.getModuleName() != null) {
                        moduleName = walk.getModuleName();
                    }
                }
            }

            SubmoduleDeinitCommand command = git.submoduleDeinit();
            command
                    .addPath(path)
                    .setForce(force);
            addCommandLine(docGen.commandLine(command));
            command.call();
            RmCommand rmCommand = git.rm();
            rmCommand.addFilepattern(path);
            addCommandLine(docGen.commandLine(rmCommand));
            rmCommand.call();

            File modulesFile = new File(repository.getWorkTree(), Constants.DOT_GIT_MODULES);
            if (modulesFile.isFile()) {
                FileBasedConfig modulesConfig = new FileBasedConfig(modulesFile, repository.getFS());
                modulesConfig.load();
                modulesConfig.unsetSection(ConfigConstants.CONFIG_SUBMODULE_SECTION, moduleName);
                modulesConfig.save();
                Set<String> remaining = modulesConfig.getSubsections(ConfigConstants.CONFIG_SUBMODULE_SECTION);
                if (remaining == null || remaining.isEmpty()) {
                    RmCommand rmModulesCommand = git.rm();
                    rmModulesCommand.addFilepattern(Constants.DOT_GIT_MODULES);
                    addCommandLine(docGen.commandLine(rmModulesCommand));
                    rmModulesCommand.call();
                } else {
                    AddCommand addModulesCommand = git.add();
                    addModulesCommand.addFilepattern(Constants.DOT_GIT_MODULES);
                    addCommandLine(docGen.commandLine(addModulesCommand));
                    addModulesCommand.call();
                }
            }

            File moduleGitDir = new File(
                    new File(repository.getCommonDirectory(), Constants.MODULES), path);
            deletePathRecursively(moduleGitDir.toPath());
        } catch (Exception e) {
            log.log(Level.SEVERE, "Cannot remove submodule " + path, e);
            throw new IOException(I18n.t("cannotRemoveSubmodule", path), e);
        }
    }

    /**
     * Stages the gitlink (and {@code .gitmodules} if present) and commits only those
     * paths — used after a submodule pointer change or {@code submodule add}.
     */
    public RevCommit commitSubmoduleChange(String path, String message,
                                           String name, String email) throws Exception {
        try (Git git = new Git(repository)) {
            AddCommand command = git.add();
            command.addFilepattern(path);
            addCommandLine(docGen.commandLine(command));
            command.call();
            File modulesFile = new File(repository.getWorkTree(), Constants.DOT_GIT_MODULES);
            if (modulesFile.isFile()) {
                AddCommand addCommand = git.add();
                addCommand.addFilepattern(Constants.DOT_GIT_MODULES);
                addCommandLine(docGen.commandLine(addCommand));
                addCommand.call();
            }
            CommitCommand cmd = git.commit();
            cmd
                    .setMessage(message)
                    .setOnly(path);
            if (modulesFile.isFile()) {
                cmd.setOnly(Constants.DOT_GIT_MODULES);
            }
            if (StringUtils.isNotBlank(name) && StringUtils.isNotBlank(email)) {
                cmd.setAuthor(name, email);
                cmd.setCommitter(name, email);
            }
            return cmd.call();
        }
    }

    /**
     * Finds the superproject that contains {@code workTree} as a submodule, like
     * {@code git rev-parse --show-superproject-working-tree}: the nearest enclosing repository
     * whose {@code .gitmodules} registers this folder's path. Returns empty for a top-level repo.
     */
    public static Optional<File> findSuperprojectWorkTree(File workTree) {
        try {
            File self = workTree.getCanonicalFile();
            for (File dir = self.getParentFile(); dir != null; dir = dir.getParentFile()) {
                if (!new File(dir, Constants.DOT_GIT).exists()) {
                    continue;
                }
                // Nearest enclosing repository: either it registers us, or we are not a submodule.
                File modules = new File(dir, Constants.DOT_GIT_MODULES);
                if (!modules.isFile()) {
                    return Optional.empty();
                }
                String rel = dir.toPath().relativize(self.toPath()).toString().replace('\\', '/');
                FileBasedConfig cfg = new FileBasedConfig(modules, FS.DETECTED);
                cfg.load();
                for (String name : cfg.getSubsections(ConfigConstants.CONFIG_SUBMODULE_SECTION)) {
                    if (rel.equals(cfg.getString(ConfigConstants.CONFIG_SUBMODULE_SECTION, name,
                            ConfigConstants.CONFIG_KEY_PATH))) {
                        return Optional.of(dir);
                    }
                }
                return Optional.empty();
            }
        } catch (IOException | ConfigInvalidException e) {
            log.log(Level.FINE, "Cannot detect superproject of " + workTree, e);
        }
        return Optional.empty();
    }

    /**
     * Git-style gitlink diff for one submodule (index SHA vs the submodule HEAD).
     */
    public String getSubmoduleDiff(String path) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (SubmoduleWalk walk = SubmoduleWalk.forIndex(repository)) {
            while (walk.next()) {
                if (path.equals(walk.getPath())) {
                    ObjectId indexId = walk.getObjectId();
                    ObjectId headId = null;
                    boolean dirty = false;
                    Repository subRepo = walk.getRepository();
                    if (subRepo != null) {
                        try {
                            headId = subRepo.resolve(Constants.HEAD);
                            dirty = headId != null && isWorkTreeDirty(subRepo);
                        } finally {
                            subRepo.close();
                        }
                    }
                    if (headId == null) {
                        sb.append(I18n.t("submoduleUninitialized", path)).append('\n');
                    } else if (indexId != null && indexId.equals(headId)) {
                        if (!dirty) {
                            sb.append(I18n.t("submoduleUpToDateAt", path, indexId.getName())).append('\n');
                        }
                    } else {
                        String oldSha = indexId != null ? indexId.getName() : "0000000";
                        String newSha = headId.getName();
                        sb.append("diff --git a/").append(path).append(" b/").append(path).append('\n');
                        sb.append("index ").append(oldSha, 0, Math.min(7, oldSha.length()))
                                .append("..").append(newSha, 0, Math.min(7, newSha.length()))
                                .append(" 160000\n");
                        sb.append("--- a/").append(path).append('\n');
                        sb.append("+++ b/").append(path).append('\n');
                        sb.append("@@ -1 +1 @@\n");
                        sb.append("-Subproject commit ").append(oldSha).append('\n');
                        sb.append("+Subproject commit ").append(newSha).append('\n');
                    }
                    if (dirty) {
                        sb.append(I18n.t("submoduleHasUncommittedChanges", path, headId.getName())).append('\n');
                    }
                }
            }
        }
        if (sb.length() == 0) {
            sb.append(I18n.t("noSubmoduleAt", path)).append('\n');
        }
        return sb.toString();
    }

    /**
     * Runs {@code git submodule sync} — updates recorded remote URLs from .gitmodules.
     */
    public void syncSubmodules() throws Exception {
        try (Git git = new Git(repository)) {
            SubmoduleSyncCommand command = git.submoduleSync();
            command.call();
        }
    }

    private void updateNestedSubmodules(ProgressMonitor progressMonitor) throws Exception {
        try (SubmoduleWalk walk = SubmoduleWalk.forIndex(repository)) {
            while (walk.next()) {
                Repository subRepo = walk.getRepository();
                if (subRepo != null) {
                    try {
                        new GitRepoService(subRepo).updateSubmodules(progressMonitor, true);
                    } finally {
                        subRepo.close();
                    }
                }
            }
        }
    }

    private static void deletePathRecursively(Path dir) throws IOException {
        if (dir != null && Files.exists(dir)) {
            try (var stream = Files.walk(dir)) {
                stream.sorted(Comparator.reverseOrder())
                        .forEach(p -> {
                            try {
                                Files.deleteIfExists(p);
                            } catch (IOException ignored) {
                            }
                        });
            }
        }
    }

    /**
     * Returns {@code true} if the given commit SHA has not yet been pushed to the
     * remote tracking branch of the current local branch.
     * <p>
     * If the current branch has no upstream configured, every commit is considered
     * local (unpushed), so the method returns {@code true}.
     */
    public boolean isCommitUnpushed(String sha) throws Exception {
        String branchName = getEffectiveBranch();
        BranchTrackingStatus trackingStatus = BranchTrackingStatus.of(repository, branchName);
        if (trackingStatus == null) {
            return true; // no upstream — all commits are local
        }
        ObjectId remoteId = repository.resolve(trackingStatus.getRemoteTrackingBranch());
        ObjectId commitId = repository.resolve(sha);
        if (remoteId == null || commitId == null) {
            return false;
        }
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = walk.parseCommit(commitId);
            RevCommit remote = walk.parseCommit(remoteId);
            // unpushed = commit is NOT yet reachable from the remote tracking tip
            return !walk.isMergedInto(commit, remote);
        }
    }

    /**
     * Dry-run check: does the current branch merge cleanly into its upstream/remote-tracking
     * branch? Runs an in-core {@link ResolveMerger} (inCore=true) so the working tree, index,
     * and repository state are left untouched — nothing is written or checked out.
     * <p>
     * Returns {@code true} if the branch has no upstream configured, is already up to date
     * with it, or would merge without conflicts; {@code false} if the merge would conflict.
     */
    public boolean canMergeWithUpstream() throws IOException {
        String branchName = getEffectiveBranch();
        BranchTrackingStatus trackingStatus = BranchTrackingStatus.of(repository, branchName);
        if (trackingStatus == null) {
            return true; // no upstream configured, nothing to check
        }
        ObjectId headId = repository.resolve(Constants.HEAD);
        ObjectId upstreamId = repository.resolve(trackingStatus.getRemoteTrackingBranch());
        if (headId == null || upstreamId == null || headId.equals(upstreamId)) {
            return true;
        }
        try (RevWalk revWalk = new RevWalk(repository)) {
            RevCommit headCommit = revWalk.parseCommit(headId);
            RevCommit upstreamCommit = revWalk.parseCommit(upstreamId);
            ResolveMerger merger = (ResolveMerger) MergeStrategy.RECURSIVE.newMerger(repository, true);
            return merger.merge(headCommit, upstreamCommit);
        }
    }

    // ── Sign part  ──────────────────────────────────────────────────

    private void configureSigner(String signOption,  boolean sign, String pathOrKeyId) throws IOException {
        if (sign && !Settings.SignOption.NONE.getOption().equalsIgnoreCase(signOption)) {


            StoredConfig config = repository.getConfig();

            if (config.getString("gpg", null, "format") == null
                    || config.getString("gpg", null, "signingkey") == null
                    || StringUtils.compare(
                    config.getString("gpg", null, "signingkey"),
                    pathOrKeyId
            ) !=0 ) {
                final String formatValue;
                final String signingkeyValue = pathOrKeyId;
                if (Settings.SignOption.SSH.getOption().equalsIgnoreCase(signOption)) {
                    formatValue = "ssh";
                } else { //if (Settings.SignOption.PGP.getOption().equalsIgnoreCase(signOption)) {
                    formatValue = "openpgp";
                }
                config.setString("gpg", null, "format", formatValue); // Default for Git
                config.setString("user", null, "signingkey", signingkeyValue); // e.g. A7512BA8
                config.save();
            }

            /*if (Settings.SignOption.SSH.getOption().equalsIgnoreCase(signOption)) {
                StoredConfig config = repository.getConfig();
                if (config.getString("gpg", null, "format") == null
                  || config.getString("gpg", null, "signingkey") == null
                  || StringUtils.compare(
                        config.getString("gpg", null, "signingkey"),
                        pathOrKeyId
                  ) !=0 ) {
                    config.setString("gpg", null, "format", "ssh");
                    config.setString("user", null, "signingkey", pathOrKeyId);
                    config.save();
                }
            } else if (Settings.SignOption.PGP.getOption().equalsIgnoreCase(signOption)) {

                StoredConfig config = repository.getConfig();

                if (config.getString("gpg", null, "format") == null
                        || config.getString("gpg", null, "signingkey") == null
                        || StringUtils.compare(
                        config.getString("gpg", null, "signingkey"),
                        pathOrKeyId
                ) !=0 ) {
                    config.setString("gpg", null, "format", "openpgp"); // Default for Git
                    config.setString("user", null, "signingkey", "LONG_PGP_KEY_ID_HERE"); // e.g. A7512BA8
                    config.save();
                }

            }*/

        }

    }

    /**
     * Absolute path of the allowed-signers file selected in Settings
     * ({@code ~/.ssh/allowed_signers} or {@code .git/allowed_signers}).
     */
    public Path resolveAllowedSignersFile() {
        Path path = globalSshPath(Const.ALLOWED_SIGNERS_NAME);
        Settings settings = Context.getSettings();
        if (settings != null && settings.isRepositoryAllowedSigners() && repository != null) {
            path = repository.getCommonDirectory().toPath().resolve(Const.ALLOWED_SIGNERS_NAME);
        }
        return path;
    }

    /** {@code ~/.ssh/revoked_keys}, used together with the global allowed-signers file. */
    public Path resolveRevokedKeysFile() {
        return globalSshPath(Const.REVOKED_KEYS_NAME);
    }

    public static Path globalSshPath(String fileName) {
        return Path.of(System.getProperty("user.home"), ".ssh", fileName);
    }

    /**
     * Verifies the signature on {@code info} with JGit {@link SignatureVerifiers}. Does not run
     * during history load — call from the signature dialog when the user asks.
     */
    public CommitSignatureDetails verifyCommitSignature(ScmRevisionInformation info) {
        CommitSignatureDetails details = new CommitSignatureDetails();
        Settings settings = Context.getSettings();
        if (settings != null) {
            details.setAllowedSignersPath(settings.getAllowedSignersDisplayPath());
        } else {
            details.setAllowedSignersPath(Settings.AllowedSignersFile.GLOBAL_SSH.getOption());
        }

        if (info == null || !info.isSigned()) {
            details.setStatus(SignatureStatus.UNSIGNED);
        } else {
            fillFormatFromRawSignature(info.getRawGpgSignature(), details);
            boolean verifyEnabled = settings != null && settings.isVerifyCommitSignatures();
            if (!verifyEnabled) {
                details.setStatus(SignatureStatus.SIGNED);
                details.setMessage(I18n.t("signatureVerificationDisabledSettings"));
            } else if (repository == null || info.getRevisionFullName() == null) {
                details.setStatus(SignatureStatus.UNKNOWN);
                details.setMessage(I18n.t("noRepositoryIsOpen"));
            } else {
                verifyLoadedCommit(info, details);
            }
        }
        if (info != null) {
            info.setSignatureStatus(details.getStatus());
        }
        return details;
    }

    private void fillFormatFromRawSignature(byte[] rawSignature, CommitSignatureDetails details) {
        if (rawSignature != null) {
            GpgConfig.GpgFormat format = SignatureVerifiers.getFormat(rawSignature);
            details.setFormat(formatLabel(format));
        }
    }

    private void verifyLoadedCommit(ScmRevisionInformation info, CommitSignatureDetails details) {
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = walk.parseCommit(ObjectId.fromString(info.getRevisionFullName()));
            byte[] rawSignature = commit.getRawGpgSignature();
            if (rawSignature != null) {
                info.setRawGpgSignature(rawSignature.clone());
                fillFormatFromRawSignature(rawSignature, details);
            }
            Config overlay = new Config(repository.getConfig());
            Path allowedSigners = resolveAllowedSignersFile();
            overlay.setString("gpg", "ssh", "allowedSignersFile",
                    allowedSigners.toAbsolutePath().toString());
            Path revokedKeys = resolveRevokedKeysFile();
            if (Files.exists(revokedKeys)) {
                overlay.setString("gpg", "ssh", "revocationFile",
                        revokedKeys.toAbsolutePath().toString());
            }
            GpgConfig gpgConfig = new GpgConfig(overlay);
            SignatureVerifier.SignatureVerification result =
                    SignatureVerifiers.verify(repository, gpgConfig, commit);
            applyVerificationResult(result, details);
        } catch (Exception ex) {
            log.log(Level.FINE, "Commit signature verification failed for "
                    + info.getRevisionFullName(), ex);
            if (details.getFormat() != null && !"Unknown".equals(details.getFormat())) {
                details.setStatus(SignatureStatus.INVALID);
            } else {
                details.setStatus(SignatureStatus.UNKNOWN);
            }
            details.setMessage(ex.getMessage());
        }
    }

    private void applyVerificationResult(SignatureVerifier.SignatureVerification result,
                                         CommitSignatureDetails details) {
        if (result == null) {
            details.setStatus(SignatureStatus.UNKNOWN);
            details.setMessage(I18n.t("noVerifierAvailableSignatureFormat"));
        } else {
            if (details.getFormat() == null || details.getFormat().isBlank()) {
                details.setFormat(result.verifierName());
            }
            String signer = result.signer();
            if (signer == null || signer.isBlank()) {
                signer = result.keyUser();
            }
            details.setSigner(signer);
            details.setKeyFingerprint(result.keyFingerprint());
            details.setTrust(trustLabel(result.trustLevel()));
            details.setMessage(result.message());
            if (result.verified()) {
                details.setStatus(SignatureStatus.VERIFIED);
            } else {
                details.setStatus(SignatureStatus.INVALID);
            }
        }
    }

    private static String formatLabel(GpgConfig.GpgFormat format) {
        String label = "Unknown";
        if (format == GpgConfig.GpgFormat.SSH) {
            label = "SSH";
        } else if (format == GpgConfig.GpgFormat.OPENPGP) {
            label = "GPG";
        } else if (format == GpgConfig.GpgFormat.X509) {
            label = "X.509";
        }
        return label;
    }

    private static String trustLabel(SignatureVerifier.TrustLevel trustLevel) {
        String label = I18n.t("unknown");
        if (trustLevel == SignatureVerifier.TrustLevel.NEVER) {
            label = I18n.t("neverTrust");
        } else if (trustLevel == SignatureVerifier.TrustLevel.MARGINAL) {
            label = I18n.t("marginallyTrusted");
        } else if (trustLevel == SignatureVerifier.TrustLevel.FULL) {
            label = I18n.t("fullyTrusted");
        } else if (trustLevel == SignatureVerifier.TrustLevel.ULTIMATE) {
            label = I18n.t("ultimatelyTrusted");
        }
        return label;
    }

    // ── Utility part  ──────────────────────────────────────────────────

    public boolean hasStaged() {
        List<ScmItem> items = getStatuses(null);
        return items.stream().anyMatch(ScmItem::isStaged);
    }

    public boolean hasUntaged() {
        List<ScmItem> items = getStatuses(null);
        return items.stream().anyMatch(i -> !i.isStaged());
    }

    public void stageItem(ScmItem item) throws Exception {
        String status = item.getAttribute().getStatus();
        String fileName = item.getShortName();

        if (ScmItem.Status.RENAMED.equals(status)) {
            String oldName = item.getAttribute().getOldName();
            if (oldName != null) {
                renameFile(oldName, fileName);
            }
        } else if (ScmItem.Status.MISSED.equals(status)) {
            removeFile(fileName);
        } else {
            // MODIFIED, UNTRACKED, UNTRACKED_FOLDER, CONFLICT
            addFileToCommitStage(fileName);
        }
    }

    public void unstageItem(ScmItem item) throws Exception {
        String fileName = item.getShortName();
        removeFileFromCommitStage(fileName);
    }


    // ── Git Worktree support ──────────────────────────────────────────────────

    /**
     * Returns all worktrees for this repository by parsing
     * {@code git worktree list --porcelain} output. The entry whose folder is this
     * repository's work tree is marked {@link com.az.gitember.data.WorktreeInfo#isCurrent()}.
     */
    public List<com.az.gitember.data.WorktreeInfo> listWorktrees() throws Exception {
        List<String> lines = runGit("worktree", "list", "--porcelain");
        List<com.az.gitember.data.WorktreeInfo> result = new ArrayList<>();
        Path currentWorkTree = repository.isBare() ? null : realPath(repository.getWorkTree().toPath());

        String path = null;
        String head = null;
        String branch = null;
        boolean locked = false;
        boolean prunable = false;
        boolean first = true;   // first entry is always the main worktree

        for (String line : lines) {
            if (line.startsWith("worktree ")) {
                if (path != null) {
                    result.add(new com.az.gitember.data.WorktreeInfo(
                            path, head, branch, result.isEmpty(), locked, prunable,
                            isSameFolder(path, currentWorkTree)));
                }
                path     = line.substring("worktree ".length()).trim();
                head     = null;
                branch   = null;
                locked   = false;
                prunable = false;
            } else if (line.startsWith("HEAD ")) {
                head = line.substring("HEAD ".length()).trim();
            } else if (line.startsWith("branch ")) {
                branch = line.substring("branch ".length()).trim();
            } else if (line.equals("locked") || line.startsWith("locked ")) {
                locked = true;
            } else if (line.equals("prunable") || line.startsWith("prunable ")) {
                prunable = true;
            }
        }
        if (path != null) {
            result.add(new com.az.gitember.data.WorktreeInfo(
                    path, head, branch, result.isEmpty(), locked, prunable,
                    isSameFolder(path, currentWorkTree)));
        }
        return result;
    }

    /** {@code true} when {@code path} names the folder {@code folder} (symlinks resolved). */
    private static boolean isSameFolder(String path, Path folder) {
        return folder != null && path != null && folder.equals(realPath(Path.of(path)));
    }

    /** Real path when the folder exists (resolves e.g. /var -> /private/var), else the normalized absolute path. */
    private static Path realPath(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    /**
     * Adds a new worktree at {@code path}, checking out {@code branchName}.
     * If {@code newBranch} is {@code true} a new branch is created starting at HEAD.
     */
    public void addWorktree(String path, String branchName, boolean newBranch) throws Exception {
        if (newBranch) {
            runGit("worktree", "add", "-b", branchName, path);
        } else {
            runGit("worktree", "add", path, branchName);
        }
    }

    /**
     * Removes the worktree rooted at {@code path}.
     *
     * @param force pass {@code true} to remove even if the worktree has uncommitted changes
     */
    public void removeWorktree(String path, boolean force) throws Exception {
        if (force) {
            runGit("worktree", "remove", "--force", path);
        } else {
            runGit("worktree", "remove", path);
        }
    }

    /** Prunes administrative files of worktrees that no longer exist on disk. */
    public void pruneWorktrees() throws Exception {
        runGit("worktree", "prune");
    }

    /**
     * Runs a git command in the repository's working directory and returns stdout lines.
     * Throws an {@link Exception} whose message is the git stderr if the process exits non-zero.
     */
    private List<String> runGit(String... args) throws Exception {
        File workDir = repository.getWorkTree();
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(Arrays.asList(args));

        Process proc = new ProcessBuilder(cmd)
                .directory(workDir)
                .redirectErrorStream(false)
                .start();

        List<String> out  = new ArrayList<>();
        List<String> err  = new ArrayList<>();

        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) out.add(line);
        }
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) err.add(line);
        }

        int exit = proc.waitFor();
        if (exit != 0) {
            throw new Exception(String.join("\n", err.isEmpty() ? out : err));
        }
        return out;
    }

    public List<String> getCommandLine() {
        return commandLine;
    }

    public void addCommandLine(List<String> commandLine) {
        this.commandLine.addAll(commandLine);
    }


}

