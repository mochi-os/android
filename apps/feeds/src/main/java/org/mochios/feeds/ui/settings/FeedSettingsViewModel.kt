// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.model.AccessRule
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.SEARCH_DEBOUNCE
import org.mochios.feeds.R
import org.mochios.feeds.model.Feed
import org.mochios.feeds.model.Group
import org.mochios.feeds.model.Imported
import org.mochios.feeds.model.Member
import org.mochios.feeds.model.Permissions
import org.mochios.feeds.model.PublishAccount
import org.mochios.feeds.model.Source
import org.mochios.feeds.model.User
import org.mochios.feeds.model.WaitingServer
import org.mochios.feeds.repository.FeedsRepository
import org.mochios.feeds.repository.PermissionRequiredException
import javax.inject.Inject

@HiltViewModel
class FeedSettingsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: FeedsRepository,
    private val sessionManager: SessionManager
) : ViewModel() {

    val feedId: String = savedStateHandle.get<String>("feedId") ?: ""

    /** In-flight user search, cancelled by the next keystroke. */
    private var userSearchJob: Job? = null

    // General tab
    private val _feedInfo = MutableStateFlow<Feed?>(null)
    val feedInfo: StateFlow<Feed?> = _feedInfo.asStateFlow()

    // The viewer's permissions on this feed. `manage` true means an owner/admin
    // view (Settings + Access tabs); false means a plain subscriber view.
    private val _permissions = MutableStateFlow(Permissions())
    val permissions: StateFlow<Permissions> = _permissions.asStateFlow()

    private val _feedName = MutableStateFlow("")
    val feedName: StateFlow<String> = _feedName.asStateFlow()



    // Sources tab
    private val _sources = MutableStateFlow<List<Source>>(emptyList())
    val sources: StateFlow<List<Source>> = _sources.asStateFlow()

    // The servers people of the feed's imports wait on, until the user lets
    // the app read them, and what allowing one added.
    private val _waiting = MutableStateFlow<List<WaitingServer>>(emptyList())
    val waiting: StateFlow<List<WaitingServer>> = _waiting.asStateFlow()

    private val _allowed = MutableStateFlow<Imported?>(null)
    val allowed: StateFlow<Imported?> = _allowed.asStateFlow()

    private val _isLoadingSources = MutableStateFlow(false)
    val isLoadingSources: StateFlow<Boolean> = _isLoadingSources.asStateFlow()

    // After addSource: if the server returned a suggested credibility, this
    // holds the id+score so the UI can show a confirm dialog. Cleared once
    // the user accepts or dismisses.
    private val _suggestedCredibility = MutableStateFlow<SuggestedCredibility?>(null)
    val suggestedCredibility: StateFlow<SuggestedCredibility?> = _suggestedCredibility.asStateFlow()

    // When addSource hits a `permission_required` 403, this holds the resolved
    // permission name plus the details needed to grant it and retry the add.
    // Cleared once the user allows or denies.
    private val _pendingPermission = MutableStateFlow<PendingPermission?>(null)
    val pendingPermission: StateFlow<PendingPermission?> = _pendingPermission.asStateFlow()

    // A failed addSource surfaces inline in the add dialog's URL field rather
    // than the screen snackbar, so the user can fix the URL and retry without
    // losing the dialog. Cleared when the field is edited or the dialog closes.
    private val _addSourceError = MutableStateFlow<MochiError?>(null)
    val addSourceError: StateFlow<MochiError?> = _addSourceError.asStateFlow()

    // True while a source request is in flight: the dialog that sent it stays
    // open with its button spinning until the server answers, and closes only
    // on success, so a failure keeps what the user entered.
    private val _isAddingSource = MutableStateFlow(false)
    val isAddingSource: StateFlow<Boolean> = _isAddingSource.asStateFlow()

    private val _isSavingSource = MutableStateFlow(false)
    val isSavingSource: StateFlow<Boolean> = _isSavingSource.asStateFlow()

    /**
     * The owner's accounts on other networks, for the kinds of source read
     * through one: the feed's publish accounts for an account's timeline or
     * posts, the hosted fediverse accounts a person is followed through, and
     * the Bluesky accounts a custom feed or list is read through.
     */
    private val _publishAccounts = MutableStateFlow<List<PublishAccount>>(emptyList())
    val publishAccounts: StateFlow<List<PublishAccount>> = _publishAccounts.asStateFlow()

    private val _networkAccounts = MutableStateFlow<List<PublishAccount>>(emptyList())
    val networkAccounts: StateFlow<List<PublishAccount>> = _networkAccounts.asStateFlow()

    /** What the last follow-list import brought in, for the screen to say. */
    private val _imported = MutableStateFlow<Imported?>(null)
    val imported: StateFlow<Imported?> = _imported.asStateFlow()

    private val _isImporting = MutableStateFlow(false)
    val isImporting: StateFlow<Boolean> = _isImporting.asStateFlow()

    // The same for deleting the feed and unsubscribing from it; success leaves
    // the settings screen, which takes the confirmation with it.
    private val _isDeletingFeed = MutableStateFlow(false)
    val isDeletingFeed: StateFlow<Boolean> = _isDeletingFeed.asStateFlow()

    private val _isUnsubscribing = MutableStateFlow(false)
    val isUnsubscribing: StateFlow<Boolean> = _isUnsubscribing.asStateFlow()

    // Access tab
    private val _accessRules = MutableStateFlow<List<AccessRule>>(emptyList())
    val accessRules: StateFlow<List<AccessRule>> = _accessRules.asStateFlow()

    private val _isLoadingAccess = MutableStateFlow(false)
    val isLoadingAccess: StateFlow<Boolean> = _isLoadingAccess.asStateFlow()

    // AI tab
    private val _aiMode = MutableStateFlow("")
    val aiMode: StateFlow<String> = _aiMode.asStateFlow()

    private val _aiAccount = MutableStateFlow("")
    val aiAccount: StateFlow<String> = _aiAccount.asStateFlow()

    private val _aiAccounts = MutableStateFlow<List<org.mochios.android.model.Account>>(emptyList())
    val aiAccounts: StateFlow<List<org.mochios.android.model.Account>> = _aiAccounts.asStateFlow()

    // Custom prompt overrides keyed by type — empty when the feed uses the
    // server default for that prompt.
    private val _aiOverrides = MutableStateFlow<Map<String, String>>(emptyMap())
    val aiOverrides: StateFlow<Map<String, String>> = _aiOverrides.asStateFlow()

    private val _aiDefaults = MutableStateFlow<Map<String, String>>(emptyMap())
    val aiDefaults: StateFlow<Map<String, String>> = _aiDefaults.asStateFlow()

    // Common
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<MochiError?>(null)
    val error: StateFlow<MochiError?> = _error.asStateFlow()

    /** Why the feed could not be read, shown in place of the settings with a
     *  retry; null once it is. */
    private val _loadError = MutableStateFlow<MochiError?>(null)
    val loadError: StateFlow<MochiError?> = _loadError.asStateFlow()

    /** Snackbar message resource — screens render via stringResource. */
    private val _actionMessage = MutableStateFlow<Int?>(null)
    val actionMessage: StateFlow<Int?> = _actionMessage.asStateFlow()

    // User search for access control
    private val _userSearchResults = MutableStateFlow<List<User>>(emptyList())
    val userSearchResults: StateFlow<List<User>> = _userSearchResults.asStateFlow()

    // Groups for access control
    private val _groups = MutableStateFlow<List<Group>>(emptyList())
    val groups: StateFlow<List<Group>> = _groups.asStateFlow()
    private val _isLoadingGroups = MutableStateFlow(false)
    val isLoadingGroups: StateFlow<Boolean> = _isLoadingGroups.asStateFlow()
    private val _groupsError = MutableStateFlow<MochiError?>(null)
    val groupsError: StateFlow<MochiError?> = _groupsError.asStateFlow()

    // Members tab
    private val _members = MutableStateFlow<List<Member>>(emptyList())
    val members: StateFlow<List<Member>> = _members.asStateFlow()

    init {
        loadFeedInfo()
    }

    fun loadFeedInfo() {
        viewModelScope.launch {
            _isLoading.value = true
            _loadError.value = null
            try {
                val info = repository.getFeedInfo(feedId)
                if (info.permissions.manage) {
                    _aiAccounts.value = repository.listAiAccounts()
                        .sortedWith(compareBy(NaturalCompare) { it.label })
                }
                _feedInfo.value = info.feed
                _permissions.value = info.permissions
                _feedName.value = info.feed.name
                _aiMode.value = info.feed.aiMode ?: ""
                _aiAccount.value = info.feed.aiAccount
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _loadError.value = e.toMochiError()
            } finally {
                _isLoading.value = false
            }
        }
    }

    // --- General ---

    fun setFeedName(name: String) {
        _feedName.value = name
    }

    private val _savingPrivacy = MutableStateFlow(false)
    val savingPrivacy: StateFlow<Boolean> = _savingPrivacy.asStateFlow()

    /**
     * Make the feed public or private: only a public feed is listed in the
     * directory, viewed by anyone, and published to other networks.
     */
    fun setPrivacy(public: Boolean) {
        val privacy = if (public) "public" else "private"
        viewModelScope.launch {
            _savingPrivacy.value = true
            try {
                repository.setPrivacy(feedId, privacy)
                _feedInfo.value = _feedInfo.value?.copy(privacy = privacy)
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            } finally {
                _savingPrivacy.value = false
            }
        }
    }

    fun saveFeedName() {
        val name = _feedName.value.trim()
        if (name.isEmpty()) return
        viewModelScope.launch {
            try {
                repository.renameFeed(feedId, name)
                _actionMessage.value = R.string.feeds_settings_feed_renamed
                _feedInfo.value = _feedInfo.value?.copy(name = name)
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            }
        }
    }

    /**
     * Canonical entity id for endpoints that reject a fingerprint; [feedId] is
     * usually one.
     */
    private fun entityId(): String {
        val info = _feedInfo.value ?: return feedId
        return info.id.ifEmpty { info.fingerprint.ifEmpty { feedId } }
    }

    fun deleteFeed(onSuccess: () -> Unit) {
        if (_isDeletingFeed.value) return
        _isDeletingFeed.value = true
        viewModelScope.launch {
            try {
                repository.deleteFeed(entityId())
                onSuccess()
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            } finally {
                _isDeletingFeed.value = false
            }
        }
    }

    /** Unsubscribe the viewer from this feed, then leave the settings screen. */
    fun unsubscribe(onSuccess: () -> Unit) {
        if (_isUnsubscribing.value) return
        _isUnsubscribing.value = true
        viewModelScope.launch {
            try {
                repository.unsubscribeFeed(entityId())
                onSuccess()
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            } finally {
                _isUnsubscribing.value = false
            }
        }
    }



    // --- Banner ---

    /**
     * Persist [text] as the feed's banner. The current value comes from the feed
     * information load, so there is no separate banner fetch.
     */
    fun saveBanner(text: String) {
        viewModelScope.launch {
            try {
                repository.setBanner(feedId, text)
                _feedInfo.value = _feedInfo.value?.copy(banner = text)
                _actionMessage.value = R.string.feeds_settings_banner_saved
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            }
        }
    }

    // --- Sources ---

    fun loadSources() {
        viewModelScope.launch {
            _isLoadingSources.value = true
            try {
                // Server returns sources in insertion order. Sort
                // case-insensitively by name for the UI, matching the web
                // sources page which sorts with naturalCompare.
                val list = repository.getSourceList(feedId)
                _sources.value = list.sources
                    .sortedWith(compareBy(NaturalCompare) { it.name.ifBlank { it.url } })
                _waiting.value = list.waiting.sortedWith(compareBy(NaturalCompare) { it.server })
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            } finally {
                _isLoadingSources.value = false
            }
        }
    }

    /** The accounts the add-source dialog offers, read once the sources show. */
    fun loadSourceAccounts() {
        viewModelScope.launch {
            try {
                _networkAccounts.value = repository.networkAccounts()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Without them the dialog offers no choice of account.
            }
            try {
                _publishAccounts.value = repository.getPublish(feedId).accounts
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A feed that publishes nowhere still adds every other source.
            }
        }
    }

    /** Follow everyone in a Mastodon export of follows (following_accounts.csv), as sources. */
    fun importFollows(text: String) {
        if (_isImporting.value) return
        _isImporting.value = true
        viewModelScope.launch {
            try {
                val answer = repository.importFollows(feedId, text)
                _imported.value = answer
                loadSources()
                // People on a server the app may not read yet: the user is
                // asked for each server now.
                asker.ask(answer.waiting.map { it.server })
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            } finally {
                _isImporting.value = false
            }
        }
    }

    fun clearImported() {
        _imported.value = null
    }

    // The servers people of the feed's imports wait on, asked for one at a
    // time: after an import, and from the Sources list's Allow.
    private val asker = WaitingAsker(
        viewModelScope, repository, feedId,
        added = { answer ->
            _allowed.value = answer
            loadSources()
        },
        failed = { e -> _error.value = e.toMochiError() },
    )
    val waitingPermission: StateFlow<PendingPermission?> = asker.pending

    /** Whether the people an import left waiting are being added, after the import itself. */
    val addingWaiting: StateFlow<Boolean> = asker.working

    /** Add the people who waited on a server, asking the user for it first. */
    fun allowWaiting(server: String) = asker.ask(listOf(server))

    fun allowWaitingPermission() = asker.allow()

    fun denyWaitingPermission() = asker.decline()

    fun clearAllowed() {
        _allowed.value = null
    }

    fun addSource(url: String, type: String, account: String? = null, onSuccess: () -> Unit = {}) {
        if (_isAddingSource.value) return
        _isAddingSource.value = true
        viewModelScope.launch {
            _addSourceError.value = null
            try {
                val result = repository.addSource(feedId, url, type, account)
                _actionMessage.value = R.string.feeds_settings_source_added
                onSuccess()
                loadSources()
                val suggested = result.suggestedCredibility
                if (suggested != null && result.source.id.isNotEmpty()) {
                    _suggestedCredibility.value = SuggestedCredibility(
                        sourceId = result.source.id,
                        suggested = suggested
                    )
                }
            } catch (e: PermissionRequiredException) {
                // Not a failure to surface — the add can succeed once the app is
                // granted the permission. Resolve its human name and stash the
                // retry details for the approval dialog.
                retrySuccess = onSuccess
                handlePermissionRequired(e, url, type, account)
            } catch (e: Exception) {
                // Surface inline in the add dialog rather than the snackbar so
                // the user can correct the URL and retry.
                _addSourceError.value = e.toMochiError()
            } finally {
                _isAddingSource.value = false
            }
        }
    }

    /** Clear the inline add-source error (on field edit or dialog dismiss). */
    fun clearAddSourceError() {
        _addSourceError.value = null
    }

    private suspend fun handlePermissionRequired(
        error: PermissionRequiredException,
        url: String,
        type: String,
        account: String?,
    ) {
        // Ask only for a permission the server can name: a failed lookup is
        // reported in the add dialog as the lookup's failure, never shown as
        // the code.
        val name = try {
            repository.permissionName(error.permission)
        } catch (lookup: CancellationException) {
            throw lookup
        } catch (lookup: Exception) {
            _addSourceError.value = lookup.toMochiError()
            return
        }
        _pendingPermission.value = PendingPermission(
            app = error.app,
            permission = error.permission,
            name = name,
            retryUrl = url,
            retryType = type,
            retryAccount = account,
        )
    }

    // What the add that needed the permission does once it succeeds: the Add
    // dialog stays open under the prompt and is closed by it.
    private var retrySuccess: () -> Unit = {}

    /**
     * Grant the pending permission, then retry the source add that triggered
     * it. A refusal shows in the Add dialog, which is still open with what was
     * typed.
     */
    fun allowPendingPermission() {
        val pending = _pendingPermission.value ?: return
        val success = retrySuccess
        _pendingPermission.value = null
        viewModelScope.launch {
            try {
                repository.grantPermission(pending.app, pending.permission)
                addSource(pending.retryUrl, pending.retryType, pending.retryAccount, success)
            } catch (e: Exception) {
                _addSourceError.value = e.toMochiError()
            }
        }
    }

    /** Leave the add as it was: the Add dialog keeps what was typed. */
    fun denyPendingPermission() {
        _pendingPermission.value = null
    }

    /** Save the suggested score; the dialog closes once the save answers. */
    fun acceptSuggestedCredibility() {
        val pending = _suggestedCredibility.value ?: return
        if (_isSavingSource.value) return
        _isSavingSource.value = true
        viewModelScope.launch {
            try {
                repository.editSource(feedId, pending.sourceId, credibility = pending.suggested)
                loadSources()
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            } finally {
                _suggestedCredibility.value = null
                _isSavingSource.value = false
            }
        }
    }

    fun dismissSuggestedCredibility() {
        _suggestedCredibility.value = null
    }

    fun editSource(
        id: String,
        name: String?,
        credibility: Int?,
        transform: String?,
        onSuccess: () -> Unit
    ) {
        if (_isSavingSource.value) return
        _isSavingSource.value = true
        viewModelScope.launch {
            try {
                repository.editSource(feedId, id, name, credibility, transform)
                _actionMessage.value = R.string.feeds_settings_source_updated
                onSuccess()
                loadSources()
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            } finally {
                _isSavingSource.value = false
            }
        }
    }

    fun removeSource(id: String, deletePosts: Boolean, onSuccess: () -> Unit) {
        if (_isSavingSource.value) return
        _isSavingSource.value = true
        viewModelScope.launch {
            try {
                repository.removeSource(feedId, id, deletePosts)
                _actionMessage.value = R.string.feeds_settings_source_removed
                onSuccess()
                loadSources()
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            } finally {
                _isSavingSource.value = false
            }
        }
    }

    fun followSource(source: String) {
        viewModelScope.launch {
            try {
                repository.followSource(feedId, source)
                loadSources()
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            }
        }
    }

    fun pollSource(source: String) {
        viewModelScope.launch {
            try {
                repository.pollSource(feedId, source)
                _actionMessage.value = R.string.feeds_settings_source_polling
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            }
        }
    }

    // --- Access ---

    // The access API is keyed by the feed's entity id (the `id` field), not the
    // fingerprint used for routing. Falls back to the routing id until the feed
    // info has loaded.
    private fun accessFeedId(): String {
        val info = _feedInfo.value
        return if (info != null && info.id.isNotEmpty()) info.id else feedId
    }

    // Collapse a subject's rules to the single one to display: the highest
    // operation it is granted (grant == 1). If nothing is granted, surface a
    // "no access" row so the subject is still listed.
    private fun deriveAccessRule(group: List<AccessRule>): AccessRule {
        val granted = group
            .filter { rule -> rule.grant == 1 }
            .maxByOrNull { rule -> operationRank(rule.operation) }
        if (granted != null) return granted
        val base = group.maxByOrNull { rule -> rule.created } ?: group.first()
        return base.copy(operation = "none", grant = 0)
    }

    private fun operationRank(operation: String): Int = when (operation) {
        "*", "manage" -> 5
        "comment" -> 4
        "react" -> 3
        "view" -> 2
        "none" -> 1
        else -> 0
    }

    fun loadAccessRules() {
        viewModelScope.launch {
            _isLoadingAccess.value = true
            try {
                // A subject can carry multiple rules; its effective level is the
                // highest operation it is *granted* (grant == 1). With nothing
                // granted, the subject has no access.
                _accessRules.value = repository.getAccessRules(accessFeedId())
                    .groupBy { rule -> rule.subject }
                    .values
                    .map { group -> deriveAccessRule(group) }
                    .sortedWith(compareBy(NaturalCompare) { rule -> rule.name ?: rule.subject })
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            } finally {
                _isLoadingAccess.value = false
            }
        }
    }

    /** [onDone] reports whether the grant succeeded, so the add dialog can close or stay. */
    fun setAccess(subject: String, level: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.setAccess(accessFeedId(), subject, level)
                onDone(true)
                _actionMessage.value = R.string.feeds_settings_access_updated
                loadAccessRules()
            } catch (e: Exception) {
                onDone(false)
                _error.value = e.toMochiError()
            }
        }
    }

    /** [onDone] reports whether the revoke succeeded, so its confirmation can close or stay. */
    fun revokeAccess(subject: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.revokeAccess(accessFeedId(), subject)
                onDone(true)
                _actionMessage.value = R.string.feeds_settings_access_revoked
                loadAccessRules()
            } catch (e: Exception) {
                onDone(false)
                _error.value = e.toMochiError()
            }
        }
    }

    fun searchUsers(query: String) {
        // Each keystroke replaces the last: without this a typed name is one
        // request per letter, and a slow early response can land after a later
        // one and overwrite the newer results.
        userSearchJob?.cancel()
        // Below two characters there's nothing to search — clear any prior
        // results so an emptied field doesn't keep showing stale matches.
        if (query.length < 2) {
            _userSearchResults.value = emptyList()
            return
        }
        userSearchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE)
            try {
                val results = repository.searchUsers(query)
                _userSearchResults.value = results
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _userSearchResults.value = emptyList()
            }
        }
    }

    fun loadGroups() {
        // Loading at once, so the dialog never says there are no groups
        // before the answer.
        _isLoadingGroups.value = true
        _groupsError.value = null
        viewModelScope.launch {
            try {
                _groups.value = repository.getGroups()
                    .sortedWith(compareBy(NaturalCompare) { it.name })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _groups.value = emptyList()
                _groupsError.value = e.toMochiError()
            } finally {
                _isLoadingGroups.value = false
            }
        }
    }

    // --- Members ---

    fun loadMembers() {
        viewModelScope.launch {
            try {
                _members.value = repository.getMembers(feedId)
                    .sortedWith(compareBy(NaturalCompare) { it.name })
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            }
        }
    }

    /** Remove a subscriber; [onDone] says whether the server took it, so the
     *  confirmation can close or stay. */
    fun removeMember(memberEntityId: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.removeMember(feedId, memberEntityId)
                _actionMessage.value = R.string.feeds_settings_member_removed
                onDone(true)
                loadMembers()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = e.toMochiError()
                onDone(false)
            }
        }
    }

    // The "No access" level offered on the row: a deny on every level, and the
    // server drops the subscription with it. [onDone] as for removeMember.
    fun blockMember(memberEntityId: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.setAccess(accessFeedId(), memberEntityId, "none")
                _actionMessage.value = R.string.feeds_settings_member_blocked
                onDone(true)
                loadMembers()
                loadAccessRules()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = e.toMochiError()
                onDone(false)
            }
        }
    }

    // --- AI ---

    /** The feed's AI mode; it shows on the tap and goes back, with the
     *  error, if the server refuses, unless a later tap has moved it since. */
    fun setAiMode(mode: String) {
        val before = _aiMode.value
        _aiMode.value = mode
        viewModelScope.launch {
            try {
                repository.setAiSettings(feedId, mode, _aiAccount.value)
                _actionMessage.value = R.string.feeds_settings_ai_mode_updated
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_aiMode.value == mode) _aiMode.value = before
                _error.value = e.toMochiError()
            }
        }
    }

    /** The feed's AI account, shown and put back as [setAiMode] does. */
    fun setAiAccount(accountId: String) {
        val before = _aiAccount.value
        _aiAccount.value = accountId
        viewModelScope.launch {
            try {
                repository.setAiSettings(feedId, _aiMode.value, accountId)
                _actionMessage.value = R.string.feeds_settings_ai_account_updated
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_aiAccount.value == accountId) _aiAccount.value = before
                _error.value = e.toMochiError()
            }
        }
    }

    fun loadAiPrompts() {
        viewModelScope.launch {
            try {
                val (defaults, overrides) = repository.getAiPrompts(feedId)
                _aiDefaults.value = defaults
                _aiOverrides.value = overrides
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            }
        }
    }

    /** Persist [prompt] as the custom override for [type]. */
    fun saveAiPrompt(type: String, prompt: String) {
        viewModelScope.launch {
            try {
                repository.setAiPrompt(feedId, type, prompt)
                _aiOverrides.value += (type to prompt)
                _actionMessage.value = R.string.feeds_settings_prompt_saved
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            }
        }
    }

    /** Clear the custom override for [type] (server falls back to the default). */
    fun resetAiPrompt(type: String) {
        viewModelScope.launch {
            try {
                repository.setAiPrompt(feedId, type, "")
                _aiOverrides.value -= type
                _actionMessage.value = R.string.feeds_settings_prompt_reset
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = e.toMochiError()
            }
        }
    }

    fun clearError() {
        _error.value = null
    }

    fun clearActionMessage() {
        _actionMessage.value = null
    }
}

data class SuggestedCredibility(
    val sourceId: String,
    val suggested: Int
)

/**
 * A `permission_required` prompt raised while adding a source;
 * [retryUrl]/[retryType] replay the add once granted.
 */
data class PendingPermission(
    val app: String,
    val permission: String,
    val name: String,
    val retryUrl: String,
    val retryType: String,
    val retryAccount: String? = null,
    /** The server people waited on, when the grant is for adding them. */
    val retryServer: String? = null,
)
