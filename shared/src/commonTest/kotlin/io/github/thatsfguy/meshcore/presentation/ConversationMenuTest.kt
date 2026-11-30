package io.github.thatsfguy.meshcore.presentation

import io.github.thatsfguy.meshcore.presentation.ConversationMenu.Item
import io.github.thatsfguy.meshcore.presentation.ConversationMenu.Sheet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversationMenuTest {

    @Test
    fun routingOpensTheRoutingSheetNotTheContactSheet() {
        // The defect: both items opened the contact sheet, and routing
        // took a second tap from there.
        assertEquals(Sheet.Routing, ConversationMenu.sheetFor(Item.Routing))
        assertEquals(Sheet.Contact, ConversationMenu.sheetFor(Item.ContactDetails))
    }

    @Test
    fun noTwoItemsOpenTheSameSheet() {
        // The general form of the defect: two menu entries that land in
        // the same place are one entry with two names.
        val sheets = Item.entries.mapNotNull { ConversationMenu.sheetFor(it) }
        assertEquals(sheets.size, sheets.toSet().size, "$sheets")
    }

    @Test
    fun itemsThatActInPlaceOpenNoSheet() {
        assertNull(ConversationMenu.sheetFor(Item.MarkUnread))
        assertNull(ConversationMenu.sheetFor(Item.ManageRoom))
        assertNull(ConversationMenu.sheetFor(Item.ClearThread))
    }

    @Test
    fun simpleModeHidesRoutingAndNodeDetail() {
        val simple = ConversationMenu.items(technical = false, roomAdmin = false)
        assertFalse(Item.Routing in simple)
        assertFalse(Item.ContactDetails in simple)
        assertEquals(listOf(Item.MarkUnread, Item.ClearThread), simple)
    }

    @Test
    fun fullModeOrder() {
        assertEquals(
            listOf(Item.MarkUnread, Item.ManageRoom, Item.ContactDetails, Item.Routing, Item.ClearThread),
            ConversationMenu.items(technical = true, roomAdmin = true),
        )
        assertTrue(Item.ManageRoom !in ConversationMenu.items(technical = true, roomAdmin = false))
    }
}
