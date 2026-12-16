// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.router

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.projects.model.Project

/**
 * Start destination: routes to the project the user last picked in the
 * drawer or the All projects list, or All projects when none was.
 * [onResolve] answers whether it opened it: a link opened over the router as
 * the app started is what opens instead, and the project kept was then not
 * reopened.
 */
@Composable
fun ProjectsRouter(onResolve: (projectId: String) -> Boolean) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        LastViewedStore.reopen(context, PROJECTS_FEATURE, open = onResolve)
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

const val PROJECTS_FEATURE = "projects"

/** The names [project] may be stored under: its id and its fingerprint. */
fun projectNames(project: Project?): List<String?> = listOf(project?.id, project?.fingerprint)

/**
 * Forget the project Projects opens on if it is the one the user has left or
 * deleted, under any of its names: [projectId] as its screen was opened, or
 * [project]'s own.
 */
fun forgetProject(context: Context, projectId: String, project: Project?) {
    LastViewedStore.drop(context, PROJECTS_FEATURE, listOf(projectId) + projectNames(project))
}

/**
 * Whether [projectId] is gone from the user's projects: [notFound] on the
 * server, or not among [projects], the user's projects once they are read
 * (null before).
 */
fun projectMissing(projectId: String, notFound: Boolean, projects: List<Project>?): Boolean =
    LastViewedStore.gone(projectId, notFound, projects?.flatMap { project -> listOf(project.id, project.fingerprint) })
