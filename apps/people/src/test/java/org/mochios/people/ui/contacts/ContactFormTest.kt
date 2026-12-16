// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.ui.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mochios.android.sync.ContactProperty
import org.mochios.android.sync.joinComponents
import org.mochios.android.sync.splitComponents
import org.mochios.people.model.XmppContact

/**
 * The card-to-form mapping and back. A submission replaces every managed
 * property and must leave everything else alone, which on the client means
 * never sending it: the server keeps what it is not given.
 */
class ContactFormTest {

    private val card = listOf(
        ContactProperty("FN", emptyMap(), "Ada Lovelace"),
        ContactProperty("N", emptyMap(), "Lovelace;Ada;Augusta;Lady;OBE"),
        ContactProperty("NICKNAME", emptyMap(), "Ada"),
        ContactProperty("EMAIL", mapOf("TYPE" to listOf("home")), "ada@example.org"),
        ContactProperty("EMAIL", mapOf("TYPE" to listOf("work")), "a.lovelace@example.com"),
        ContactProperty("TEL", mapOf("TYPE" to listOf("cell")), "+44 7700 900000"),
        ContactProperty(
            "ADR",
            mapOf("TYPE" to listOf("home")),
            "PO 12;Flat 3;12 St James's Square;London;Greater London;SW1Y 4LE;United Kingdom",
        ),
        ContactProperty("BDAY", emptyMap(), "1815-12-10"),
        ContactProperty("ORG", emptyMap(), "Analytical Engine"),
        ContactProperty("TITLE", emptyMap(), "Mathematician"),
        ContactProperty("URL", emptyMap(), "https://example.org/ada"),
        ContactProperty("NOTE", emptyMap(), "First programmer"),
        // Not managed by the editor: the server keeps these, so they must
        // never come back in a submission.
        ContactProperty("PHOTO", mapOf("MEDIATYPE" to listOf("image/jpeg")), "https://example.org/a.jpg"),
        ContactProperty("X-PHONE-WATCH", emptyMap(), "1"),
        ContactProperty("UID", emptyMap(), "server-owned"),
    )

    @Test
    fun `a card reads into the form, component by component`() {
        val form = contactForm(card, book = "book1")

        assertEquals("Ada Lovelace", form.name)
        assertEquals("Ada", form.given)
        assertEquals("Lovelace", form.family)
        assertEquals("Augusta", form.additional)
        assertEquals("Lady", form.prefix)
        assertEquals("OBE", form.suffix)
        assertEquals("Ada", form.nickname)
        assertEquals("book1", form.book)

        assertEquals(2, form.emails.size)
        assertEquals("ada@example.org", form.emails[0].value)
        assertEquals(TYPE_HOME, form.emails[0].type)
        assertEquals(TYPE_WORK, form.emails[1].type)

        assertEquals(1, form.phones.size)
        assertEquals(TYPE_MOBILE, form.phones[0].type)

        assertEquals(1, form.addresses.size)
        val address = form.addresses[0]
        assertEquals("PO 12", address.pobox)
        assertEquals("Flat 3", address.extended)
        assertEquals("12 St James's Square", address.street)
        assertEquals("London", address.city)
        assertEquals("Greater London", address.region)
        assertEquals("SW1Y 4LE", address.postcode)
        assertEquals("United Kingdom", address.country)
        assertEquals(TYPE_HOME, address.type)

        assertEquals("1815-12-10", form.birthday)
        assertEquals("Analytical Engine", form.organisation)
        assertEquals("Mathematician", form.title)
        assertEquals("https://example.org/ada", form.url.value)
        assertEquals("First programmer", form.note)
    }

    @Test
    fun `a submission carries the managed set and nothing else`() {
        val properties = contactForm(card).properties()
        val names = properties.map { it.name }

        assertTrue(names.all { it in MANAGED })
        assertTrue("PHOTO" !in names)
        assertTrue("X-PHONE-WATCH" !in names)
        assertTrue("UID" !in names)
    }

    @Test
    fun `components the editor has no field for survive a round trip`() {
        // The form shows given and family, not the additional name, the prefix
        // or the suffix; nor an address's post-office box. Rebuilding the card
        // from the form has to put them back or an edit quietly drops them.
        val rebuilt = contactForm(contactForm(card).properties())

        assertEquals("Augusta", rebuilt.additional)
        assertEquals("Lady", rebuilt.prefix)
        assertEquals("OBE", rebuilt.suffix)
        assertEquals("PO 12", rebuilt.addresses[0].pobox)
        assertEquals("Flat 3", rebuilt.addresses[0].extended)
    }

    @Test
    fun `parameters other than the type survive a round trip`() {
        val typed = listOf(
            ContactProperty("FN", emptyMap(), "Grace Hopper"),
            ContactProperty(
                "EMAIL",
                mapOf("TYPE" to listOf("work"), "PREF" to listOf("1")),
                "grace@example.mil",
            ),
        )
        val email = contactForm(typed).properties().first { it.name == "EMAIL" }

        assertEquals(listOf("work"), email.params["TYPE"])
        assertEquals(listOf("1"), email.params["PREF"])
    }

    @Test
    fun `the form is what the card becomes, both ways`() {
        val form = contactForm(card, book = "book1")
        assertEquals(form, contactForm(form.properties(), book = "book1"))
    }

    @Test
    fun `an edit replaces the managed property it touches`() {
        val edited = contactForm(card).copy(
            emails = listOf(TypedEntry(value = "ada@new.example", type = TYPE_WORK)),
        )
        val emails = edited.properties().filter { it.name == "EMAIL" }

        assertEquals(1, emails.size)
        assertEquals("ada@new.example", emails[0].value)
    }

    @Test
    fun `an empty repeated row is dropped rather than submitted`() {
        val form = ContactForm(
            name = "Ada",
            emails = listOf(TypedEntry(type = TYPE_HOME)),
            phones = listOf(TypedEntry(type = TYPE_MOBILE)),
            addresses = listOf(AddressEntry(type = TYPE_HOME)),
        )
        assertEquals(listOf("FN"), form.properties().map { it.name })
    }

    @Test
    fun `a name is required before the form may be saved`() {
        assertTrue(ContactForm(name = "Ada").valid)
        assertTrue(!ContactForm(name = "  ").valid)
    }

    @Test
    fun `every instance past the first of a single-field property survives a save`() {
        val card = listOf(
            ContactProperty("FN", emptyMap(), "Ada Lovelace"),
            ContactProperty("FN", mapOf("LANGUAGE" to listOf("fr")), "Ada Lovelace (fr)"),
            ContactProperty("URL", emptyMap(), "https://example.org/ada"),
            ContactProperty("URL", mapOf("TYPE" to listOf("work")), "https://example.com/engine"),
            ContactProperty("NOTE", emptyMap(), "First"),
            ContactProperty("NOTE", emptyMap(), "Second"),
        )
        val written = contactForm(card).properties()
        for (kept in card) assertTrue("$kept kept", kept in written)
    }

    @Test
    fun `editing the first URL leaves the second as it was`() {
        val form = contactForm(
            listOf(
                ContactProperty("FN", emptyMap(), "Ada Lovelace"),
                ContactProperty("URL", emptyMap(), "https://example.org/ada"),
                ContactProperty("URL", emptyMap(), "https://example.com/engine"),
            )
        )
        val edited = form.copy(url = form.url.copy(value = "https://example.net/new"))
        assertEquals(
            listOf("https://example.net/new", "https://example.com/engine"),
            edited.properties().filter { it.name == "URL" }.map { it.value },
        )
    }

    private fun phone(vararg types: String) = contactForm(
        listOf(
            ContactProperty("FN", emptyMap(), "Ada"),
            ContactProperty("TEL", mapOf("TYPE" to types.toList()), "1"),
        )
    )

    private fun ContactForm.written(name: String) = properties().first { it.name == name }

    @Test
    fun `a mobile number is written as vCard CELL`() {
        val form = ContactForm(name = "Ada", phones = listOf(TypedEntry(value = "1", type = TYPE_MOBILE)))
        assertEquals(mapOf("TYPE" to listOf("cell")), form.written("TEL").params)
    }

    @Test
    fun `CELL reads as mobile, and the mobile this client used to write is corrected`() {
        assertEquals(TYPE_MOBILE, phone("CELL").phones[0].type)
        assertEquals(mapOf("TYPE" to listOf("cell")), phone("mobile").written("TEL").params)
    }

    @Test
    fun `every other TYPE value stays, as written, when the type is unchanged`() {
        assertEquals(
            mapOf("TYPE" to listOf("CELL", "VOICE", "pref")),
            phone("CELL", "VOICE", "pref").written("TEL").params,
        )
    }

    @Test
    fun `a changed type swaps only its own value`() {
        val form = phone("CELL", "VOICE", "pref")
        val changed = form.copy(phones = listOf(form.phones[0].copy(type = TYPE_WORK)))
        assertEquals(mapOf("TYPE" to listOf("work", "VOICE", "pref")), changed.written("TEL").params)
    }

    @Test
    fun `a fax stays a fax`() {
        val form = phone("FAX", "WORK")
        assertEquals(TYPE_WORK, form.phones[0].type)
        val changed = form.copy(phones = listOf(form.phones[0].copy(type = TYPE_HOME)))
        assertEquals(mapOf("TYPE" to listOf("FAX", "home")), changed.written("TEL").params)
    }

    @Test
    fun `an untyped value stays untyped, and Other writes no type`() {
        val form = contactForm(
            listOf(
                ContactProperty("FN", emptyMap(), "Ada"),
                ContactProperty("EMAIL", emptyMap(), "ada@example.org"),
            )
        )
        assertEquals(TYPE_OTHER, form.emails[0].type)
        assertEquals(emptyMap<String, List<String>>(), form.written("EMAIL").params)
        assertEquals(emptyMap<String, List<String>>(), phone("other").written("TEL").params)
    }

    @Test
    fun `an email is never offered as mobile`() {
        assertTrue(TYPE_MOBILE !in EMAIL_TYPES)
        assertTrue(TYPE_MOBILE !in ADDRESS_TYPES)
        assertTrue(TYPE_MOBILE in PHONE_TYPES)
    }

    @Test
    fun `a single field keeps the parameters its property came with`() {
        val card = listOf(
            ContactProperty("FN", mapOf("LANGUAGE" to listOf("en")), "Ada Lovelace"),
            ContactProperty("N", mapOf("SORT-AS" to listOf("Lovelace,Ada")), "Lovelace;Ada;;;"),
            ContactProperty("BDAY", mapOf("X-APPLE-OMIT-YEAR" to listOf("1604")), "1604-12-10"),
            ContactProperty("URL", mapOf("TYPE" to listOf("work", "pref")), "https://example.org"),
            ContactProperty("NOTE", mapOf("LANGUAGE" to listOf("en")), "Hi"),
        )
        val written = contactForm(card).properties()
        for (kept in card) assertTrue("$kept kept", kept in written)
    }

    @Test
    fun `a changed value drops the sort key and value type that described the old one`() {
        val form = contactForm(
            listOf(
                ContactProperty("FN", emptyMap(), "Ada"),
                ContactProperty(
                    "N",
                    mapOf("SORT-AS" to listOf("Lovelace,Ada"), "LANGUAGE" to listOf("en")),
                    "Lovelace;Ada;;;",
                ),
                ContactProperty("BDAY", mapOf("VALUE" to listOf("text")), "circa 1800"),
            )
        )
        val changed = form.copy(family = "Byron", birthday = "1800-01-01")
        assertEquals(mapOf("LANGUAGE" to listOf("en")), changed.written("N").params)
        assertEquals(emptyMap<String, List<String>>(), changed.written("BDAY").params)
    }

    @Test
    fun `reads Apple's placeholder year as a birthday without its year`() {
        val apple = contactForm(listOf(ContactProperty("BDAY", mapOf("X-APPLE-OMIT-YEAR" to listOf("1604")), "1604-04-12")))
        assertEquals("--0412", apple.birthday)
        // A real year is a year, whatever the parameter says.
        val real = contactForm(listOf(ContactProperty("BDAY", mapOf("X-APPLE-OMIT-YEAR" to listOf("1604")), "1985-04-12")))
        assertEquals("1985-04-12", real.birthday)
    }

    @Test
    fun `a birthday left alone is written as the card held it`() {
        val card = listOf(
            ContactProperty("FN", emptyMap(), "Ada"),
            ContactProperty("BDAY", mapOf("X-APPLE-OMIT-YEAR" to listOf("1604")), "1604-12-10"),
        )
        assertEquals(card[1], contactForm(card).written("BDAY"))
        val basic = listOf(ContactProperty("FN", emptyMap(), "Ada"), ContactProperty("BDAY", emptyMap(), "18151210"))
        assertEquals(basic[1], contactForm(basic).written("BDAY"))
    }

    @Test
    fun `a changed birthday drops Apple's placeholder year`() {
        val form = contactForm(
            listOf(
                ContactProperty("FN", emptyMap(), "Ada"),
                ContactProperty("BDAY", mapOf("X-APPLE-OMIT-YEAR" to listOf("1604")), "1604-12-10"),
            )
        )
        assertEquals(ContactProperty("BDAY", emptyMap(), "--0513"), form.copy(birthday = "--0513").written("BDAY"))
    }

    @Test
    fun `a birthday that is not a day holds the save`() {
        assertTrue(!ContactForm(name = "Ada", birthdayInvalid = true).valid)
        assertTrue(ContactForm(name = "Ada", birthday = "--1002").valid)
    }

    @Test
    fun `each property keeps its group`() {
        val card = listOf(
            ContactProperty("FN", emptyMap(), "Ada", "item9"),
            ContactProperty("EMAIL", emptyMap(), "ada@example.org", "item1"),
            ContactProperty("TEL", mapOf("TYPE" to listOf("cell")), "1", "item2"),
            ContactProperty("ADR", emptyMap(), ";;12 Long Street;;;;", "item3"),
        )
        assertEquals(card, contactForm(card).properties())
    }

    @Test
    fun `an organisation reads as its name, and its units ride along`() {
        val card = listOf(
            ContactProperty("FN", emptyMap(), "Ada"),
            ContactProperty("ORG", emptyMap(), "Acme;Sales;North"),
        )
        val form = contactForm(card)
        // THE POINT: a card a phone saved with a department shows its organisation alone.
        assertEquals("Acme", form.organisation)
        assertEquals(listOf("Sales", "North"), form.organisationUnits)
        // Left alone, it is written back as it came.
        assertEquals(card[1], form.written("ORG"))
        // Renamed, the units stay.
        assertEquals("Acme Ltd;Sales;North", form.copy(organisation = "Acme Ltd").written("ORG").value)
    }

    @Test
    fun `a semicolon in an organisation's name is its own, not a unit`() {
        val form = contactForm(listOf(ContactProperty("FN", emptyMap(), "Ada"), ContactProperty("ORG", emptyMap(), "Smith\\; Jones")))
        assertEquals("Smith; Jones", form.organisation)
        assertEquals(emptyList<String>(), form.organisationUnits)
        val typed = ContactForm(name = "Ada", organisation = "Smith; Jones").written("ORG")
        assertEquals("Smith\\; Jones", typed.value)
    }

    @Test
    fun `removing the organisation takes its units too`() {
        val form = contactForm(listOf(ContactProperty("FN", emptyMap(), "Ada"), ContactProperty("ORG", emptyMap(), "Acme;Sales")))
        assertTrue(form.emptied(Single.ORGANISATION).properties().none { it.name == "ORG" })
    }

    /**
     * A card's XMPP address with a query or a resource, which other clients
     * write, was read whole: it never matched the bare address the server
     * lists, so leaving any field asked to remove a contact nothing changed,
     * and removing the row asked nothing.
     */
    @Test
    fun `an XMPP address with a query or a resource still names the listed contact`() {
        val listed = XmppContact(account = "me@x.example", address = "alice@example.org", subscription = "both")
        for (value in listOf("xmpp:alice@example.org?message", "xmpp:Alice@Example.org/phone", "XMPP:alice@example.org", " alice@example.org ")) {
            val entry = MessagingEntry(value = value, network = NETWORK_XMPP)
            assertEquals(value, listed, xmppListed(listOf(listed), entry))
            val form = ContactForm(name = "Alice", messaging = listOf(entry))
            assertEquals(value, null, xmppLeft(listOf(listed), emptySet(), form))
        }
        // The row gone, the listed contact is asked about.
        assertEquals(listed, xmppLeft(listOf(listed), emptySet(), ContactForm(name = "Alice")))
    }

    @Test
    fun `a separator inside a component survives the round trip`() {
        val value = joinComponents(listOf("a;b", "c\\d", "e"))
        // Only the separator is escaped; the backslash stays as it is.
        assertEquals("a\\;b;c\\d;e", value)
        assertEquals(listOf("a;b", "c\\d", "e"), splitComponents(value))
    }
}
