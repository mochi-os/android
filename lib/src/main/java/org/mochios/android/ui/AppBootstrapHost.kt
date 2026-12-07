// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.mochios.android.R
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.account.MochiAccount
import org.mochios.android.api.MochiError
import org.mochios.android.api.userMessage
import org.mochios.android.format.personName
import org.mochios.android.util.fingerprint
import org.mochios.android.ui.auth.AuthNavigation
import org.mochios.android.ui.auth.AuthViewModel
import org.mochios.android.ui.auth.IdentityScreen
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextButton

/**
 * Single entry point for app rendering: the host activity supplies its app name
 * and the content to show once bootstrap reaches [AuthStage.Ready].
 */
@Composable
fun AppBootstrapHost(
    appName: String,
    oauthScheme: String?,
    onLocaleChangeRequested: () -> Unit,
    prefetchApps: List<String> = emptyList(),
    ready: @Composable (onLogout: () -> Unit) -> Unit,
) {
    val viewModel: AppBootstrapViewModel = hiltViewModel()
    val stage by viewModel.stage.collectAsState()

    var signingIn by remember { mutableStateOf(false) }

    LaunchedEffect(appName, prefetchApps) {
        viewModel.start(appName, prefetchApps)
    }

    LaunchedEffect(stage) {
        if (stage !is AuthStage.Bootstrapping) {
            signingIn = false
        }
    }

    when (val s = stage) {
        is AuthStage.Booting -> Loading()

        is AuthStage.NeedsAccountChoice -> AccountChoice(
            accounts = s.accounts,
            onPick = viewModel::pickAccount,
            onDifferent = viewModel::useDifferentServer
        )

        is AuthStage.NeedsLogin, is AuthStage.Bootstrapping -> {
            if (s is AuthStage.NeedsLogin || signingIn) {
                AuthNavigation(
                    onAuthenticated = {
                        signingIn = true
                        viewModel.onAuthSuccess()
                    },
                    oauthScheme = oauthScheme,
                    signingIn = signingIn,
                    failure = (s as? AuthStage.NeedsLogin)?.failure
                )
            } else {
                Loading()
            }
        }

        is AuthStage.NeedsIdentity -> IdentityStage(
            onCreated = viewModel::onAuthSuccess,
            onAbandon = viewModel::abandonIdentity,
        )

        is AuthStage.NeedsReactivation -> ReactivationScreen(
            purge = s.purge,
            failure = s.failure,
            onReactivate = viewModel::reactivate,
            onSignOut = viewModel::logout,
        )

        is AuthStage.Ready -> ReadyStage(
            stage = s,
            onLocaleApplied = viewModel::localeApplied,
            onLocaleChangeRequested = onLocaleChangeRequested,
        ) {
            ready(viewModel::logout)
        }
    }
}

/**
 * The app, or a spinner while the Activity is rebuilt for a new locale. The
 * flag goes before the rebuild is asked for: the view model outlives the
 * Activity, so a flag left set had every rebuilt Activity ask again, without
 * end (Android 8-12, where the app asks for the rebuild itself).
 */
@Composable
internal fun ReadyStage(
    stage: AuthStage.Ready,
    onLocaleApplied: () -> Unit,
    onLocaleChangeRequested: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (stage.recreateForLocale) {
        LaunchedEffect(Unit) {
            onLocaleApplied()
            onLocaleChangeRequested()
        }
        Loading()
    } else {
        // Re-key the ready scope on every fresh Ready so rememberSaveable
        // state, notably the nav back stack, starts clean; otherwise a
        // re-login restores the previous session's routes.
        key(stage.epoch) {
            content()
        }
    }
}

@Composable
private fun Loading() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

/**
 * Identity creation for an account signed in without one, as the sign-in
 * flow's own step shows it. [onCreated] runs once the identity is made;
 * [onAbandon] signs out the session the stage was entered for
 * ([AppBootstrapViewModel.abandonIdentity]), and the stage follows the
 * session. The sign-in flow's form starts afresh either way.
 */
@Composable
private fun IdentityStage(onCreated: () -> Unit, onAbandon: () -> Unit) {
    val viewModel: AuthViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsState()
    LaunchedEffect(state.authComplete) {
        if (state.authComplete) {
            onCreated()
            viewModel.consumeAuthComplete()
        }
    }
    IdentityScreen(
        uiState = state,
        onUpdateName = viewModel::updateIdentityName,
        onUpdatePrivacy = viewModel::updateIdentityPrivacy,
        onCreate = viewModel::createIdentity,
        onAbandon = {
            onAbandon()
            viewModel.resetForLogin()
        },
    )
}

/**
 * Reactivation interstitial for a soft-deleted ("closing") account, mirroring
 * web's /login/closing. [failure] is why the last Reactivate did not work.
 */
@Composable
private fun ReactivationScreen(
    purge: Long,
    failure: MochiError?,
    onReactivate: () -> Unit,
    onSignOut: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.reactivation_title),
                style = MaterialTheme.typography.titleLarge,
            )
            val format = LocalFormat.current
            val body = if (purge > 0) {
                stringResource(R.string.reactivation_body_dated, format.formatDate(purge))
            } else {
                stringResource(R.string.reactivation_body)
            }
            Text(text = body, style = MaterialTheme.typography.bodyMedium)
            if (failure != null) {
                Text(
                    text = failure.userMessage(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(8.dp))
            MochiButton(onClick = onReactivate, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.reactivation_reactivate))
            }
            MochiOutlinedButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.reactivation_sign_out))
            }
        }
    }
}

@Composable
private fun AccountChoice(
    accounts: List<MochiAccount.Snapshot>,
    onPick: (MochiAccount.Snapshot) -> Unit,
    onDifferent: () -> Unit
) {
    if (accounts.size == 1) {
        SingleAccountConfirm(accounts.first(), onPick, onDifferent)
    } else {
        AccountPicker(accounts, onPick, onDifferent)
    }
}

@Composable
private fun SingleAccountConfirm(
    account: MochiAccount.Snapshot,
    onContinue: (MochiAccount.Snapshot) -> Unit,
    onDifferent: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(stringResource(R.string.bootstrap_welcome_back), style = MaterialTheme.typography.headlineSmall)
        Spacer(modifier = Modifier.height(24.dp))
        AccountSummary(account)
        Spacer(modifier = Modifier.height(32.dp))
        MochiButton(
            onClick = { onContinue(account) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(
                if (account.name.isNotBlank()) {
                    stringResource(R.string.bootstrap_continue_as, account.name)
                } else {
                    stringResource(R.string.auth_continue)
                }
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        MochiTextButton(onClick = onDifferent, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.bootstrap_sign_in_differently))
        }
    }
}

@Composable
internal fun AccountPicker(
    accounts: List<MochiAccount.Snapshot>,
    onPick: (MochiAccount.Snapshot) -> Unit,
    onDifferent: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(stringResource(R.string.bootstrap_choose_account), style = MaterialTheme.typography.headlineSmall)
        Spacer(modifier = Modifier.height(24.dp))
        accounts.forEach { account ->
            MochiOutlinedButton(
                onClick = { onPick(account) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // An account without a name reads as its fingerprint, never its id.
                    Text(personName(account.name, account.fingerprint ?: fingerprint(account.identity)))
                    Text(
                        text = account.server,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
        Spacer(modifier = Modifier.height(16.dp))
        MochiTextButton(onClick = onDifferent, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.bootstrap_sign_in_different_server))
        }
    }
}

@Composable
private fun AccountSummary(account: MochiAccount.Snapshot) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (account.name.isNotBlank()) {
            Text(text = account.name, style = MaterialTheme.typography.titleMedium)
        }
        Text(
            text = account.server,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
