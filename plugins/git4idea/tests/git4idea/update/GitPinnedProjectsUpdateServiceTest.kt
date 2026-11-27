// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.update

import com.intellij.openapi.vcs.Executor.cd
import com.intellij.openapi.vcs.Executor.echo
import git4idea.config.UpdateMethod
import git4idea.test.GitPlatformTest
import git4idea.test.cd
import git4idea.test.git
import git4idea.test.initRepo
import git4idea.test.log
import git4idea.test.tac
import java.nio.file.Files
import java.nio.file.Path

class GitPinnedProjectsUpdateServiceTest : GitPlatformTest() {

  fun `test fast-forward updates closed repo and reports up to date on second pass`() {
    val (localRepo, broRepo) = createTrackedRepoPair("ff-repo")

    cd(broRepo)
    val remoteHash = tac("remote.txt", "from remote\n")
    git("push origin HEAD")

    val firstOutcome = GitPinnedProjectsUpdateService.updateRepositoryRoot(localRepo, UpdateMethod.MERGE, project, null)
    assertEquals(RepoUpdateOutcome.Updated("ff-repo", 1), firstOutcome)
    cd(localRepo)
    assertEquals(remoteHash, log("--pretty=%H -1 HEAD"))
    assertFalse(GitPinnedProjectsUpdateService.hasOngoingConflict(localRepo))

    val secondOutcome = GitPinnedProjectsUpdateService.updateRepositoryRoot(localRepo, UpdateMethod.MERGE, project, null)
    assertEquals(RepoUpdateOutcome.UpToDate("ff-repo"), secondOutcome)
  }

  fun `test merge conflict is detected and left ready for manual resolution`() {
    val (localRepo, broRepo) = createTrackedRepoPair("conflict-repo")

    cd(localRepo)
    echo("shared.txt", "local change\n")
    git("add shared.txt")
    git("commit -m local")

    cd(broRepo)
    echo("shared.txt", "remote change\n")
    git("add shared.txt")
    git("commit -m remote")
    git("push origin HEAD")

    val outcome = GitPinnedProjectsUpdateService.updateRepositoryRoot(localRepo, UpdateMethod.MERGE, project, null)
    assertEquals(RepoUpdateOutcome.Conflict("conflict-repo"), outcome)
    assertTrue(GitPinnedProjectsUpdateService.hasOngoingConflict(localRepo))

    // Subsequent runs must detect the existing conflict without modifying the repository.
    val secondOutcome = GitPinnedProjectsUpdateService.updateRepositoryRoot(localRepo, UpdateMethod.MERGE, project, null)
    assertEquals(RepoUpdateOutcome.Conflict("conflict-repo"), secondOutcome)
  }

  fun `test dirty working tree overlapping incoming change reports local changes without mutating files`() {
    val (localRepo, broRepo) = createTrackedRepoPair("dirty-repo")

    cd(broRepo)
    echo("shared.txt", "remote update\n")
    git("add shared.txt")
    git("commit -m remote")
    git("push origin HEAD")

    cd(localRepo)
    val dirtyContent = "uncommitted local edit\n"
    Files.writeString(localRepo.resolve("shared.txt"), dirtyContent)

    val outcome = GitPinnedProjectsUpdateService.updateRepositoryRoot(localRepo, UpdateMethod.MERGE, project, null)
    assertEquals(RepoUpdateOutcome.LocalChanges("dirty-repo"), outcome)
    assertFalse(GitPinnedProjectsUpdateService.hasOngoingConflict(localRepo))
    assertEquals(dirtyContent, Files.readString(localRepo.resolve("shared.txt")))
  }

  fun `test resolves multi-repo roots from vcs xml and update method from workspace xml`() {
    val projectDir = testNioRoot.resolve("multi-repo-project")
    val repoA = projectDir.resolve("repo-a")
    val repoB = projectDir.resolve("repo-b")
    val nonGit = projectDir.resolve("plain-dir")
    Files.createDirectories(repoA)
    Files.createDirectories(repoB)
    Files.createDirectories(nonGit)
    initRepo(project, repoA, makeInitialCommit = true)
    initRepo(project, repoB, makeInitialCommit = true)

    val dotIdea = projectDir.resolve(".idea")
    Files.createDirectories(dotIdea)
    Files.writeString(dotIdea.resolve("vcs.xml"), """
      <project version="4">
        <component name="VcsDirectoryMappings">
          <mapping directory="${'$'}PROJECT_DIR${'$'}/repo-a" vcs="Git" />
          <mapping directory="${'$'}PROJECT_DIR${'$'}/repo-b" vcs="Git" />
          <mapping directory="${'$'}PROJECT_DIR${'$'}/plain-dir" vcs="Git" />
        </component>
      </project>
    """.trimIndent())
    Files.writeString(dotIdea.resolve("workspace.xml"), """
      <project version="4">
        <component name="Git.Settings">
          <option name="UPDATE_TYPE" value="REBASE" />
        </component>
      </project>
    """.trimIndent())

    assertEquals(listOf(repoA.normalize(), repoB.normalize()), GitPinnedProjectsUpdateService.resolveClosedProjectGitRoots(projectDir))
    assertEquals(UpdateMethod.REBASE, GitPinnedProjectsUpdateService.readClosedProjectUpdateMethod(projectDir))
  }

  fun `test branch default honors git pull rebase config`() {
    val (localRepo, broRepo) = createTrackedRepoPair("rebase-default-repo")

    cd(localRepo)
    git("config pull.rebase true")
    tac("local.txt", "local\n")

    cd(broRepo)
    tac("remote.txt", "remote\n")
    git("push origin HEAD")

    val outcome = GitPinnedProjectsUpdateService.updateRepositoryRoot(localRepo, UpdateMethod.BRANCH_DEFAULT, project, null)
    assertEquals(RepoUpdateOutcome.Updated("rebase-default-repo", 1), outcome)
    cd(localRepo)
    // Rebase produces a linear single-parent HEAD rather than a two-parent merge commit.
    val parents = log("--pretty=%P -1 HEAD").trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    assertEquals(1, parents.size)
  }

  fun `test outcome aggregation prioritizes conflicts over other states`() {
    val state = GitPinnedProjectsUpdateService.aggregateOutcomes(listOf(
      RepoUpdateOutcome.Updated("repo-a", 2),
      RepoUpdateOutcome.Conflict("repo-b"),
      RepoUpdateOutcome.LocalChanges("repo-c"),
      RepoUpdateOutcome.Conflict("repo-d"),
    ))
    assertEquals(PinnedProjectState.Conflicts(listOf("repo-b", "repo-d")), state)
    assertEquals("Conflicts (2)", state.toProjectStatus().statusText)
  }

  private fun createTrackedRepoPair(name: String): Pair<Path, Path> {
    val localDir = testNioRoot.resolve(name)
    Files.createDirectories(localDir)
    initRepo(project, localDir, makeInitialCommit = false)
    cd(localDir)
    Files.writeString(localDir.resolve("shared.txt"), "initial\n")
    git("add shared.txt")
    git("commit -m initial")

    val bareRemote = testNioRoot.resolve("$name-remote.git")
    git("init --bare --initial-branch=master '$bareRemote'")
    git("remote add origin '$bareRemote'")
    git("push -u origin master")

    val broDir = testNioRoot.resolve("$name-bro")
    git("clone -b master '$bareRemote' '$broDir'")
    cd(broDir)
    git("config user.name 'Test User'")
    git("config user.email 'test@example.com'")
    return localDir to broDir
  }
}
