// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars.navigation

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import androidx.navigation.navDeepLink
import org.mochios.calendars.R
import org.mochios.calendars.model.Calendar
import org.mochios.calendars.model.Instance
import org.mochios.calendars.ui.calendar.CalendarScreen
import org.mochios.calendars.ui.components.CalendarAction
import org.mochios.calendars.ui.devices.ConnectDeviceScreen
import org.mochios.calendars.ui.dialogs.CreateCalendarScreen
import org.mochios.calendars.ui.dialogs.SubscribeCalendarScreen
import org.mochios.calendars.ui.editor.EventEditScreen
import org.mochios.calendars.ui.preferences.PreferencesScreen
import org.mochios.calendars.ui.settings.CalendarSettingsScreen
import org.mochios.android.util.segment
import java.net.URLDecoder
import java.time.LocalDate
import java.net.URLEncoder

/**
 * A reminder's link: the event, its occurrence's start, epoch seconds, and
 * the day it falls on in the user's zone, null on an older link.
 */
data class Reminder(val event: String, val occurrence: Long, val date: LocalDate?) {
    /** As the back-stack entry carries it. */
    fun flag(): String = "$event $occurrence ${date ?: ""}".trim()

    companion object {
        /** The reminder a [flag] names, null for none. */
        fun of(flag: String): Reminder? {
            val parts = flag.split(' ')
            val event = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return null
            return Reminder(
                event,
                parts.getOrNull(1)?.toLongOrNull() ?: 0,
                parts.getOrNull(2)?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
            )
        }
    }
}

object CalendarsApp {
    /** The one screen: the drawer, the toolbar and whichever view was last open. */
    const val HOME = "calendars/views"

    const val CREATE = "calendars/create"

    /** The settings app's system settings, as a link the app routes. */
    const val SYSTEM_SETTINGS = "settings/system/settings"
    const val SUBSCRIBE = "calendars/subscribe"
    const val DEVICES = "calendars/devices"
    const val PREFERENCES = "calendars/preferences"

    /** One calendar's settings: its name, its colour and its address. */
    const val CALENDAR_SETTINGS = "calendars/calendar/{calendar}/settings"
    // The two editor routes sit on separate paths rather than one path with
    // "new" as an id: a single pattern would match both and the nav graph
    // would have to pick between them.
    // The new-event route also opens a copy: `source` is `occurrence` for an
    // occurrence the editor cannot load, whose fields the route carries
    // itself, and blank for a blank form.
    const val EVENT_NEW = "calendars/events/new?start={start}&source={source}" +
        "&finish={finish}&allday={allday}&date={date}" +
        "&summary={summary}&location={location}&description={description}&zones={zones}" +
        "&calendar={calendar}"
    const val EVENT_EDIT = "calendars/events/edit/{event}?occurrence={occurrence}&reading={reading}&date={date}" +
        "&override={override}&listed={listed}"

    /** The flag it carries once the editor deleted something, which it offers to undo. */
    const val DELETED = "deleted"

    /**
     * What it carries once a screen above it did something it says: the
     * editor saved an event, [CREATED] or [CHANGED], or a calendar was made,
     * [CALENDAR], subscribed to, [SUBSCRIBED], or linked, [LINKED].
     */
    const val SAVED = "saved"
    const val CREATED = "created"
    const val CHANGED = "changed"
    const val CALENDAR = "calendar"
    const val SUBSCRIBED = "subscribed"
    const val LINKED = "linked"
    const val RENAMED = "renamed"
    const val RECOLOURED = "recoloured"

    /**
     * Tells the calendar beneath the editor, when there is one, that an event
     * was saved, which it says. An editor opened from a reminder has none.
     */
    fun saved(navController: NavController, created: Boolean) = told(navController, if (created) CREATED else CHANGED)

    /** Leaves [flag] on the calendar beneath, when there is one, for it to say. */
    fun told(navController: NavController, flag: String) {
        runCatching { navController.getBackStackEntry(HOME) }.getOrNull()
            ?.savedStateHandle?.set(SAVED, flag)
    }

    /** What the calendar says for a [SAVED] flag, as the web's toast does; null for none. */
    fun said(flag: String): Int? = when (flag) {
        CREATED -> R.string.calendars_event_created
        CHANGED -> R.string.calendars_event_saved
        CALENDAR -> R.string.calendars_created
        SUBSCRIBED -> R.string.calendars_subscribed
        LINKED -> R.string.calendars_linked
        RENAMED -> R.string.calendars_renamed
        RECOLOURED -> R.string.calendars_colour_saved
        PREFERENCES -> R.string.calendars_preferences_saved
        else -> null
    }

    /** The settings of [calendar]; null for an id no path segment can carry. */
    fun settings(calendar: String): String? = segment(calendar)?.let { part -> "calendars/calendar/$part/settings" }

    /**
     * What the calendar screen's back-stack entry carries when a calendar's
     * Settings screen asks it to import into, export or delete that calendar:
     * the action and the calendar, as "<action>:<calendar>".
     */
    const val ACTION = "action"

    /** Hands [action] on [calendar] to the calendar screen beneath, which carries it out. */
    fun act(navController: NavController, action: CalendarAction, calendar: String) {
        runCatching { navController.getBackStackEntry(HOME) }.getOrNull()
            ?.savedStateHandle?.set(ACTION, "${action.name}:$calendar")
    }

    /** The action and calendar an [ACTION] flag names; null for none or one this version does not know. */
    fun action(flag: String): Pair<CalendarAction, String>? {
        val name = flag.substringBefore(":", "")
        val calendar = flag.substringAfter(":", "")
        val action = CalendarAction.entries.firstOrNull { it.name == name } ?: return null
        return if (calendar.isEmpty()) null else action to calendar
    }

    /**
     * A new event, optionally starting at a moment the user picked out of a
     * grid. [allday] is what the tap chose, timed or all day, and null when
     * nothing did - the screen's own "new event" action - which lets the
     * editor start as the last new event was. [finish] is the end of a span
     * marked out across empty grid, and null for a tap, which takes the
     * default length. [calendar] is the one viewed on its own, which the
     * event lands in when it can be written to.
     */
    fun newEvent(start: Long = 0, allday: Boolean? = null, finish: Long? = null, calendar: String? = null): String =
        "calendars/events/new?start=$start" + (allday?.let { "&allday=${if (it) 1 else 0}" } ?: "") +
            (finish?.let { "&finish=$it" } ?: "") + (calendar?.let { "&calendar=${encoded(it)}" } ?: "")

    /**
     * An event's editor. [occurrence] is the occurrence the user opened, epoch
     * seconds, as the server lists it, which "This event" detaches; 0 for one
     * that does not repeat. [reading] is the reading the listing gives the
     * occurrence where its zone skips it ([Instance.reading]), which the
     * editor opens it at, and [date] the date it gives an all-day one
     * ([Instance.date]), which the editor names it by. Null for an id no
     * path segment can carry.
     */
    fun event(
        event: String,
        occurrence: Long = 0,
        reading: String? = null,
        date: String? = null,
        override: Long? = null,
        listed: Long? = null,
    ): String? = segment(event)?.let { part ->
        "calendars/events/edit/$part?occurrence=$occurrence" +
            (reading?.takeIf { it.isNotBlank() }?.let { "&reading=${encoded(it)}" } ?: "") +
            (date?.takeIf { it.isNotBlank() }?.let { "&date=${encoded(it)}" } ?: "") +
            (if (override != null && listed != null) "&override=$override&listed=$listed" else "")
    }

    /**
     * The editor on the occurrence [instance] is: of a series, the occurrence
     * of it an override replaces, wherever it was moved, and the reading and
     * the date the listing gives it, which an override's own start, or its
     * own date where it was moved off the occurrence's, does not have. An
     * occurrence an override for this and future occurrences governs also
     * names that override and where the listing places the occurrence, which
     * the editor opens it from ([Instance.governor]): an all-day one by the
     * UTC midnight of its date, as the form holds a day.
     */
    fun event(instance: Instance): String? =
        if (instance.recurring) {
            val governor = instance.governor
            val listed = when {
                governor == null -> null
                instance.allday -> instance.date?.let { day ->
                    runCatching { java.time.LocalDate.parse(day).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond() }.getOrNull()
                }
                else -> instance.start
            }
            event(
                instance.event,
                instance.occurrence,
                instance.reading.takeIf { !instance.exception },
                instance.date.takeIf { instance.allday && instance.occurrence == instance.start },
                governor,
                listed,
            )
        } else {
            event(instance.event)
        }

    /**
     * What a notification's link names, or null when it names no event. A
     * reminder links to `/calendars/?view=day&date=...&event=...&occurrence=...`;
     * an older link carried the event and occurrence as path segments and no
     * day. [path] and [query] are the link's two halves, without the leading
     * slash or `?`.
     */
    fun linked(path: String, query: String): Reminder? {
        val fields = query.split('&').mapNotNull { pair ->
            val parts = pair.split('=', limit = 2)
            if (parts.size == 2) parts[0] to URLDecoder.decode(parts[1], "UTF-8") else null
        }.toMap()
        val segments = path.trim('/').split('/')
        val event = fields["event"]?.takeIf { it.isNotBlank() }
            ?: segments.getOrNull(1)?.takeIf { it.isNotBlank() && it != "views" }
            ?: return null
        val occurrence = (fields["occurrence"] ?: segments.getOrNull(2))?.toLongOrNull() ?: 0
        val date = fields["date"]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        return Reminder(event, occurrence, date)
    }

    /** The flag the calendar screen's back-stack entry carries for a reminder's link to open. */
    const val REMINDER = "reminder"

    /** The flag it carries for a calendar to show on its own, as a shortcut to it opens. */
    const val SOLE = "sole"

    /**
     * The calendar a link to one calendar's own view names, as a shortcut to
     * it on the home screen opens `/calendars/calendar/<id>`; null for any
     * other link. [path] is the link's path without the leading slash.
     */
    fun sole(path: String): String? {
        val calendar = path.trim('/').split('/').getOrNull(2)?.takeIf { it.isNotBlank() } ?: return null
        return calendar.takeIf { path.trim('/') == "calendars/" + Calendar.path(calendar) }
    }

    /** Hands [calendar] to the calendar beneath, which shows it on its own. */
    fun alone(navController: NavController, calendar: String) {
        runCatching { navController.getBackStackEntry(HOME) }.getOrNull()
            ?.savedStateHandle?.set(SOLE, calendar)
    }

    /**
     * Hands a reminder's link to the calendar beneath, which opens it as the
     * web does: the day it falls on, its calendar shown, and the occurrence
     * opened as a tap on it would.
     */
    fun remind(navController: NavController, reminder: Reminder) {
        runCatching { navController.getBackStackEntry(HOME) }.getOrNull()
            ?.savedStateHandle?.set(REMINDER, reminder.flag())
    }

    /**
     * The editor on a copy of an occurrence the editor cannot load - a
     * subscription's or a birthday - as a new event. The route carries the
     * occurrence itself: its ends, its date when all day, its title,
     * location and description, and the zones its ends were written in,
     * start then finish.
     */
    fun copyOccurrence(instance: Instance): String =
        "calendars/events/new?source=occurrence&start=${instance.start}&finish=${instance.finish}" +
            "&allday=${if (instance.allday) 1 else 0}&date=${encoded(instance.date.orEmpty())}" +
            "&summary=${encoded(instance.summary)}&location=${encoded(instance.location)}" +
            "&description=${encoded(instance.description)}" +
            "&zones=${encoded(instance.zone?.start.orEmpty() + "," + instance.zone?.finish.orEmpty())}"

    /** A value as a query parameter, with a space as `%20`, which the route reads back as one. */
    private fun encoded(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}

fun NavGraphBuilder.calendarsNavGraph(
    navController: NavController,
    onOpenNotifications: () -> Unit,
    onOpenLink: (String) -> Unit = {},
) {
    composable(
        route = CalendarsApp.HOME,
        deepLinks = listOf(navDeepLink { uriPattern = "mochi://calendars" }),
    ) { entry ->
        val deleted by entry.savedStateHandle.getStateFlow(CalendarsApp.DELETED, false).collectAsState()
        val saved by entry.savedStateHandle.getStateFlow(CalendarsApp.SAVED, "").collectAsState()
        val reminder by entry.savedStateHandle.getStateFlow(CalendarsApp.REMINDER, "").collectAsState()
        val action by entry.savedStateHandle.getStateFlow(CalendarsApp.ACTION, "").collectAsState()
        val sole by entry.savedStateHandle.getStateFlow(CalendarsApp.SOLE, "").collectAsState()
        CalendarScreen(
            onCreateCalendar = { navController.navigate(CalendarsApp.CREATE) },
            onSubscribe = { navController.navigate(CalendarsApp.SUBSCRIBE) },
            onConnectDevice = { navController.navigate(CalendarsApp.DEVICES) },
            onPreferences = { navController.navigate(CalendarsApp.PREFERENCES) },
            onCalendarSettings = { calendar ->
                CalendarsApp.settings(calendar)?.let { route -> navController.navigate(route) }
            },
            onNewEvent = { start, allday, finish, calendar ->
                navController.navigate(CalendarsApp.newEvent(start, allday, finish, calendar))
            },
            onEditEvent = { instance -> CalendarsApp.event(instance)?.let { route -> navController.navigate(route) } },
            onCopyOccurrence = { instance -> navController.navigate(CalendarsApp.copyOccurrence(instance)) },
            deleted = deleted,
            onDeletedShown = { entry.savedStateHandle[CalendarsApp.DELETED] = false },
            saved = saved,
            onSavedShown = { entry.savedStateHandle[CalendarsApp.SAVED] = "" },
            reminder = Reminder.of(reminder),
            onReminderShown = { entry.savedStateHandle[CalendarsApp.REMINDER] = "" },
            requested = CalendarsApp.action(action),
            onRequested = { entry.savedStateHandle[CalendarsApp.ACTION] = "" },
            sole = sole.ifEmpty { null },
            onSoleShown = { entry.savedStateHandle[CalendarsApp.SOLE] = "" },
        )
    }

    composable(CalendarsApp.CREATE) {
        CreateCalendarScreen(
            onBack = { navController.popBackStack() },
            onCreated = {
                CalendarsApp.told(navController, CalendarsApp.CALENDAR)
                navController.popBackStack()
            },
        )
    }

    composable(CalendarsApp.SUBSCRIBE) {
        SubscribeCalendarScreen(
            onBack = { navController.popBackStack() },
            onSubscribed = { linked ->
                CalendarsApp.told(navController, if (linked) CalendarsApp.LINKED else CalendarsApp.SUBSCRIBED)
                navController.popBackStack()
            },
            // Where an administrator enters the server's Google client, in
            // the settings app, as the web's button goes to.
            onEnableGoogle = { onOpenLink(CalendarsApp.SYSTEM_SETTINGS) },
        )
    }

    composable(CalendarsApp.DEVICES) {
        ConnectDeviceScreen(onBack = { navController.popBackStack() })
    }

    composable(
        route = CalendarsApp.CALENDAR_SETTINGS,
        arguments = listOf(navArgument("calendar") { type = NavType.StringType }),
    ) { entry ->
        val calendar = entry.arguments?.getString("calendar").orEmpty()
        CalendarSettingsScreen(
            onBack = { navController.popBackStack() },
            onSaved = { renamed ->
                val flag = if (renamed) CalendarsApp.RENAMED else CalendarsApp.RECOLOURED
                CalendarsApp.told(navController, flag)
                navController.popBackStack()
            },
            onAction = { action ->
                CalendarsApp.act(navController, action, calendar)
                navController.popBackStack()
            },
        )
    }

    composable(CalendarsApp.PREFERENCES) {
        PreferencesScreen(
            onBack = { navController.popBackStack() },
            onSaved = {
                CalendarsApp.told(navController, CalendarsApp.PREFERENCES)
                navController.popBackStack()
            },
        )
    }

    composable(
        route = CalendarsApp.EVENT_NEW,
        arguments = listOf(
            navArgument("start") {
                type = NavType.StringType
                defaultValue = "0"
            },
        ) + listOf(
            "source", "finish", "allday", "date",
            "summary", "location", "description", "zones", "calendar",
        ).map { name ->
            navArgument(name) {
                type = NavType.StringType
                defaultValue = ""
            }
        },
    ) {
        EventEditScreen(
            onBack = { navController.popBackStack() },
            onOpen = { event, moment ->
                CalendarsApp.event(event, moment)?.let { route ->
                    navController.navigate(route) {
                        popUpTo(CalendarsApp.EVENT_NEW) { inclusive = true }
                    }
                }
            },
            onDeleted = { navController.popBackStack() },
            // A new event made goes back to the calendar, which says so.
            onCreated = {
                CalendarsApp.saved(navController, created = true)
                navController.popBackStack()
            },
        )
    }

    composable(
        route = CalendarsApp.EVENT_EDIT,
        arguments = listOf(
            navArgument("event") { type = NavType.StringType },
            navArgument("occurrence") {
                type = NavType.StringType
                defaultValue = "0"
            },
            navArgument("reading") {
                type = NavType.StringType
                defaultValue = ""
            },
            navArgument("date") {
                type = NavType.StringType
                defaultValue = ""
            },
            navArgument("override") {
                type = NavType.StringType
                defaultValue = ""
            },
            navArgument("listed") {
                type = NavType.StringType
                defaultValue = ""
            },
        ),
    ) {
        EventEditScreen(
            onBack = { navController.popBackStack() },
            // The event a save left the occurrence in takes this editor's
            // place, as the web's side panel moves to it.
            onOpen = { event, moment ->
                CalendarsApp.event(event, moment)?.let { route ->
                    navController.navigate(route) {
                        popUpTo(CalendarsApp.EVENT_EDIT) { inclusive = true }
                    }
                }
            },
            onDeleted = {
                // The calendar says so with its Undo; an editor opened from a
                // reminder has no calendar beneath it to say it.
                runCatching { navController.getBackStackEntry(CalendarsApp.HOME) }
                    .getOrNull()?.savedStateHandle?.set(CalendarsApp.DELETED, true)
                navController.popBackStack()
            },
            // A copy of the open event, opened here as a new one, goes back
            // to the calendar once Create makes it, which says so.
            onCreated = {
                CalendarsApp.saved(navController, created = true)
                navController.popBackStack()
            },
        )
    }
}
