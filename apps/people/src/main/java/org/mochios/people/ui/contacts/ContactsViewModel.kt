// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.ui.contacts

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.REFRESH_DEBOUNCE
import org.mochios.people.model.Book
import org.mochios.people.model.Contact
import org.mochios.people.repository.PeopleRepository
import javax.inject.Inject

/** How the contacts list is ordered. Mirrors web's name/recent toggle. */
enum class ContactSortBy { NAME, RECENT }

data class ContactsUiState(
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val contacts: List<Contact> = emptyList(),
    /** The people a friend invitation has gone to and not yet been answered. */
    val sent: Set<String> = emptySet(),
    val books: List<Book> = emptyList(),
    val searchQuery: String = "",
    val sortBy: ContactSortBy = ContactSortBy.NAME,
    val error: MochiError? = null,

    // Confirmation dialogs, each holding the contact they act on.
    val unfriending: Contact? = null,
    val deleting: Contact? = null,
    val isMutating: Boolean = false,

    // Address-book dialogs for the book this screen is showing.
    val renamingBook: Book? = null,
    val deletingBook: Book? = null,

    /**
     * Welcome banner: set when `-/welcome` reports unseen, cleared and
     * persisted via `-/welcome/seen` on dismiss.
     */
    val showWelcome: Boolean = false,
)

sealed class ContactsEvent {
    /** Open chat at [link]: a friend's Mochi chat, or a conversation at a messaging address. */
    data class Message(val link: String) : ContactsEvent()

    /** The book this screen was showing has gone; go back to all contacts. */
    object BookDeleted : ContactsEvent()

    /** A friend invitation went; the list shows no sign of it, so the screen says so. */
    object Invited : ContactsEvent()

    /**
     * An action on the list failed, or a refresh of a list already showing:
     * the list stays as it was, so the screen says what went wrong.
     */
    data class Failed(val error: MochiError) : ContactsEvent()
}

/**
 * Filter and order the list the same way the screen shows it: a query matches
 * the user's label or the directory name, and the order is the sort toggle.
 */
fun filterContacts(
    contacts: List<Contact>,
    query: String,
    sortBy: ContactSortBy,
): List<Contact> {
    val search = query.trim()
    val base = if (search.isBlank()) {
        contacts
    } else {
        contacts.filter {
            it.name.contains(search, ignoreCase = true) ||
                it.directory.contains(search, ignoreCase = true)
        }
    }
    return when (sortBy) {
        ContactSortBy.RECENT -> base.sortedByDescending { it.created }
        ContactSortBy.NAME -> base.sortedWith(compareBy(NaturalCompare) { it.name })
    }
}

@HiltViewModel
class ContactsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: PeopleRepository,
) : ViewModel() {

    /** The address book being shown, or empty for every contact. */
    val book: String = savedStateHandle.get<String>("id").orEmpty()

    private val _uiState = MutableStateFlow(ContactsUiState())
    val uiState: StateFlow<ContactsUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<ContactsEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<ContactsEvent> = _events.asSharedFlow()

    init {
        loadContacts()
        loadWelcome()
        viewModelScope.launch {
            repository.contactsChanged.collect { reload() }
        }
    }

    // ---------------- welcome banner ----------------

    private fun loadWelcome() {
        viewModelScope.launch {
            try {
                val welcome = repository.getWelcome()
                if (!welcome.seen) {
                    _uiState.value = _uiState.value.copy(showWelcome = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Welcome is non-essential chrome; failing to fetch it just
                // means we don't show the banner this session.
            }
        }
    }

    fun dismissWelcome() {
        if (!_uiState.value.showWelcome) return
        _uiState.value = _uiState.value.copy(showWelcome = false)
        viewModelScope.launch {
            try {
                repository.markWelcomeSeen()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort persistence; the banner is already hidden locally.
            }
        }
    }

    // ---------------- list ----------------

    fun loadContacts() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val response = repository.listContacts(book.ifBlank { null })
                val contacts = response.contacts
                val sent = response.sent.map { invite -> invite.id }.toSet()
                _uiState.value = _uiState.value.copy(
                    contacts = contacts,
                    sent = sent,
                    isLoading = false,
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
            loadBooks()
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isRefreshing = true)
            try {
                val response = repository.listContacts(book.ifBlank { null })
                val contacts = response.contacts
                val sent = response.sent.map { invite -> invite.id }.toSet()
                _uiState.value = _uiState.value.copy(
                    contacts = contacts,
                    sent = sent,
                    isRefreshing = false,
                    error = null,
                )
            } catch (e: Exception) {
                // The error state stands in for an empty list only; over a
                // list already showing, the failure is said instead.
                val failure = e.toMochiError()
                if (_uiState.value.contacts.isEmpty()) {
                    _uiState.value = _uiState.value.copy(isRefreshing = false, error = failure)
                } else {
                    _uiState.value = _uiState.value.copy(isRefreshing = false)
                    _events.emit(ContactsEvent.Failed(failure))
                }
            }
            loadBooks(fresh = true)
        }
    }

    /** The pending or in-flight [reload]; cancelled when a newer one starts. */
    private var reloadJob: Job? = null

    /**
     * Silent reload behind a mutation made elsewhere. Each call replaces the
     * last and waits [REFRESH_DEBOUNCE] first, so a burst of change signals
     * makes one fetch.
     */
    private fun reload() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            delay(REFRESH_DEBOUNCE)
            try {
                val response = repository.listContacts(book.ifBlank { null })
                val contacts = response.contacts
                val sent = response.sent.map { invite -> invite.id }.toSet()
                _uiState.value = _uiState.value.copy(contacts = contacts, sent = sent)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The screen already shows a list; a failed background reload
                // leaves it as it was rather than replacing it with an error.
            }
            loadBooks()
        }
    }

    private suspend fun loadBooks(fresh: Boolean = false) {
        try {
            // Fetched before the state is read: a copy() argument's receiver
            // is captured before the suspend, so writing it back would undo
            // whatever changed while the books were on their way.
            val books = if (fresh) repository.listBooks() else repository.loadBooks()
            _uiState.value = _uiState.value.copy(books = books)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The books are the drawer's contents, not the screen's: a failed
            // fetch leaves the drawer with "All contacts" alone.
        }
    }

    fun setSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
    }

    fun setSortBy(sortBy: ContactSortBy) {
        _uiState.value = _uiState.value.copy(sortBy = sortBy)
    }

    fun filteredContacts(): List<Contact> = filterContacts(
        _uiState.value.contacts,
        _uiState.value.searchQuery,
        _uiState.value.sortBy,
    )

    // ---------------- contact actions ----------------

    fun messageContact(contact: Contact) {
        val link = messageLink(contact) ?: return
        viewModelScope.launch {
            _events.emit(ContactsEvent.Message(link))
        }
    }

    fun invite(contact: Contact) {
        if (contact.person.isBlank() || contact.friend) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isMutating = true)
            try {
                repository.inviteFriend(contact.person, contact.name)
                _uiState.value = _uiState.value.copy(isMutating = false)
                _events.emit(ContactsEvent.Invited)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isMutating = false)
                _events.emit(ContactsEvent.Failed(e.toMochiError()))
            }
        }
    }

    fun requestUnfriend(contact: Contact) {
        _uiState.value = _uiState.value.copy(unfriending = contact)
    }

    fun cancelUnfriend() {
        _uiState.value = _uiState.value.copy(unfriending = null)
    }

    fun confirmUnfriend() {
        val contact = _uiState.value.unfriending ?: return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isMutating = true)
            try {
                repository.removeFriend(contact.person)
                _uiState.value = _uiState.value.copy(isMutating = false, unfriending = null)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isMutating = false, unfriending = null)
                _events.emit(ContactsEvent.Failed(e.toMochiError()))
            }
        }
    }

    fun requestDelete(contact: Contact) {
        _uiState.value = _uiState.value.copy(deleting = contact)
    }

    fun cancelDelete() {
        _uiState.value = _uiState.value.copy(deleting = null)
    }

    fun confirmDelete() {
        val contact = _uiState.value.deleting ?: return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isMutating = true)
            try {
                repository.deleteContact(contact.id)
                _uiState.value = _uiState.value.copy(
                    isMutating = false,
                    deleting = null,
                    contacts = _uiState.value.contacts.filterNot { it.id == contact.id },
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isMutating = false, deleting = null)
                _events.emit(ContactsEvent.Failed(e.toMochiError()))
            }
        }
    }

    // ---------------- address book actions ----------------

    fun requestRenameBook(target: Book) {
        _uiState.value = _uiState.value.copy(renamingBook = target)
    }

    fun cancelRenameBook() {
        _uiState.value = _uiState.value.copy(renamingBook = null)
    }

    fun confirmRenameBook(name: String) {
        val target = _uiState.value.renamingBook ?: return
        if (name.isBlank()) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isMutating = true)
            try {
                repository.renameBook(target.id, name.trim())
                _uiState.value = _uiState.value.copy(isMutating = false, renamingBook = null)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isMutating = false, renamingBook = null)
                _events.emit(ContactsEvent.Failed(e.toMochiError()))
            }
        }
    }

    fun requestDeleteBook(target: Book) {
        _uiState.value = _uiState.value.copy(deletingBook = target)
    }

    fun cancelDeleteBook() {
        _uiState.value = _uiState.value.copy(deletingBook = null)
    }

    fun confirmDeleteBook() {
        val target = _uiState.value.deletingBook ?: return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isMutating = true)
            try {
                repository.deleteBook(target.id)
                _uiState.value = _uiState.value.copy(isMutating = false, deletingBook = null)
                if (target.id == book) _events.emit(ContactsEvent.BookDeleted)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isMutating = false, deletingBook = null)
                _events.emit(ContactsEvent.Failed(e.toMochiError()))
            }
        }
    }
}

/**
 * The chat a contact's Message opens: a friend is messaged on Mochi, anyone
 * else at the messaging address chat can reach, through the account that
 * reaches it; null where there is neither.
 */
internal fun messageLink(contact: Contact): String? {
    if (contact.friend && contact.person.isNotBlank()) return "chat/new?friend=${Uri.encode(contact.person)}"
    val message = contact.message ?: return null
    return "chat/new?account=${Uri.encode(message.account)}&address=${Uri.encode(message.address)}&name=${Uri.encode(contact.name)}"
}
