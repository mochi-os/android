// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.auth

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.mochios.android.api.MochiError
import org.mochios.android.util.webUri

/**
 * The sign-in flow. While [signingIn], the app is starting up behind a finished
 * sign-in and the tapped button keeps its spinner; once it turns false without
 * this leaving the screen, the start-up failed and the spinner stops.
 * [failure] is why the start-up refused the sign-in it was made for: the flow
 * goes back to the email step and says so. [entry] is the app's entry into the
 * flow ([org.mochios.android.ui.AuthStage.NeedsLogin.entry]): composed afresh
 * for each, so nothing the activity saved of an earlier entry (its marks, its
 * back stack) is taken for this one, and started again once for each, which
 * the activity recreated, holding the same entry, does not repeat.
 * [viewModel] is the activity's.
 */
@Composable
fun AuthNavigation(
    onAuthenticated: () -> Unit,
    oauthScheme: String? = null,
    signingIn: Boolean = false,
    failure: MochiError? = null,
    entry: Long = 0L,
    viewModel: AuthViewModel = hiltViewModel()
) {
    key(entry) {
        AuthFlow(onAuthenticated, oauthScheme, signingIn, failure, entry, viewModel)
    }
}

@Composable
private fun AuthFlow(
    onAuthenticated: () -> Unit,
    oauthScheme: String?,
    signingIn: Boolean,
    failure: MochiError?,
    entry: Long,
    viewModel: AuthViewModel,
) {
    val navController = rememberNavController()
    val uiState by viewModel.uiState.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current

    // What the flow has done with the view model in this entry, kept across
    // the activity being recreated (rotated, its theme changed, its window
    // resized), which keeps the view model. Kept beside the view model's
    // name: a process restored after its death numbers its entries afresh,
    // so may hand back marks saved at the same entry, done with a view model
    // gone with it; marks of another view model count as none.
    val marks = rememberSaveable(saver = Marks.Saver) { Marks(viewModel.instance) }
        .also { it.claim(viewModel.instance) }

    // The AuthViewModel is activity-scoped and survives logout, so it still
    // holds the previous user's email and BeginResult. Wipe that on entry so
    // the flow always restarts at the email step. Only on entry, which the
    // view model decides, as it outlives the activity: an activity recreated
    // keeps the step the flow is at, a pending network sign-in included. So
    // is one that came back with a process ended while the flow was on screen
    // (AuthViewModel.enter); the app drops it once it shows a stage of its
    // own (LeaveSignIn).
    LaunchedEffect(Unit) {
        viewModel.enter(entry)
    }

    // The spinner a finished sign-in left running stops once the start-up
    // behind it ends without leaving this screen: signingIn turning false, and
    // only then. The activity recreated, with signingIn false, leaves the
    // spinner of a login still in flight.
    LaunchedEffect(signingIn) {
        if (signingIn) {
            marks.starting = true
        } else if (marks.starting) {
            marks.starting = false
            viewModel.stopLoading()
        }
    }

    // A sign-in the start-up refused: back to the email step, saying why,
    // once: the activity recreated with the refusal still standing keeps
    // whatever the flow has done since. Entering with one, this runs after
    // the reset on entry above. An identity step, with no email step under
    // it, is left as refuse() clears needsIdentity (below).
    LaunchedEffect(failure) {
        if (failure == null) {
            marks.refused = false
        } else if (!marks.refused) {
            marks.refused = true
            viewModel.refuse(failure)
            navController.popBackStack("login", inclusive = false)
        }
    }

    LaunchedEffect(uiState.oauthLaunchUrl) {
        val url = uiState.oauthLaunchUrl ?: return@LaunchedEffect
        // The begin response builds this URL, so it is not a local literal, and
        // launchUrl degrades to a plain ACTION_VIEW when no Custom Tabs provider
        // is installed - a non-web scheme would then be dispatched to whatever
        // app claims it, with Mochi as the sender. Consume it either way so a
        // refused URL cannot wedge the flow by relaunching on every recomposition.
        val target = webUri(url)
        if (target != null) {
            val intent = androidx.browser.customtabs.CustomTabsIntent.Builder().build()
            intent.launchUrl(context, target)
        }
        viewModel.consumeOAuthLaunchUrl()
    }

    LaunchedEffect(uiState.authComplete) {
        if (uiState.authComplete) {
            onAuthenticated()
            viewModel.consumeAuthComplete()
        }
    }

    // A sign-in with a Mastodon or Bluesky account nobody holds yet finishes
    // at the email step, whose login joins the account to the user it proves.
    LaunchedEffect(uiState.networkPending) {
        if (uiState.networkPending != null) {
            if (navController.currentDestination?.route != "login" &&
                navController.popBackStack("login", inclusive = false)
            ) {
                viewModel.backToEmailEntry()
            }
            viewModel.consumeNetworkPending()
        }
    }

    NetworkPromptDialog(
        uiState = uiState,
        onUpdateValue = viewModel::updateNetworkValue,
        onConfirm = viewModel::confirmNetworkPrompt,
        onDismiss = viewModel::dismissNetworkPrompt,
    )

    // From the server step only: an activity recreated past it keeps the step
    // its back stack was at.
    LaunchedEffect(uiState.serverValidated) {
        if (uiState.serverValidated && navController.currentDestination?.route == "serverSetup") {
            navController.navigate("login") {
                popUpTo("serverSetup") { inclusive = true }
            }
        }
    }

    // Advance to the per-account methods step once begin returns. The block
    // reads the *current* state (not the composition snapshot) so the on-entry
    // resetForLogin — which runs first — has already cleared any stale
    // beginResult, preventing a spurious double-navigation into "account".
    LaunchedEffect(uiState.beginResult != null) {
        if (viewModel.uiState.value.beginResult != null &&
            navController.currentDestination?.route == "login") {
            navController.navigate("account")
        }
    }

    // Into identity creation once the code verifies for an account with none,
    // and back to the email step when the user abandons it.
    LaunchedEffect(uiState.needsIdentity) {
        if (uiState.needsIdentity) {
            if (navController.currentDestination?.route != "identity") {
                navController.navigate("identity") {
                    popUpTo("login") { inclusive = true }
                }
            }
        } else if (navController.currentDestination?.route == "identity") {
            navController.navigate("login") {
                popUpTo("identity") { inclusive = true }
            }
        }
    }

    NavHost(navController = navController, startDestination = "serverSetup") {
        composable("serverSetup") {
            ServerSetupScreen(
                uiState = uiState,
                onUpdateUrl = viewModel::updateServerUrl,
                onConnect = viewModel::validateServer
            )
        }

        composable("login") {
            EmailEntryScreen(
                uiState = uiState,
                onUpdateEmail = viewModel::updateEmail,
                onBeginLogin = viewModel::beginLogin,
                onBeginPasskey = viewModel::beginPasskeyAuth,
                oauthScheme = oauthScheme,
                onStartOAuth = viewModel::startOAuth
            )
        }

        composable("account") {
            // Defend against landing here without a BeginResult — e.g. the saved
            // nav back stack is restored after process death while the recreated
            // ViewModel state is empty. There's nothing to render, so drop back
            // to the email step instead of showing a blank screen.
            LaunchedEffect(Unit) {
                if (viewModel.uiState.value.beginResult == null) {
                    navController.navigate("login") {
                        popUpTo("account") { inclusive = true }
                        launchSingleTop = true
                    }
                }
            }
            // Clear the begin result when leaving so returning to the email step
            // (via the button or system back) doesn't immediately re-navigate.
            val leaveAccount = {
                navController.popBackStack()
                viewModel.backToEmailEntry()
            }
            BackHandler(onBack = leaveAccount)
            AccountMethodsScreen(
                uiState = uiState,
                onRequestCode = viewModel::requestEmailCode,
                onUpdateCode = viewModel::updateCode,
                onVerifyCode = viewModel::verifyCode,
                onUpdateTotpCode = viewModel::updateTotpCode,
                onVerifyTotp = viewModel::verifyTotp,
                onBeginPasskey = viewModel::beginPasskeyAuth,
                onShowRecovery = { navController.navigate("recovery") },
                onBack = leaveAccount,
                onUpdateMfaEmailCode = viewModel::updateMfaEmailCode,
                onUpdateMfaTotpCode = viewModel::updateMfaTotpCode,
                onCompleteMfa = viewModel::completeMfa,
                oauthScheme = oauthScheme,
                onStartOAuth = viewModel::startOAuth
            )
        }

        composable("recovery") {
            RecoveryScreen(
                uiState = uiState,
                onUpdateCode = viewModel::updateRecoveryCode,
                onVerify = viewModel::verifyRecoveryCode,
                onBack = {
                    navController.popBackStack()
                    viewModel.clearRecovery()
                }
            )
        }

        composable("identity") {
            IdentityScreen(
                uiState = uiState,
                onUpdateName = viewModel::updateIdentityName,
                onUpdatePrivacy = viewModel::updateIdentityPrivacy,
                onCreate = viewModel::createIdentity,
                onAbandon = viewModel::abandonIdentity,
            )
        }
    }
}

/**
 * What the sign-in flow has done with the view model [owner] names in one
 * entry: seen a sign-in it finished start up ([starting]), told the refusal
 * standing ([refused]). Read only by the flow's effects, so plain fields;
 * saved as they stand when the activity saves its state.
 */
private class Marks(
    var owner: String,
    var starting: Boolean = false,
    var refused: Boolean = false,
) {
    /** Take the marks for the view model [instance] names, as none if they were another's. */
    fun claim(instance: String) {
        if (owner == instance) return
        owner = instance
        starting = false
        refused = false
    }

    companion object {
        val Saver = listSaver<Marks, Any>(
            save = { listOf(it.owner, it.starting, it.refused) },
            restore = { Marks(it[0] as String, it[1] as Boolean, it[2] as Boolean) },
        )
    }
}
