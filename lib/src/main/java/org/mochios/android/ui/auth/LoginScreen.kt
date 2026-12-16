// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.auth

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.MailOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.mochios.android.R
import org.mochios.android.api.messageOrFallback
import org.mochios.android.api.userMessage
import org.mochios.android.ui.components.CodeInputBoxes
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.util.providerName

/** Email-entry step of the sign-in flow: email field, passkey and the enabled OAuth
 *  providers. */
@Composable
fun EmailEntryScreen(
    uiState: AuthUiState,
    onUpdateEmail: (String) -> Unit,
    onBeginLogin: () -> Unit,
    onBeginPasskey: () -> Unit,
    oauthScheme: String? = null,
    onStartOAuth: (String, String) -> Unit = { _, _ -> }
) {
    AuthScreenColumn {
        Text(
            text = stringResource(R.string.auth_login_title),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(32.dp))
        // A Mastodon or Bluesky account nobody holds yet waits on the login
        // made here, which joins it to the user it proves.
        uiState.networkHeld?.let { network ->
            Text(
                text = stringResource(R.string.auth_network_finish, providerName(network)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(16.dp))
        }
        InitialMethods(
            uiState = uiState,
            onUpdateEmail = onUpdateEmail,
            onBeginLogin = onBeginLogin,
            onBeginPasskey = onBeginPasskey,
            oauthScheme = oauthScheme,
            onStartOAuth = onStartOAuth
        )
        if (uiState.error != null) {
            Spacer(modifier = Modifier.height(12.dp))
            AuthErrorBanner(error = uiState.error)
        }
    }
}

/**
 * Per-account method step: the account's `allowed` list drives the options, and
 * an MFA continuation replaces them with its own section.
 */
@Composable
fun AccountMethodsScreen(
    uiState: AuthUiState,
    onRequestCode: () -> Unit,
    onUpdateCode: (String) -> Unit,
    onVerifyCode: () -> Unit,
    onUpdateTotpCode: (String) -> Unit,
    onVerifyTotp: () -> Unit,
    onBeginPasskey: () -> Unit,
    onShowRecovery: () -> Unit,
    onBack: () -> Unit,
    onUpdateMfaEmailCode: (String) -> Unit,
    onUpdateMfaTotpCode: (String) -> Unit,
    onCompleteMfa: () -> Unit,
    oauthScheme: String? = null,
    onStartOAuth: (String, String) -> Unit = { _, _ -> }
) {
    AuthScreenColumn(onBack = onBack, title = uiState.email) {
        if (uiState.mfaPartial != null) {
            Text(
                text = stringResource(R.string.auth_sign_in),
                style = MaterialTheme.typography.headlineMedium
            )
            Spacer(modifier = Modifier.height(32.dp))
            MfaSection(
                uiState = uiState,
                onUpdateEmailCode = onUpdateMfaEmailCode,
                onUpdateTotpCode = onUpdateMfaTotpCode,
                onComplete = onCompleteMfa,
            )
        } else {
            AccountMethods(
                uiState = uiState,
                onRequestCode = onRequestCode,
                onUpdateCode = onUpdateCode,
                onVerifyCode = onVerifyCode,
                onUpdateTotpCode = onUpdateTotpCode,
                onVerifyTotp = onVerifyTotp,
                onBeginPasskey = onBeginPasskey,
                onShowRecovery = onShowRecovery,
                oauthScheme = oauthScheme,
                onStartOAuth = onStartOAuth
            )
        }

        if (uiState.error != null) {
            Spacer(modifier = Modifier.height(12.dp))
            AuthErrorBanner(error = uiState.error)
        }
    }
}

@Composable
fun RecoveryScreen(
    uiState: AuthUiState,
    onUpdateCode: (String) -> Unit,
    onVerify: () -> Unit,
    onBack: () -> Unit
) {
    AuthScreenColumn(onBack = onBack, title = uiState.email) {
        RecoverySection(
            recoveryCode = uiState.recoveryCode,
            isLoading = uiState.isLoading,
            onUpdateCode = onUpdateCode,
            onVerify = onVerify
        )
        if (uiState.error != null) {
            Spacer(modifier = Modifier.height(12.dp))
            AuthErrorBanner(error = uiState.error)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AuthScreenColumn(
    onBack: (() -> Unit)? = null,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Scaffold(
        topBar = {
            if (onBack != null || title != null) {
                TopAppBar(
                    title = {
                        if (title != null) {
                            Text(title)
                        }
                    },
                    navigationIcon = {
                        if (onBack != null) {
                            MochiIconButton(onClick = onBack) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = stringResource(R.string.auth_back)
                                )
                            }
                        }
                    }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(24.dp))
            content()
        }
    }
}

@Composable
private fun InitialMethods(
    uiState: AuthUiState,
    onUpdateEmail: (String) -> Unit,
    onBeginLogin: () -> Unit,
    onBeginPasskey: () -> Unit,
    oauthScheme: String?,
    onStartOAuth: (String, String) -> Unit
) {
    val methods = uiState.methods
    val showEmail = methods?.email ?: true
    val showPasskey = methods?.passkey ?: false
    val oauthProviders = methods?.oauth.orEmpty()
        .filterValues { enabled -> enabled }
        .keys
        .toList()
        .sorted()

    if (showEmail) {
        MochiTextField(
            value = uiState.email,
            onValueChange = onUpdateEmail,
            label = { Text(stringResource(R.string.auth_email)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Email,
                imeAction = ImeAction.Go
            ),
            keyboardActions = KeyboardActions(onGo = { onBeginLogin() }),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(16.dp))
        PrimaryButton(
            text = stringResource(R.string.auth_next),
            isLoading = uiState.primaryLoading,
            enabled = uiState.email.isNotBlank(),
            onClick = onBeginLogin
        )
    }

    val hasAlternatives = showPasskey || (oauthProviders.isNotEmpty() && oauthScheme != null)
    if (hasAlternatives) {
        if (showEmail) {
            Spacer(modifier = Modifier.height(16.dp))
            DividerWithText(stringResource(R.string.auth_or_log_in_with))
            Spacer(modifier = Modifier.height(16.dp))
        }
        if (showPasskey) {
            MethodButton(
                text = stringResource(R.string.auth_passkey),
                iconRes = R.drawable.ic_passkey,
                enabled = !uiState.isLoading,
                isLoading = uiState.isLoading && uiState.busyMethod == "passkey",
                onClick = onBeginPasskey
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
        if (oauthScheme != null) {
            oauthProviders.forEach { provider ->
                MethodButton(
                    text = providerName(provider),
                    iconRes = providerIcon(provider),
                    iconVector = if (providerIcon(provider) == null) {
                        Icons.Default.AccountCircle
                    } else {
                        null
                    },
                    enabled = !uiState.isLoading,
                    isLoading = uiState.isLoading && uiState.busyMethod == provider,
                    onClick = { onStartOAuth(provider, oauthScheme) }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun AccountMethods(
    uiState: AuthUiState,
    onRequestCode: () -> Unit,
    onUpdateCode: (String) -> Unit,
    onVerifyCode: () -> Unit,
    onUpdateTotpCode: (String) -> Unit,
    onVerifyTotp: () -> Unit,
    onBeginPasskey: () -> Unit,
    onShowRecovery: () -> Unit,
    oauthScheme: String?,
    onStartOAuth: (String, String) -> Unit
) {
    val begin = uiState.beginResult ?: return
    val hasEmail = begin.allowed.contains("email")
    val hasTotp = begin.allowed.contains("totp")
    val showPasskey = begin.hasPasskey && begin.allowed.contains("passkey")
    val hasRecovery = uiState.methods?.recovery ?: false
    // Previously-configured OAuth providers, taken from the global methods
    // config, are offered for this account only when begin reports oauth = true.
    val oauthProviders = if (begin.oauth) {
        uiState.methods?.oauth.orEmpty()
            .filterValues { enabled -> enabled }
            .keys
            .toList()
            .sorted()
    } else {
        emptyList()
    }
    // The single Log-in button verifies whichever factor the user engaged: the
    // email code once it's been requested, otherwise the authenticator code.
    val emailActive = uiState.codeSent

    if (hasEmail) {
        if (!uiState.codeSent) {
            MethodButton(
                text = stringResource(R.string.auth_email_me_a_code),
                iconVector = Icons.Default.MailOutline,
                enabled = !uiState.isLoading,
                isLoading = uiState.isLoading && uiState.busyMethod == "email",
                onClick = onRequestCode
            )
        } else {
            Text(
                text = stringResource(R.string.auth_check_email),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(12.dp))
            MochiTextField(
                value = uiState.code,
                onValueChange = onUpdateCode,
                label = { Text(stringResource(R.string.auth_verification_code)) },
                singleLine = true,
                // A mixed-case code: a keyboard correcting it as a word
                // would change what was typed.
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Go
                ),
                keyboardActions = KeyboardActions(onGo = { onVerifyCode() }),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    if (hasTotp) {
        if (hasEmail) {
            Spacer(modifier = Modifier.height(16.dp))
            DividerWithText(stringResource(R.string.auth_or_enter_authenticator_code))
            Spacer(modifier = Modifier.height(16.dp))
        }
        CodeInputBoxes(
            value = uiState.totpCode,
            onValueChange = onUpdateTotpCode,
            enabled = !uiState.isLoading,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (hasEmail || hasTotp) {
        Spacer(modifier = Modifier.height(16.dp))
        PrimaryButton(
            text = stringResource(R.string.auth_log_in),
            isLoading = uiState.primaryLoading,
            enabled = if (emailActive) {
                uiState.code.isNotBlank()
            } else {
                uiState.totpCode.length == 6
            },
            onClick = { if (emailActive) onVerifyCode() else onVerifyTotp() }
        )
    }

    // Passkey and previously-used OAuth share a single "Or log in with" header
    // when both are offered, rather than each printing its own divider.
    val showOauth = oauthProviders.isNotEmpty() && oauthScheme != null
    if (showPasskey || showOauth) {
        Spacer(modifier = Modifier.height(16.dp))
        DividerWithText(stringResource(R.string.auth_or_log_in_with))
        Spacer(modifier = Modifier.height(16.dp))
        if (showPasskey) {
            MethodButton(
                text = stringResource(R.string.auth_use_passkey),
                iconRes = R.drawable.ic_passkey,
                enabled = !uiState.isLoading,
                isLoading = uiState.isLoading && uiState.busyMethod == "passkey",
                onClick = onBeginPasskey
            )
            if (showOauth) {
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
        if (oauthScheme != null) {
            oauthProviders.forEach { provider ->
                MethodButton(
                    text = providerName(provider),
                    iconRes = providerIcon(provider),
                    iconVector = if (providerIcon(provider) == null) {
                        Icons.Default.AccountCircle
                    } else {
                        null
                    },
                    enabled = !uiState.isLoading,
                    isLoading = uiState.isLoading && uiState.busyMethod == provider,
                    onClick = { onStartOAuth(provider, oauthScheme) }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }

    if (hasRecovery) {
        Spacer(modifier = Modifier.height(16.dp))
        MochiTextButton(onClick = onShowRecovery) {
            Text(stringResource(R.string.auth_lost_access_recovery))
        }
    }
}

@Composable
private fun MfaSection(
    uiState: AuthUiState,
    onUpdateEmailCode: (String) -> Unit,
    onUpdateTotpCode: (String) -> Unit,
    onComplete: () -> Unit,
) {
    val remaining = uiState.mfaRemaining
    val needsEmail = remaining.contains("email")
    val needsTotp = remaining.contains("totp")
    // Said in place of asking for the emailed code where the server sent
    // none: in the subtitle's place where the code is all that remains, and
    // above its field otherwise.
    val notice = uiState.mfaUnsent?.takeIf { needsEmail }?.let { reason -> stringResource(unsent(reason)) }

    Text(
        text = stringResource(R.string.auth_mfa_title),
        style = MaterialTheme.typography.titleMedium
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = notice?.takeIf { !needsTotp } ?: stringResource(R.string.auth_mfa_subtitle),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(modifier = Modifier.height(16.dp))

    if (needsEmail) {
        if (notice != null && needsTotp) {
            Text(
                text = notice,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
        MochiTextField(
            value = uiState.mfaEmailCode,
            onValueChange = onUpdateEmailCode,
            label = { Text(stringResource(R.string.auth_email_code)) },
            singleLine = true,
            enabled = !uiState.isLoading,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Text,
                autoCorrectEnabled = false,
                imeAction = if (needsTotp) ImeAction.Next else ImeAction.Go
            ),
            keyboardActions = KeyboardActions(onGo = { onComplete() }),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(12.dp))
    }
    if (needsTotp) {
        // Same six-box entry the single-factor authenticator step uses.
        CodeInputBoxes(
            value = uiState.mfaTotpCode,
            onValueChange = onUpdateTotpCode,
            enabled = !uiState.isLoading,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(12.dp))
    }
    if (needsEmail || needsTotp) {
        Spacer(modifier = Modifier.height(4.dp))
        PrimaryButton(
            text = stringResource(R.string.auth_continue),
            isLoading = uiState.primaryLoading,
            enabled = (!needsEmail || uiState.mfaEmailCode.isNotBlank()) &&
                (!needsTotp || uiState.mfaTotpCode.length == 6),
            onClick = onComplete
        )
    }
}

/**
 * What the sign-in screen says for [reason], why the server emailed no code
 * ([AuthUiState.mfaUnsent]): one whole sentence for each reason, and one
 * naming none for a reason a later server gives.
 */
@StringRes
internal fun unsent(reason: String): Int = when (reason) {
    "too_many_codes" -> R.string.auth_unsent_limit
    "unable_to_send" -> R.string.auth_unsent_delivery
    "email_disabled" -> R.string.auth_unsent_disabled
    "signup_disabled" -> R.string.auth_unsent_signup
    "invalid_email" -> R.string.auth_unsent_address
    else -> R.string.auth_unsent
}

@Composable
private fun RecoverySection(
    recoveryCode: String,
    isLoading: Boolean,
    onUpdateCode: (String) -> Unit,
    onVerify: () -> Unit
) {
    MochiTextField(
        value = recoveryCode,
        onValueChange = onUpdateCode,
        label = { Text(stringResource(R.string.auth_recovery_code)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onVerify() }),
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(modifier = Modifier.height(12.dp))
    PrimaryButton(
        text = stringResource(R.string.auth_recover_account),
        isLoading = isLoading,
        enabled = recoveryCode.isNotBlank(),
        onClick = onVerify
    )
}

@Composable
private fun PrimaryButton(
    text: String,
    isLoading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    trailingIcon: ImageVector? = null
) {
    MochiButton(
        onClick = onClick,
        enabled = !isLoading && enabled,
        modifier = Modifier.fillMaxWidth()
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary
            )
        } else {
            Text(text)
            if (trailingIcon != null) {
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = trailingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/**
 * Outlined alternative-method button. Supply exactly one of [iconRes] or
 * [iconVector]; [isLoading] shows a spinner in the icon's place.
 */
@Composable
private fun MethodButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    iconRes: Int? = null,
    iconVector: ImageVector? = null,
    isLoading: Boolean = false
) {
    MochiOutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            when {
                isLoading -> CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp
                )
                iconRes != null -> Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                iconVector != null -> Icon(
                    imageVector = iconVector,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(text)
        }
    }
}

/**
 * What a Mastodon or Bluesky sign-in asks before it begins: the account's
 * server, or its handle ([networkAsks]). Shown while [AuthUiState.networkPrompt]
 * names the provider.
 */
@Composable
fun NetworkPromptDialog(
    uiState: AuthUiState,
    onUpdateValue: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val provider = uiState.networkPrompt ?: return
    val asks = networkAsks(provider) ?: return
    MochiAlertDialog(
        onDismissRequest = onDismiss,
        title = providerName(provider),
        content = {
            MochiTextField(
                value = uiState.networkValue,
                onValueChange = onUpdateValue,
                label = {
                    Text(
                        stringResource(
                            when (asks) {
                                NetworkAsks.SERVER -> R.string.auth_network_server
                                NetworkAsks.HANDLE -> R.string.auth_network_handle
                            }
                        )
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Go
                ),
                keyboardActions = KeyboardActions(onGo = { onConfirm() }),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmText = stringResource(R.string.common_continue),
        onConfirm = onConfirm,
        confirmEnabled = uiState.networkValue.isNotBlank(),
        dismissText = stringResource(R.string.common_cancel),
    )
}

internal fun providerIcon(name: String): Int? = when (name.lowercase()) {
    "bluesky" -> R.drawable.ic_provider_bluesky
    "github" -> R.drawable.ic_provider_github
    "google" -> R.drawable.ic_provider_google
    "mastodon" -> R.drawable.ic_provider_mastodon
    "microsoft" -> R.drawable.ic_provider_microsoft
    "facebook" -> R.drawable.ic_provider_facebook
    "x" -> R.drawable.ic_provider_x
    else -> null
}

/** Error banner for auth failures; `suspended` and `signup_disabled` get a heading and
 *  detail, other errors a single line. */
@Composable
private fun AuthErrorBanner(error: org.mochios.android.api.MochiError) {
    val code = when (error) {
        is org.mochios.android.api.MochiError.ForbiddenError -> error.errorCode
        is org.mochios.android.api.MochiError.AuthError -> error.errorCode
        else -> null
    }
    val headingRes = when (code) {
        "suspended" -> R.string.auth_error_suspended_title
        "signup_disabled" -> R.string.auth_error_signup_disabled_title
        else -> null
    }
    val bodyRes = when (code) {
        "suspended" -> R.string.auth_error_suspended_body
        "signup_disabled" -> R.string.auth_error_signup_disabled_body
        else -> null
    }
    if (headingRes != null && bodyRes != null) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.errorContainer)
                .padding(12.dp),
        ) {
            Column {
                Text(
                    text = stringResource(headingRes),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = error.messageOrFallback(stringResource(bodyRes)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    } else {
        Text(
            text = error.userMessage(),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun DividerWithText(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f))
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(12.dp))
        HorizontalDivider(modifier = Modifier.weight(1f))
    }
}
