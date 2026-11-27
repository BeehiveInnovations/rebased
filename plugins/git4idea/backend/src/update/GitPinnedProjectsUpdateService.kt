// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.update

import com.intellij.configurationStore.ProjectStorePathManager
import com.intellij.dvcs.DvcsUtil
import com.intellij.dvcs.repo.Repository
import com.intellij.externalProcessAuthHelper.AuthenticationGate
import com.intellij.externalProcessAuthHelper.AuthenticationMode
import com.intellij.externalProcessAuthHelper.RestrictingAuthenticationGate
import com.intellij.icons.AllIcons
import com.intellij.ide.RecentProjectsManager
import com.intellij.ide.RecentProjectsManagerBase
import com.intellij.ide.impl.ProjectUtilCore
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.JDOMUtil
import com.intellij.openapi.util.NlsSafe
import com.intellij.openapi.vcs.VcsNotifier
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.impl.headertoolbar.ProjectStatus
import com.intellij.openapi.wm.impl.headertoolbar.ProjectWidgetPinnedProjectsUpdater
import com.intellij.platform.eel.provider.LocalEelDescriptor
import com.intellij.platform.eel.provider.getEelDescriptor
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.project.ProjectStoreOwner
import com.intellij.util.SystemProperties
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import git4idea.GitNotificationIdsHolder
import git4idea.GitUtil
import git4idea.GitVcs
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitCommandResult
import git4idea.commands.GitLineHandler
import git4idea.config.GitConfigUtil
import git4idea.config.GitVcsSettings
import git4idea.config.UpdateMethod
import git4idea.i18n.GitBundle
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jetbrains.annotations.ApiStatus
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.VisibleForTesting
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name

internal class GitPinnedProjectsUpdater : ProjectWidgetPinnedProjectsUpdater {
  private val service: GitPinnedProjectsUpdateService
    get() = ApplicationManager.getApplication().service<GitPinnedProjectsUpdateService>()

  override val isUpdateRunning: Boolean
    get() = service.isUpdateRunning

  override val runningProgressText: @Nls String?
    get() = service.runningProgressText

  override fun getProjectStatus(projectPath: String): ProjectStatus? = service.getProjectStatus(projectPath)

  override fun updatePinnedProjects(sourceProject: Project?, projectPaths: List<String>) {
    service.updatePinnedProjects(sourceProject, projectPaths)
  }

  override fun refreshStatuses(projectPaths: List<String>) {
    service.refreshStatuses(projectPaths)
  }
}

@Service(Service.Level.APP)
@ApiStatus.Internal
internal class GitPinnedProjectsUpdateService(private val coroutineScope: CoroutineScope) {
  private val running = AtomicBoolean(false)
  private val refreshing = AtomicBoolean(false)
  private val updateEpoch = AtomicLong(0)
  private val progressCounts = AtomicReference<Pair<Int, Int>?>(null)
  private val projectStates = ConcurrentHashMap<String, PinnedProjectState>()

  val isUpdateRunning: Boolean
    get() = running.get()

  val runningProgressText: @Nls String?
    get() {
      val (completed, total) = progressCounts.get() ?: return null
      return GitBundle.message("pinned.projects.update.progress.count", completed, total)
    }

  fun getProjectStatus(projectPath: String): ProjectStatus? {
    return projectStates[normalizeProjectPath(projectPath)]?.toProjectStatus()
  }

  fun updatePinnedProjects(sourceProject: Project?, projectPaths: List<String>) {
    val distinctPaths = projectPaths.map(::normalizeProjectPath).distinct()
    if (distinctPaths.isEmpty()) return
    if (!running.compareAndSet(false, true)) return

    updateEpoch.incrementAndGet()
    progressCounts.set(0 to distinctPaths.size)
    for (path in distinctPaths) {
      projectStates[path] = PinnedProjectState.Queued
    }
    notifyStateChanged()

    coroutineScope.launch(Dispatchers.IO) {
      try {
        val runBatch: suspend () -> Map<String, PinnedProjectState> = {
          runBatchUpdate(sourceProject, distinctPaths)
        }
        val activeProject = sourceProject?.takeUnless { it.isDisposed }
        val results = if (activeProject != null) {
          withBackgroundProgress(activeProject, GitBundle.message("pinned.projects.update.progress.title"), cancellable = true) {
            runBatch()
          }
        }
        else {
          runBatch()
        }
        notifyBatchSummary(sourceProject, distinctPaths, results)
      }
      catch (e: CancellationException) {
        for (path in distinctPaths) {
          val state = projectStates[path]
          if (state is PinnedProjectState.Queued || state is PinnedProjectState.Updating) {
            projectStates.remove(path)
          }
        }
        throw e
      }
      finally {
        progressCounts.set(null)
        running.set(false)
        notifyStateChanged()
      }
    }
  }

  fun refreshStatuses(projectPaths: List<String>) {
    val distinctPaths = projectPaths.map(::normalizeProjectPath).distinct()
    if (distinctPaths.isEmpty() || running.get()) return
    if (!refreshing.compareAndSet(false, true)) return
    val startEpoch = updateEpoch.get()

    coroutineScope.launch(Dispatchers.IO) {
      try {
        var changed = false
        val pinnedSet = distinctPaths.toHashSet()
        for (staleKey in projectStates.keys.toList()) {
          if (updateEpoch.get() != startEpoch || running.get()) return@launch
          if (staleKey !in pinnedSet && projectStates.remove(staleKey) != null) {
            changed = true
          }
        }
        for (path in distinctPaths) {
          if (updateEpoch.get() != startEpoch || running.get()) return@launch
          val current = projectStates[path]
          if (current is PinnedProjectState.Queued || current is PinnedProjectState.Updating) continue

          val conflicts = detectOngoingConflictsForProject(path)
          if (updateEpoch.get() != startEpoch || running.get()) return@launch

          if (conflicts.isNotEmpty()) {
            val replacement = PinnedProjectState.Conflicts(conflicts)
            val updated = if (current == null) {
              projectStates.putIfAbsent(path, replacement) == null
            }
            else if (current != replacement) {
              projectStates.replace(path, current, replacement)
            }
            else false
            if (updated) changed = true
          }
          else if (current is PinnedProjectState.Conflicts && projectStates.remove(path, current)) {
            changed = true
          }
        }
        if (changed && updateEpoch.get() == startEpoch) {
          notifyStateChanged()
        }
      }
      finally {
        refreshing.set(false)
      }
    }
  }

  private suspend fun runBatchUpdate(
    sourceProject: Project?,
    projectPaths: List<String>,
  ): Map<String, PinnedProjectState> {
    val authGate = RestrictingAuthenticationGate()
    val results = LinkedHashMap<String, PinnedProjectState>(projectPaths.size)
    var completed = 0
    for (projectPath in projectPaths) {
      projectStates[projectPath] = PinnedProjectState.Updating
      notifyStateChanged()

      val state = try {
        updateSingleProject(projectPath, sourceProject, authGate)
      }
      catch (e: CancellationException) {
        throw e
      }
      catch (e: Throwable) {
        LOG.warn("Failed to update pinned project $projectPath", e)
        PinnedProjectState.Failed(listOf(projectDisplayName(projectPath) to (e.message ?: GitBundle.message("error.dialog.title"))))
      }

      results[projectPath] = state
      projectStates[projectPath] = state
      completed++
      progressCounts.set(completed to projectPaths.size)
      notifyStateChanged()
    }
    return results
  }

  private suspend fun updateSingleProject(
    projectPath: String,
    sourceProject: Project?,
    authGate: AuthenticationGate,
  ): PinnedProjectState {
    val resolved = resolveProject(projectPath)
      ?: return PinnedProjectState.Failed(listOf(projectDisplayName(projectPath) to GitBundle.message("pinned.projects.update.status.failed")))

    if (resolved.gitRoots.isEmpty()) {
      return PinnedProjectState.Skipped
    }
    if (!isResolvedProjectTrusted(projectPath, resolved)) {
      return PinnedProjectState.Skipped
    }

    val fetchSemaphore = Semaphore(MAX_CONCURRENT_REPO_UPDATES)
    val openProject = resolved.openProject?.takeUnless { it.isDisposed }
    val trustedSourceProject = sourceProject?.takeUnless { it.isDisposed || !isTrustedProject(it) }
    val effectiveAuthProject = openProject ?: trustedSourceProject

    val outcomes = coroutineScope {
      resolved.gitRoots.map { repoDir ->
        async(Dispatchers.IO) {
          fetchSemaphore.withPermit {
            try {
              if (openProject == null && !TrustedProjects.isProjectTrusted(repoDir)) {
                RepoUpdateOutcome.Skipped(repoDir.name)
              }
              else {
                updateRepositoryRoot(repoDir, resolved.updateMethod, effectiveAuthProject, authGate, openProject)
              }
            }
            catch (e: CancellationException) {
              throw e
            }
            catch (e: Throwable) {
              LOG.warn("Failed to update repository $repoDir", e)
              RepoUpdateOutcome.Failed(repoDir.name, e.message ?: GitBundle.message("error.dialog.title"))
            }
          }
        }
      }.awaitAll()
    }

    openProject?.takeUnless { it.isDisposed }?.let { liveProject ->
      refreshOpenProjectRepositories(liveProject, resolved.gitRoots)
    }

    return aggregateOutcomes(outcomes)
  }

  private fun refreshOpenProjectRepositories(openProject: Project, updatedRoots: List<Path>) {
    val updatedPathSet = updatedRoots.mapTo(HashSet()) { it.normalize().invariantSeparatorsPathString }
    val repositories = GitRepositoryManager.getInstance(openProject).repositories.filter { repo ->
      repo.root.toNioPath().normalize().invariantSeparatorsPathString in updatedPathSet
    }
    if (repositories.isEmpty()) return

    val dirtyScopeManager = VcsDirtyScopeManager.getInstance(openProject)
    val rootsToRefresh = ArrayList<com.intellij.openapi.vfs.VirtualFile>(repositories.size)
    for (repository in repositories) {
      repository.update()
      rootsToRefresh.add(repository.root)
      dirtyScopeManager.rootDirty(repository.root)
    }
    VfsUtil.markDirtyAndRefresh(true, true, false, *rootsToRefresh.toTypedArray())
  }

  private fun detectOngoingConflictsForProject(projectPath: String): List<String> {
    val openProject = findOpenProject(projectPath)
    if (openProject != null) {
      return GitRepositoryManager.getInstance(openProject).repositories
        .filter { it.state in CONFLICT_STATES || hasConflictMarkerFiles(it.root.toNioPath()) }
        .map { DvcsUtil.getShortRepositoryName(it) }
    }
    val dir = runCatching { Path.of(projectPath).normalize() }.getOrNull() ?: return emptyList()
    if (dir.getEelDescriptor() != LocalEelDescriptor || !Files.isDirectory(dir)) return emptyList()
    val roots = resolveClosedProjectGitRoots(dir)
    return roots.filter { hasConflictMarkerFiles(it) }.map { it.name }
  }

  private fun notifyBatchSummary(
    sourceProject: Project?,
    projectPaths: List<String>,
    results: Map<String, PinnedProjectState>,
  ) {
    val activeProject = sourceProject?.takeUnless { it.isDisposed } ?: return
    val updatedCount = results.values.count { it is PinnedProjectState.Updated }
    val upToDateCount = results.values.count { it is PinnedProjectState.UpToDate }
    val skippedCount = results.values.count { it is PinnedProjectState.Skipped }
    val conflictedProjects = projectPaths.filter { results[it] is PinnedProjectState.Conflicts }.map(::projectDisplayName)
    val failedProjects = projectPaths.filter {
      results[it] is PinnedProjectState.Failed || results[it] is PinnedProjectState.LocalChanges
    }.map(::projectDisplayName)

    val parts = buildList {
      if (updatedCount > 0) add(GitBundle.message("pinned.projects.update.notification.updated", updatedCount))
      if (upToDateCount > 0) add(GitBundle.message("pinned.projects.update.notification.up.to.date", upToDateCount))
      if (conflictedProjects.isNotEmpty()) {
        add(GitBundle.message("pinned.projects.update.notification.conflicts", conflictedProjects.size, conflictedProjects.joinToString(", ")))
      }
      if (failedProjects.isNotEmpty()) {
        add(GitBundle.message("pinned.projects.update.notification.failed", failedProjects.size, failedProjects.joinToString(", ")))
      }
      if (skippedCount > 0) add(GitBundle.message("pinned.projects.update.notification.skipped", skippedCount))
    }
    if (parts.isEmpty()) return

    val needsAttention = conflictedProjects.isNotEmpty() || failedProjects.isNotEmpty()
    val title = GitBundle.message(
      if (needsAttention) "pinned.projects.update.notification.title.attention"
      else "pinned.projects.update.notification.title"
    )
    val displayId = if (needsAttention) GitNotificationIdsHolder.PROJECT_PARTIALLY_UPDATED else GitNotificationIdsHolder.PROJECT_UPDATED
    val type = if (needsAttention) NotificationType.WARNING else NotificationType.INFORMATION
    VcsNotifier.getInstance(activeProject).notify(
      VcsNotifier.standardNotification()
        .createNotification(title, parts.joinToString(", "), type)
        .setDisplayId(displayId)
    )
  }

  private fun notifyStateChanged() {
    ApplicationManager.getApplication().messageBus
      .syncPublisher(ProjectWidgetPinnedProjectsUpdater.STATE_CHANGE_TOPIC)
      .stateChanged()
  }

  private fun projectDisplayName(projectPath: String): String {
    val manager = RecentProjectsManager.getInstance() as? RecentProjectsManagerBase
    return manager?.getDisplayName(projectPath)?.takeIf { it.isNotBlank() }
           ?: manager?.getProjectName(projectPath)?.takeIf { it.isNotBlank() }
           ?: runCatching { Path.of(projectPath).name }.getOrDefault(projectPath)
  }

  companion object {
    private val LOG = logger<GitPinnedProjectsUpdateService>()
    private const val MAX_CONCURRENT_REPO_UPDATES = 4
    private const val PROJECT_DIR_MACRO = "\$PROJECT_DIR\$"
    private const val USER_HOME_MACRO = "\$USER_HOME\$"

    private fun isTrustedProject(project: Project): Boolean = project.isDefault || TrustedProjects.isProjectTrusted(project)

    private fun isResolvedProjectTrusted(projectPath: String, resolved: ResolvedPinnedProject): Boolean {
      val openProject = resolved.openProject?.takeUnless { it.isDisposed }
      if (openProject != null) return isTrustedProject(openProject)
      val projectDir = runCatching { Path.of(projectPath).normalize() }.getOrNull() ?: return false
      return TrustedProjects.isProjectTrusted(projectDir)
    }

    private val CONFLICT_STATES = setOf(
      Repository.State.MERGING,
      Repository.State.REBASING,
      Repository.State.GRAFTING,
      Repository.State.REVERTING,
    )

    private val CONFLICT_MARKER_FILES = listOf(
      "MERGE_HEAD",
      "REBASE_HEAD",
      "rebase-merge",
      "rebase-apply",
      "CHERRY_PICK_HEAD",
      "REVERT_HEAD",
    )

    internal fun normalizeProjectPath(path: String): String {
      return runCatching { Path.of(path).normalize().invariantSeparatorsPathString }.getOrDefault(path)
    }

    internal fun findOpenProject(projectPath: String): Project? {
      val normalized = normalizeProjectPath(projectPath)
      return ProjectUtilCore.getOpenProjects().firstOrNull { project ->
        if (project.isDisposed) return@firstOrNull false
        val identity = (project as? ProjectStoreOwner)?.componentStore?.storeDescriptor?.projectIdentityFile
        identity != null && identity.normalize().invariantSeparatorsPathString == normalized
      }
    }

    internal fun resolveProject(projectPath: String): ResolvedPinnedProject? {
      val openProject = findOpenProject(projectPath)
      if (openProject != null) {
        val roots = GitRepositoryManager.getInstance(openProject).repositories.map { it.root.toNioPath().normalize() }.distinct()
        val updateMethod = GitVcsSettings.getInstance(openProject).updateMethod
        return ResolvedPinnedProject(openProject, roots, updateMethod)
      }

      val projectDir = runCatching { Path.of(projectPath).normalize() }.getOrNull() ?: return null
      if (projectDir.getEelDescriptor() != LocalEelDescriptor) {
        return ResolvedPinnedProject(null, emptyList(), UpdateMethod.MERGE)
      }
      if (!Files.isDirectory(projectDir)) return null

      val roots = resolveClosedProjectGitRoots(projectDir)
      val updateMethod = readClosedProjectUpdateMethod(projectDir)
      return ResolvedPinnedProject(null, roots, updateMethod)
    }

    /**
     * Resolves Git repository roots for a closed project from its persisted `vcs.xml` mappings (supporting both in-root
     * `.idea` and Rebased's centralized config `.idea` store), falling back to the nearest ancestor Git root.
     */
    @VisibleForTesting
    internal fun resolveClosedProjectGitRoots(projectDir: Path): List<Path> {
      val vcsXml = findProjectConfigFile(projectDir, "vcs.xml")
      if (vcsXml != null) {
        val parsed = parseGitRootsFromVcsXml(projectDir, vcsXml)
        if (parsed != null) return parsed
      }
      return listOfNotNull(findAncestorGitRoot(projectDir))
    }

    @VisibleForTesting
    internal fun readClosedProjectUpdateMethod(projectDir: Path): UpdateMethod {
      val workspaceXml = findProjectConfigFile(projectDir, "workspace.xml") ?: return UpdateMethod.MERGE
      return runCatching {
        val root = JDOMUtil.load(workspaceXml)
        val gitSettings = root.getChildren("component").firstOrNull { it.getAttributeValue("name") == GitVcsSettings.SETTINGS_KEY }
        val rawValue = gitSettings?.getChildren("option")
          ?.firstOrNull { it.getAttributeValue("name") == "UPDATE_TYPE" }
          ?.getAttributeValue("value")
        if (rawValue != null) UpdateMethod.valueOf(rawValue) else UpdateMethod.MERGE
      }.getOrDefault(UpdateMethod.MERGE)
    }

    private fun findProjectConfigFile(projectDir: Path, fileName: String): Path? {
      val storeDotIdea = runCatching {
        ProjectStorePathManager.getInstance().getStoreDescriptor(projectDir).dotIdea
      }.getOrNull()
      val primary = storeDotIdea?.resolve(fileName)
      if (primary != null && Files.isRegularFile(primary)) {
        return primary
      }
      val fallback = projectDir.resolve(Project.DIRECTORY_STORE_FOLDER).resolve(fileName)
      if (fallback != primary && Files.isRegularFile(fallback)) {
        return fallback
      }
      return null
    }

    private fun parseGitRootsFromVcsXml(projectDir: Path, vcsXml: Path): List<Path>? {
      return runCatching {
        val root = JDOMUtil.load(vcsXml)
        val component = root.getChildren("component").firstOrNull { it.getAttributeValue("name") == "VcsDirectoryMappings" }
          ?: return null
        val mappings = component.getChildren("mapping")
        if (mappings.isEmpty()) return null

        val projectDirStr = projectDir.normalize().invariantSeparatorsPathString
        val userHomeStr = SystemProperties.getUserHome().replace('\\', '/')
        val roots = LinkedHashSet<Path>()
        for (mapping in mappings) {
          val vcs = mapping.getAttributeValue("vcs") ?: continue
          if (vcs != GitVcs.NAME) continue
          val rawDir = mapping.getAttributeValue("directory") ?: ""
          if (rawDir.isEmpty()) {
            findAncestorGitRoot(projectDir)?.let(roots::add)
          }
          else {
            val expanded = rawDir
              .replace(PROJECT_DIR_MACRO, projectDirStr)
              .replace(USER_HOME_MACRO, userHomeStr)
            val resolvedPath = runCatching { Path.of(expanded).normalize() }.getOrNull() ?: continue
            if (Files.isDirectory(resolvedPath) && GitUtil.isGitRoot(resolvedPath)) {
              roots.add(resolvedPath)
            }
          }
        }
        roots.toList()
      }.onFailure { e ->
        LOG.warn("Failed to parse $vcsXml", e)
      }.getOrNull()
    }

    private fun findAncestorGitRoot(startDir: Path): Path? {
      return generateSequence(startDir.normalize()) { it.parent }
        .firstOrNull { Files.isDirectory(it) && GitUtil.isGitRoot(it) }
    }

    internal fun hasConflictMarkerFiles(repoDir: Path): Boolean {
      val gitDir = GitUtil.findGitDir(repoDir) ?: return false
      return CONFLICT_MARKER_FILES.any { Files.exists(gitDir.resolve(it)) }
    }

    internal fun hasOngoingConflict(repoDir: Path, localProject: Project? = null): Boolean {
      if (hasConflictMarkerFiles(repoDir)) return true
      val unmerged = runLocalGit(localProject, repoDir, GitCommand.DIFF, "--name-only", "--diff-filter=U")
      return unmerged.success() && unmerged.output.any { it.isNotBlank() }
    }

    /**
     * Fetches the tracked remote and integrates incoming commits for [repoDir] without showing modal dialogs.
     * Any merge or rebase conflict is left in Git's standard conflict state so the user can switch to the project
     * and resolve it with Rebased's built-in conflict resolver.
     */
    @VisibleForTesting
    internal fun updateRepositoryRoot(
      repoDir: Path,
      updateMethod: UpdateMethod,
      authProject: Project?,
      authGate: AuthenticationGate?,
      localProject: Project? = null,
    ): RepoUpdateOutcome {
      val repoName = repoDir.name
      if (hasOngoingConflict(repoDir, localProject)) {
        return RepoUpdateOutcome.Conflict(repoName)
      }

      val branchResult = runLocalGit(localProject, repoDir, GitCommand.REV_PARSE, "--abbrev-ref", "HEAD")
      val currentBranch = branchResult.outputAsJoinedString.trim()
      if (!branchResult.success() || currentBranch.isEmpty() || currentBranch == "HEAD") {
        return RepoUpdateOutcome.Skipped(repoName)
      }

      val upstreamResult = runLocalGit(localProject, repoDir, GitCommand.REV_PARSE, "--abbrev-ref", "--symbolic-full-name", "@{u}")
      val upstream = upstreamResult.outputAsJoinedString.trim()
      if (!upstreamResult.success() || upstream.isEmpty()) {
        return RepoUpdateOutcome.Skipped(repoName)
      }

      val remoteResult = runLocalGit(localProject, repoDir, GitCommand.CONFIG, "--get", "branch.$currentBranch.remote")
      val remoteName = remoteResult.outputAsJoinedString.trim().ifEmpty { upstream.substringBefore('/') }
      if (remoteName.isEmpty() || remoteName == ".") {
        return RepoUpdateOutcome.Skipped(repoName)
      }

      val remoteUrlsResult = runLocalGit(localProject, repoDir, GitCommand.CONFIG, "--get-all", "remote.$remoteName.url")
      val remoteUrls = remoteUrlsResult.output.map(String::trim).filter(String::isNotEmpty)

      val fetchResult = runFetchGit(repoDir, remoteName, remoteUrls, authProject, authGate)
      if (!fetchResult.success()) {
        return RepoUpdateOutcome.Failed(repoName, conciseError(fetchResult))
      }

      val countResult = runLocalGit(localProject, repoDir, GitCommand.REV_LIST, "--left-right", "--count", "HEAD...@{u}")
      if (!countResult.success()) {
        return RepoUpdateOutcome.Failed(repoName, conciseError(countResult))
      }
      val counts = countResult.outputAsJoinedString.trim().split(Regex("\\s+"))
      val ahead = counts.getOrNull(0)?.toIntOrNull() ?: 0
      val behind = counts.getOrNull(1)?.toIntOrNull() ?: 0
      if (behind == 0) {
        return RepoUpdateOutcome.UpToDate(repoName)
      }

      if (ahead == 0) {
        val ffResult = runLocalGit(localProject, repoDir, GitCommand.MERGE, "--ff-only", "@{u}")
        return if (ffResult.success()) {
          RepoUpdateOutcome.Updated(repoName, behind)
        }
        else {
          classifyIntegrationFailure(localProject, repoDir, repoName, ffResult)
        }
      }

      val effectiveMethod = resolveEffectiveUpdateMethod(localProject, repoDir, currentBranch, updateMethod)
      return if (effectiveMethod == UpdateMethod.REBASE) {
        val statusResult = runLocalGit(localProject, repoDir, GitCommand.STATUS, "--porcelain", "--untracked-files=no")
        if (statusResult.success() && statusResult.output.any { it.isNotBlank() }) {
          RepoUpdateOutcome.LocalChanges(repoName)
        }
        else {
          val rebaseResult = runLocalGit(localProject, repoDir, GitCommand.REBASE, "@{u}")
          if (rebaseResult.success()) {
            RepoUpdateOutcome.Updated(repoName, behind)
          }
          else {
            classifyIntegrationFailure(localProject, repoDir, repoName, rebaseResult)
          }
        }
      }
      else {
        val mergeResult = runLocalGit(localProject, repoDir, GitCommand.MERGE, "--no-edit", "@{u}")
        if (mergeResult.success()) {
          RepoUpdateOutcome.Updated(repoName, behind)
        }
        else {
          classifyIntegrationFailure(localProject, repoDir, repoName, mergeResult)
        }
      }
    }

    private fun resolveEffectiveUpdateMethod(
      localProject: Project?,
      repoDir: Path,
      currentBranch: String,
      configuredMethod: UpdateMethod,
    ): UpdateMethod {
      if (configuredMethod != UpdateMethod.BRANCH_DEFAULT) return configuredMethod
      val branchRebase = runLocalGit(localProject, repoDir, GitCommand.CONFIG, "--get", "branch.$currentBranch.rebase")
        .takeIf { it.success() }?.outputAsJoinedString?.trim()?.lowercase()
      val effective = branchRebase ?: runLocalGit(localProject, repoDir, GitCommand.CONFIG, "--get", "pull.rebase")
        .takeIf { it.success() }?.outputAsJoinedString?.trim()?.lowercase()
      return if (effective != null && (GitConfigUtil.getBooleanValue(effective) == true || effective in setOf("merges", "interactive", "preserve"))) {
        UpdateMethod.REBASE
      }
      else {
        UpdateMethod.MERGE
      }
    }

    private fun classifyIntegrationFailure(
      localProject: Project?,
      repoDir: Path,
      repoName: String,
      result: GitCommandResult,
    ): RepoUpdateOutcome {
      if (hasOngoingConflict(repoDir, localProject)) {
        return RepoUpdateOutcome.Conflict(repoName)
      }
      val combined = (result.errorOutput + result.output).joinToString("\n")
      if (isLocalChangesOverwriteError(combined)) {
        return RepoUpdateOutcome.LocalChanges(repoName)
      }
      return RepoUpdateOutcome.Failed(repoName, conciseError(result))
    }

    private fun isLocalChangesOverwriteError(output: String): Boolean {
      return output.contains("would be overwritten by", ignoreCase = true) ||
             output.contains("unstaged changes", ignoreCase = true) ||
             output.contains("uncommitted changes", ignoreCase = true)
    }

    private fun runLocalGit(localProject: Project?, repoDir: Path, command: GitCommand, vararg params: String): GitCommandResult {
      val effectiveProject = localProject?.takeUnless { it.isDisposed }
      val handler = GitLineHandler(effectiveProject, repoDir, command).apply {
        setSilent(true)
        setEnableInteractiveCallbacks(false)
        setIgnoreAuthenticationMode(AuthenticationMode.NONE)
        addParameters(*params)
      }
      return Git.getInstance().runCommand(handler)
    }

    private fun runFetchGit(
      repoDir: Path,
      remoteName: String,
      remoteUrls: List<String>,
      authProject: Project?,
      authGate: AuthenticationGate?,
    ): GitCommandResult {
      val git = Git.getInstance()
      return git.runCommand {
        val effectiveProject = authProject?.takeUnless { it.isDisposed }
        GitLineHandler(effectiveProject, repoDir, GitCommand.FETCH).apply {
          setSilent(true)
          if (effectiveProject == null) {
            setEnableInteractiveCallbacks(false)
            setIgnoreAuthenticationMode(AuthenticationMode.NONE)
          }
          else {
            if (authGate != null) {
              setAuthenticationGate(authGate)
            }
            setIgnoreAuthenticationMode(AuthenticationMode.FULL)
          }
          if (remoteUrls.isNotEmpty()) {
            setUrls(remoteUrls)
          }
          addParameters(remoteName, "--prune", "--recurse-submodules=no")
        }
      }
    }

    private fun conciseError(result: GitCommandResult): String {
      return result.errorOutput.firstOrNull { it.isNotBlank() }?.trim()
             ?: result.output.firstOrNull { it.isNotBlank() }?.trim()
             ?: GitBundle.message("error.dialog.title")
    }

    @VisibleForTesting
    internal fun aggregateOutcomes(outcomes: List<RepoUpdateOutcome>): PinnedProjectState {
      val conflicts = outcomes.filterIsInstance<RepoUpdateOutcome.Conflict>().map { it.repoName }
      if (conflicts.isNotEmpty()) {
        return PinnedProjectState.Conflicts(conflicts)
      }

      val localChanges = outcomes.filterIsInstance<RepoUpdateOutcome.LocalChanges>().map { it.repoName }
      val failures = outcomes.filterIsInstance<RepoUpdateOutcome.Failed>().map { it.repoName to it.reason }
      if (failures.isNotEmpty()) {
        return PinnedProjectState.Failed(failures + localChanges.map { it to GitBundle.message("pinned.projects.update.status.local.changes") })
      }
      if (localChanges.isNotEmpty()) {
        return PinnedProjectState.LocalChanges(localChanges)
      }

      val updated = outcomes.filterIsInstance<RepoUpdateOutcome.Updated>()
      if (updated.isNotEmpty()) {
        return PinnedProjectState.Updated(updated.size, updated.sumOf { it.commitCount })
      }

      if (outcomes.any { it is RepoUpdateOutcome.UpToDate }) {
        return PinnedProjectState.UpToDate
      }

      return PinnedProjectState.Skipped
    }
  }
}

internal data class ResolvedPinnedProject(
  val openProject: Project?,
  val gitRoots: List<Path>,
  val updateMethod: UpdateMethod,
)

internal sealed interface RepoUpdateOutcome {
  val repoName: String

  data class Updated(override val repoName: String, val commitCount: Int) : RepoUpdateOutcome
  data class UpToDate(override val repoName: String) : RepoUpdateOutcome
  data class Conflict(override val repoName: String) : RepoUpdateOutcome
  data class LocalChanges(override val repoName: String) : RepoUpdateOutcome
  data class Failed(override val repoName: String, val reason: String) : RepoUpdateOutcome
  data class Skipped(override val repoName: String) : RepoUpdateOutcome
}

internal sealed interface PinnedProjectState {
  fun toProjectStatus(): ProjectStatus

  data object Queued : PinnedProjectState {
    override fun toProjectStatus(): ProjectStatus =
      ProjectStatus(isOpened = false, statusText = GitBundle.message("pinned.projects.update.status.queued"), progressText = null)
  }

  data object Updating : PinnedProjectState {
    override fun toProjectStatus(): ProjectStatus =
      ProjectStatus(isOpened = false, statusText = null, progressText = GitBundle.message("pinned.projects.update.status.updating"))
  }

  data class Updated(val repoCount: Int, val commitCount: Int) : PinnedProjectState {
    override fun toProjectStatus(): ProjectStatus {
      val label = if (repoCount > 1) {
        GitBundle.message("pinned.projects.update.status.updated.count", repoCount)
      }
      else {
        GitBundle.message("pinned.projects.update.status.updated")
      }
      return ProjectStatus(
        isOpened = false,
        statusText = label,
        progressText = null,
        statusIcon = AllIcons.General.InspectionsOK,
        statusForeground = UIUtil.getLabelInfoForeground(),
        tooltip = GitBundle.message("pinned.projects.update.tooltip.updated", repoCount, commitCount),
      )
    }
  }

  data object UpToDate : PinnedProjectState {
    override fun toProjectStatus(): ProjectStatus =
      ProjectStatus(
        isOpened = false,
        statusText = GitBundle.message("pinned.projects.update.status.up.to.date"),
        progressText = null,
        statusForeground = UIUtil.getLabelInfoForeground(),
        tooltip = GitBundle.message("pinned.projects.update.tooltip.up.to.date"),
      )
  }

  data class Conflicts(val repoNames: List<String>) : PinnedProjectState {
    override fun toProjectStatus(): ProjectStatus {
      val label = if (repoNames.size > 1) {
        GitBundle.message("pinned.projects.update.status.conflicts.count", repoNames.size)
      }
      else {
        GitBundle.message("pinned.projects.update.status.conflicts")
      }
      return ProjectStatus(
        isOpened = false,
        statusText = label,
        progressText = null,
        statusIcon = AllIcons.General.Warning,
        statusForeground = NamedColorUtil.getErrorForeground(),
        tooltip = GitBundle.message("pinned.projects.update.tooltip.conflicts", repoNames.joinToString(", ")),
      )
    }
  }

  data class LocalChanges(val repoNames: List<String>) : PinnedProjectState {
    override fun toProjectStatus(): ProjectStatus =
      ProjectStatus(
        isOpened = false,
        statusText = GitBundle.message("pinned.projects.update.status.local.changes"),
        progressText = null,
        statusIcon = AllIcons.General.Warning,
        statusForeground = JBUI.CurrentTheme.Label.warningForeground(),
        tooltip = GitBundle.message("pinned.projects.update.tooltip.local.changes", repoNames.joinToString(", ")),
      )
  }

  data class Failed(val failures: List<Pair<String, String>>) : PinnedProjectState {
    override fun toProjectStatus(): ProjectStatus {
      val detail: @NlsSafe String = failures.joinToString("; ") { (repo, reason) -> "$repo: $reason" }
      return ProjectStatus(
        isOpened = false,
        statusText = GitBundle.message("pinned.projects.update.status.failed"),
        progressText = null,
        statusIcon = AllIcons.General.Warning,
        statusForeground = NamedColorUtil.getErrorForeground(),
        tooltip = GitBundle.message("pinned.projects.update.tooltip.failed", detail),
      )
    }
  }

  data object Skipped : PinnedProjectState {
    override fun toProjectStatus(): ProjectStatus =
      ProjectStatus(
        isOpened = false,
        statusText = GitBundle.message("pinned.projects.update.status.skipped"),
        progressText = null,
        statusForeground = UIUtil.getLabelInfoForeground(),
        tooltip = GitBundle.message("pinned.projects.update.tooltip.skipped"),
      )
  }
}
