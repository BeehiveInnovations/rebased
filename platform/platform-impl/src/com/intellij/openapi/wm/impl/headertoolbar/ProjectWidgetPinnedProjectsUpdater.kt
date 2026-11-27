// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.intellij.openapi.wm.impl.headertoolbar

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic
import org.jetbrains.annotations.ApiStatus
import org.jetbrains.annotations.Nls

/**
 * Provides background batch updating and per-project status indicators for pinned projects in the project switcher popup.
 */
@ApiStatus.Internal
interface ProjectWidgetPinnedProjectsUpdater {
  /** Whether a batch update of pinned projects is currently running. */
  val isUpdateRunning: Boolean

  /** Optional progress text shown on the batch update action while [isUpdateRunning] is true. */
  val runningProgressText: @Nls String?
    get() = null

  /** Returns the current update/conflict status to display next to [projectPath], or null if none. */
  fun getProjectStatus(projectPath: String): ProjectStatus?

  /** Starts a non-modal background update for [projectPaths] using [sourceProject] for notifications and auth context. */
  fun updatePinnedProjects(sourceProject: Project?, projectPaths: List<String>)

  /** Reconciles cached statuses (for example, clearing resolved conflict indicators) when the switcher popup opens. */
  fun refreshStatuses(projectPaths: List<String>) {}

  companion object {
    val EP_NAME: ExtensionPointName<ProjectWidgetPinnedProjectsUpdater> =
      ExtensionPointName.create("com.intellij.projectWidgetPinnedProjectsUpdater")

    @Topic.AppLevel
    val STATE_CHANGE_TOPIC: Topic<StateChangeListener> =
      Topic(StateChangeListener::class.java, Topic.BroadcastDirection.NONE)
  }

  fun interface StateChangeListener {
    fun stateChanged()
  }
}
