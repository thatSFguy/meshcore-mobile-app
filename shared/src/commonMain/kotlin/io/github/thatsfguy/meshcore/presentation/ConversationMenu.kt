package io.github.thatsfguy.meshcore.presentation

/**
 * The direct-message conversation's overflow menu: which items it shows
 * and which sheet each one opens.
 *
 * Pure so the mapping is tested rather than eyeballed. It exists because
 * Android's "Routing / paths…" opened the contact sheet — the same sheet
 * as "Contact details…" — whose own "Routing / paths…" row then had to be
 * tapped again. iOS already went straight there.
 */
object ConversationMenu {

    enum class Item(val label: String) {
        MarkUnread("Mark unread"),
        ManageRoom("Manage room…"),
        ContactDetails("Contact details…"),
        Routing("Routing / paths…"),
        ClearThread("Clear thread…"),
    }

    /** The sheets the conversation opens over itself. */
    enum class Sheet { Contact, Routing }

    /**
     * Items in menu order. [technical] is Full mode (Simple mode hides
     * routing and node detail, [AppModes.showsTechnicalActions]);
     * [roomAdmin] is an admin session on the room this thread is.
     */
    fun items(technical: Boolean, roomAdmin: Boolean): List<Item> = buildList {
        add(Item.MarkUnread)
        if (roomAdmin) add(Item.ManageRoom)
        if (technical) {
            add(Item.ContactDetails)
            add(Item.Routing)
        }
        add(Item.ClearThread)
    }

    /** The sheet [item] opens, or null for an item that does something else. */
    fun sheetFor(item: Item): Sheet? = when (item) {
        Item.ContactDetails -> Sheet.Contact
        Item.Routing -> Sheet.Routing
        Item.MarkUnread, Item.ManageRoom, Item.ClearThread -> null
    }
}
