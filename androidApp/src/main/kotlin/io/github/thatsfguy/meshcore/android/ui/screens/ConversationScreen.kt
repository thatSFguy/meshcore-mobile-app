package io.github.thatsfguy.meshcore.android.ui.screens

import io.github.thatsfguy.meshcore.presentation.ConversationMenu

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import io.github.thatsfguy.meshcore.presentation.AdminSession
import io.github.thatsfguy.meshcore.presentation.Inbox
import io.github.thatsfguy.meshcore.presentation.roomAccessAction
import io.github.thatsfguy.meshcore.presentation.roomAccessNotice
import io.github.thatsfguy.meshcore.presentation.Mentions
import io.github.thatsfguy.meshcore.presentation.MessageDetail
import io.github.thatsfguy.meshcore.android.storage.MessageEntity
import io.github.thatsfguy.meshcore.android.ui.MeshCoreViewModel
import io.github.thatsfguy.meshcore.android.storage.MessageRepository
import io.github.thatsfguy.meshcore.android.storage.MessageStatus
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import io.github.thatsfguy.meshcore.protocol.MessageRepeats
import io.github.thatsfguy.meshcore.protocol.HeardVia
import io.github.thatsfguy.meshcore.protocol.PathCodec
import io.github.thatsfguy.meshcore.protocol.ReactionCounts
import io.github.thatsfguy.meshcore.protocol.Quoting
import io.github.thatsfguy.meshcore.protocol.Reactions
import io.github.thatsfguy.meshcore.protocol.Frames
import java.text.DateFormat
import java.util.Date

/**
 * A single thread — direct messages or a channel. Channel threads show
 * the (unauthenticated) sender name on each inbound bubble and an
 * "obfuscated, not secure" banner per SCOPE.md; DMs show delivery ticks
 * driven by RESP_CODE_SENT / PUSH_CODE_SEND_CONFIRMED.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationScreen(
    vm: io.github.thatsfguy.meshcore.android.ui.MeshCoreViewModel,
    nav: NavController,
    kind: String,
    peerKey: String,
) {
    val isChannel = kind == MessageRepository.KIND_CHANNEL
    // Paged scrollback: long threads load newest-first in windows.
    var pageSize by remember(kind, peerKey) { mutableStateOf(PAGE_SIZE) }
    val total by remember(kind, peerKey) { vm.threadCount(kind, peerKey) }.collectAsState()
    val messages by remember(kind, peerKey, pageSize) {
        vm.threadPaged(kind, peerKey, pageSize)
    }.collectAsState()
    // threadPaged returns newest-first, which is exactly what the
    // reversed layout below wants — index 0 is the newest bubble and is
    // drawn at the bottom.
    val contacts by vm.dbContacts.collectAsState()
    val channels by vm.dbChannels.collectAsState()
    val channelKinds by vm.channelKinds.collectAsState()

    // A room relays posts from many people, so — like a channel — each
    // bubble has to say who wrote it. The room server is not the author.
    val isRoom = contacts.firstOrNull { it.keyHex == peerKey }?.type ==
        io.github.thatsfguy.meshcore.protocol.Codes.ADV_TYPE_ROOM
    val showSenders = isChannel || isRoom
    // A room needs a session to work at all — see roomAccessNotice.
    val roomSession = vm.adminSessions.collectAsState().value[peerKey] ?: AdminSession.None
    var roomSignIn by remember { mutableStateOf(false) }

    val title = if (isChannel) {
        val idx = peerKey.toIntOrNull()
        // The name as stored: a hashtag channel's already starts with '#',
        // and prefixing one to every channel made private ones look public.
        channels.firstOrNull { it.idx == idx }?.name?.ifBlank { "Channel $idx" }
            ?: "Channel $idx"
    } else {
        contacts.firstOrNull { it.keyHex == peerKey }?.name?.ifBlank { null }
            ?: peerKey.take(12)
    }

    // Open only while the app is on screen. This was a DisposableEffect,
    // which leaves the thread "open" until the screen is left — and
    // turning the phone off or pocketing it does not leave the screen, it
    // stops the app. So the conversation last on screen was treated as
    // being read indefinitely: its messages neither notified nor counted
    // unread. Reported 2026-09-25 as a phone that stayed silent in a
    // pocket while another, on a different screen, alerted. Coming back
    // re-opens it, which also clears its notification and unread count.
    LifecycleStartEffect(kind, peerKey) {
        vm.markThreadOpen(kind, peerKey)
        onStopOrDispose { vm.markThreadClosed(kind, peerKey) }
    }

    val threadKey = Inbox.threadKey(kind, peerKey)
    // TextFieldValue rather than String: the `@` picker has to know
    // where the caret is, and a plain String composer cannot say. The
    // saved draft stays a String — the caret is not worth persisting,
    // and restoring one into text the user has since edited elsewhere
    // would put it in the wrong place.
    var draft by remember(threadKey) {
        val saved = vm.draftFor(threadKey)
        mutableStateOf(TextFieldValue(saved, TextRange(saved.length)))
    }
    var clearConfirm by remember { mutableStateOf(false) }
    var openSheet by remember { mutableStateOf<ConversationMenu.Sheet?>(null) }
    var showChannelEditor by remember { mutableStateOf(false) }
    var showSendersSheet by remember { mutableStateOf(false) }
    var askDmOf by remember { mutableStateOf<String?>(null) }
    var replyingTo by remember(kind, peerKey) { mutableStateOf<MessageEntity?>(null) }
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    var reactingTo by remember { mutableStateOf<MessageEntity?>(null) }
    var details by remember { mutableStateOf<MessageEntity?>(null) }
    val selfName = vm.selfInfo.collectAsState().value?.name
    val selfKeyHex by vm.selfKeyHex.collectAsState()
    val dmHandled by vm.dmRequestsHandled.collectAsState()
    // Who `@` can offer. On a channel that is the names seen posting on
    // it — the same list "Names seen…" shows, and the only names anyone
    // reading the channel would recognise. In a DM there is exactly one
    // other party, so the picker is the peer and nothing else: offering
    // the whole contact list would suggest tagging people who will
    // never see the message.
    var mentionNames by remember(threadKey) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(threadKey, isChannel) {
        mentionNames = if (isChannel) {
            peerKey.toIntOrNull()
                ?.let { vm.channelSenders(it).map { s -> s.name } }
                .orEmpty()
        } else {
            listOfNotNull(title.takeIf { Mentions.canMention(it) })
        }
    }

    // MeshCore has no reply field, so a quote is literally prefixed to
    // the text — and it comes out of the same ~150-byte budget. Reserve
    // it up front so the composer can't accept a message the quote will
    // push over the limit.
    val quotePrefix = replyingTo?.let { quotePrefixFor(it) }.orEmpty()
    val bodyBudget = io.github.thatsfguy.meshcore.presentation.ComposerBudget.budget(isChannel, selfName, quotePrefix)

    var muted by remember(peerKey) {
        mutableStateOf(peerKey.toIntOrNull()?.let { vm.prefs.isChannelMuted(it) } ?: false)
    }
    val channelRegions by vm.channelRegions.collectAsState()
    // Simple mode drops routing, paths, node detail and per-message signal
    // readings (presentation/AppMode). "Names seen" stays: hiding a noisy
    // name is what Simple mode is for.
    val appMode by vm.prefs.appModeFlow.collectAsState()
    val technical = io.github.thatsfguy.meshcore.presentation.AppModes.showsTechnicalActions(appMode)
    val signalDetail = io.github.thatsfguy.meshcore.presentation.AppModes.showsSignalDetail(appMode)
    val menu = if (isChannel) {
        listOfNotNull(
            MenuAction("Mute notifications", checked = muted) {
                peerKey.toIntOrNull()?.let {
                    muted = !muted
                    vm.prefs.setChannelMuted(it, muted)
                }
            },
            MenuAction("Mark unread") { vm.markUnread(kind, peerKey); nav.popBackStack() },
            if (technical) MenuAction("Channel settings…") { showChannelEditor = true } else null,
            MenuAction("Names seen…") { showSendersSheet = true },
            MenuAction("Clear thread…", destructive = true) { clearConfirm = true },
        )
    } else {
        // A room's admin tools live inside the room: the hub, which is
        // gated on this same session. Which item opens which sheet is
        // ConversationMenu, where it is tested.
        ConversationMenu.items(technical, roomAdmin = isRoom && roomSession.isAdmin).map { item ->
            when (item) {
                ConversationMenu.Item.MarkUnread ->
                    MenuAction(item.label) { vm.markUnread(kind, peerKey); nav.popBackStack() }
                ConversationMenu.Item.ManageRoom ->
                    MenuAction(item.label) { nav.navigate("repeater/$peerKey") }
                ConversationMenu.Item.ClearThread ->
                    MenuAction(item.label, destructive = true) { clearConfirm = true }
                ConversationMenu.Item.ContactDetails, ConversationMenu.Item.Routing ->
                    MenuAction(item.label) { openSheet = ConversationMenu.sheetFor(item) }
            }
        }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = title,
                vm = vm,
                nav = nav,
                // A scoped channel goes out on a narrower flood, which
                // changes who carries it — worth seeing before sending,
                // without diluting the "not secure" part.
                subtitle = if (isChannel) {
                    val idx = peerKey.toIntOrNull()
                    io.github.thatsfguy.meshcore.presentation.channelSubtitle(
                        idx?.let { channelKinds[it] },
                        idx?.let { channelRegions[it] },
                    )
                } else {
                    null
                },
                menuActions = menu,
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            // Newest-message visibility is structural, not a scroll
            // effect: reverseLayout anchors index 0 (the newest bubble)
            // to the bottom of the viewport. It therefore stays visible
            // through conversation entry, new arrivals, and the keyboard
            // opening — adjustResize shrinks the viewport from the
            // bottom, and the anchor moves with it. A scrollToItem pin
            // has to be re-fired on every one of those events and misses
            // whichever one you forgot; this cannot.
            //
            // It also preserves the reading position for free: someone
            // scrolled up in the scrollback is far from the anchor, so an
            // arriving message doesn't yank the view.
            askDmOf?.let { name ->
                AlertDialog(
                    onDismissRequest = { askDmOf = null },
                    title = { Text("Message $name privately?") },
                    text = {
                        Text(
                            "This posts a short request on this channel. Everyone here will see " +
                                "that you asked. If $name accepts, you'll both be able to send " +
                                "direct messages.",
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            askDmOf = null
                            vm.askToMessagePrivately(peerKey.toInt(), name)
                        }) { Text("Send request") }
                    },
                    dismissButton = { TextButton(onClick = { askDmOf = null }) { Text("Cancel") } },
                )
            }

            ThreadList(
                threadKey = threadKey,
                messages = messages,
                total = total,
                modifier = Modifier.weight(1f),
                onLoadOlder = { pageSize += PAGE_SIZE },
            ) { m ->
                // A direct-message request or reply (DmRequest): drawn as a
                // line, with Accept / Decline when it asks us.
                val dm = if (isChannel) remember(m.text) { io.github.thatsfguy.meshcore.presentation.DmRequest.parse(m.text) } else null
                val dmLine = dm?.let {
                    io.github.thatsfguy.meshcore.presentation.DmRequest.describe(it, m.senderName, m.outgoing, selfName, selfKeyHex)
                }
                val askedMe = dm?.takeIf { !m.outgoing }?.let {
                    io.github.thatsfguy.meshcore.presentation.DmRequest.decide(
                        it, m.senderName, selfName, selfKeyHex,
                        io.github.thatsfguy.meshcore.presentation.DmRequest.Outstanding.NONE, 0,
                    ) as? io.github.thatsfguy.meshcore.presentation.DmRequest.Action.AskedMe
                }?.takeIf { dmHandled.isOpen(it.requesterKeyHex, m.receivedAt / 1000) }
                MessageBubble(
                    m,
                    showSender = showSenders,
                    selfName = selfName,
                    dmLine = dmLine,
                    signalDetail = signalDetail,
                    canInfo = technical,
                    dmAsk = askedMe?.let { a ->
                        DmAsk(
                            keyPrefix = a.requesterKeyHex.take(8),
                            onAccept = {
                                vm.acceptDmRequest(peerKey.toInt(), a.requesterName, a.requesterKeyHex)
                            },
                            onDecline = { vm.declineDmRequest(a.requesterKeyHex) },
                        )
                    },
                    canAskDm = isChannel && !m.outgoing && dm == null &&
                        io.github.thatsfguy.meshcore.presentation.DmRequest.request(m.senderName.orEmpty(), selfKeyHex) != null,
                    onAskDm = {
                        val name = m.senderName.orEmpty().trim()
                        // Already a contact by that name: just open the chat.
                        // Names are display text, so only an exact, unique
                        // match among people counts.
                        val match = contacts.filter {
                            it.type == io.github.thatsfguy.meshcore.protocol.Codes.ADV_TYPE_CHAT &&
                                it.name.trim().equals(name, ignoreCase = true)
                        }
                        if (match.size == 1) {
                            nav.navigate(conversationRoute(MessageRepository.KIND_DM, match[0].keyHex))
                        } else {
                            askDmOf = name
                        }
                    },
                    // Only worth offering when there is a name to insert
                    // and more than one person who could read it.
                    canMention = isChannel && !m.outgoing &&
                        Mentions.canMention(m.senderName.orEmpty()),
                    showAvatar = showSenders,
                    onSwipeReply = { replyingTo = m },
                    onMention = {
                        val insert = Mentions.wire(m.senderName.orEmpty().trim()) + " "
                        val next = draft.text.substring(0, draft.selection.min) +
                            insert + draft.text.substring(draft.selection.max)
                        if (next.encodeToByteArray().size <= bodyBudget) {
                            draft = TextFieldValue(
                                next,
                                TextRange(draft.selection.min + insert.length),
                            )
                            vm.setDraft(threadKey, next)
                        }
                    },
                    onReact = { emoji -> vm.sendReaction(m.id, emoji) },
                    onMoreEmoji = { reactingTo = m },
                    onReply = { replyingTo = m },
                    onInfo = { details = m },
                    onDelete = { vm.deleteMessage(m.id) },
                    onResend = { vm.resendMessage(m.id) },
                    onHttpLink = { pendingUrl = it },
                    onMeshcoreLink = { vm.importContactUri(it) },
                )
            }

            if (isRoom) {
                roomAccessNotice(roomSession)?.let { notice ->
                    RoomAccessBanner(
                        text = notice,
                        action = roomAccessAction(roomSession),
                        onAction = { roomSignIn = true },
                    )
                }
            }

            replyingTo?.let { target ->
                ReplyBanner(target, onCancel = { replyingTo = null })
            }

            // The `@` picker. Shown only while something still matches,
            // which is what makes it safe for the query to run on past
            // a space: an `@` typed in prose stops matching within a
            // word or two and the row disappears on its own.
            val mentionQuery = Mentions.activeQuery(draft.text, draft.selection.start)
            val suggestions = remember(mentionQuery, mentionNames) {
                mentionQuery?.let { Mentions.candidates(it, mentionNames) }.orEmpty()
            }
            if (suggestions.isNotEmpty()) {
                MentionPicker(suggestions) { name ->
                    val done = Mentions.complete(draft.text, draft.selection.start, name)
                    if (done.text.encodeToByteArray().size <= bodyBudget) {
                        draft = TextFieldValue(done.text, TextRange(done.cursor))
                        vm.setDraft(threadKey, done.text)
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = {
                        // Enforce the frame-size limit at input time.
                        // Caret-only moves must always be accepted, or a
                        // draft sitting exactly on the limit becomes
                        // un-navigable.
                        if (it.text == draft.text ||
                            it.text.encodeToByteArray().size <= bodyBudget
                        ) {
                            draft = it
                            vm.setDraft(threadKey, it.text)
                        }
                    },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(if (isChannel) "Message channel…" else "Message…") },
                    maxLines = 4,
                )
                IconButton(
                    onClick = {
                        val text = quotePrefix + draft.text.trim()
                        if (text.isBlank()) return@IconButton
                        if (isChannel) {
                            peerKey.toIntOrNull()?.let { vm.sendChannelMessage(it, text) }
                        } else {
                            vm.sendDirectMessage(peerKey, text)
                        }
                        draft = TextFieldValue("")
                        vm.setDraft(threadKey, "")
                        replyingTo = null
                    },
                    enabled = draft.text.isNotBlank(),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
                }
            }
        }
    }

    // Render site for the Info action. This block was lost when the
    // long-press dialog became an inline action bar — `details` was still
    // being set, so Info silently did nothing.
    details?.let { m ->
        MessageInfoSheet(
            m,
            vm = vm,
            // Who it came from, for the first pin on the route map. A
            // channel message names its sender in the text; a DM's
            // sender IS the thread.
            senderLabel = m.senderName?.ifBlank { null } ?: title,
            isChannel = isChannel,
            showSender = showSenders,
            // Full key hex -> name, so the arrival route can name its
            // hops instead of showing bare hashes.
            contactNames = vm.liveContacts.collectAsState().value
                .values.associate { it.publicKeyHex to it.name },
            // Orders the candidates of an ambiguous hop nearest-first.
            // Resolved once here rather than per row: it walks the whole
            // contact list, and a route redraws on every arrival.
            metresAway = remember(details) { vm.metresFromThisRadio() },
            onDismiss = { details = null },
        )
    }

    reactingTo?.let { target ->
        ReactionPicker(
            onPick = { emoji ->
                vm.sendReaction(target.id, emoji)
                reactingTo = null
            },
            onDismiss = { reactingTo = null },
        )
    }

    pendingUrl?.let { url ->
        LeaveTheMeshDialog(url, onDismiss = { pendingUrl = null })
    }

    if (roomSignIn) {
        RepeaterLoginDialog(
            vm = vm,
            keyHex = peerKey,
            nodeName = title,
            isRoom = true,
            onDismiss = { roomSignIn = false },
        )
    }

    if (clearConfirm) {
        AlertDialog(
            onDismissRequest = { clearConfirm = false },
            title = { Text("Clear this thread?") },
            text = { Text("Removes the messages from this phone only — nothing is sent to the mesh.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.clearThread(kind, peerKey)
                    clearConfirm = false
                }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { clearConfirm = false }) { Text("Cancel") }
            },
        )
    }

    openSheet?.let { sheet ->
        val contact = contacts.firstOrNull { it.keyHex == peerKey }
        if (contact == null) {
            openSheet = null
        } else when (sheet) {
            ConversationMenu.Sheet.Contact -> ContactDetailSheet(
                vm = vm,
                contact = contact,
                onDismiss = { openSheet = null },
                onOpenChat = { openSheet = null },
                onOpenAdmin = {
                    openSheet = null
                    nav.navigate("repeater/$peerKey")
                },
            )
            ConversationMenu.Sheet.Routing ->
                RoutingSheet(vm, contact, onDismiss = { openSheet = null })
        }
    }

    if (showChannelEditor) {
        channels.firstOrNull { it.idx == peerKey.toIntOrNull() }?.let { ch ->
            ChannelEditSheet(vm, ch, onDismiss = { showChannelEditor = false })
        } ?: run { showChannelEditor = false }
    }
    if (showSendersSheet) {
        peerKey.toIntOrNull()?.let { idx ->
            ChannelSendersSheet(vm, idx, onDismiss = { showSendersSheet = false })
        } ?: run { showSendersSheet = false }
    }
}

/**
 * Confirmation before a peer-supplied http(s) link opens.
 *
 * SECURITY: this app makes no outbound connections except map tiles. A
 * link in a message is chosen by the sender, so following it hands a
 * server of their choosing the user's IP and the fact that they're
 * online. That has to be a decision, not a mis-tap.
 */
@Composable
private fun LeaveTheMeshDialog(url: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(io.github.thatsfguy.meshcore.presentation.MessageLinkSpans.LEAVE_TITLE) },
        text = { Text(io.github.thatsfguy.meshcore.presentation.MessageLinkSpans.leaveText(url)) },
        confirmButton = {
            TextButton(onClick = {
                runCatching {
                    context.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(url),
                        ),
                    )
                }
                onDismiss()
            }) { Text(io.github.thatsfguy.meshcore.presentation.MessageLinkSpans.LEAVE_ACTION) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** "Replying to …" strip above the composer, with a cancel affordance. */
/**
 * Why a room conversation is not working yet, above the composer, with
 * the sign-in that fixes it. Shown for no session and for a read-only
 * one; the wording is [roomAccessNotice].
 */
@Composable
private fun RoomAccessBanner(text: String, action: String?, onAction: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .background(
                MaterialTheme.colorScheme.errorContainer,
                RoundedCornerShape(8.dp),
            )
            .padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.weight(1f),
        )
        action?.let { TextButton(onClick = onAction) { Text(it) } }
    }
}

@Composable
private fun ReplyBanner(target: MessageEntity, onCancel: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .background(
                MaterialTheme.colorScheme.surfaceVariant,
                RoundedCornerShape(8.dp),
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(28.dp)
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                "Replying to ${target.senderName?.takeIf { it.isNotBlank() } ?: if (target.outgoing) "yourself" else "them"}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                target.text.replace('\n', ' '),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onCancel) {
            Icon(Icons.Filled.Clear, contentDescription = "Cancel reply")
        }
    }
}

/**
 * The quote text prefixed to a reply.
 *
 * Kept deliberately short: every byte here is taken from a ~150-byte
 * message budget, and MeshCore has no reply field to carry it out of
 * band — other clients will simply see the `>` line as text.
 */
internal fun quotePrefixFor(target: MessageEntity): String =
    io.github.thatsfguy.meshcore.protocol.Quoting.prefixFor(target.senderName, target.text)

private const val QUOTE_MAX_CHARS = Quoting.QUOTE_MAX_CHARS

/**
 * Split a message into its leading quote lines and the reply body.
 *
 * Moved to [Quoting] in `shared` — the conversation list and the
 * reaction notification need the same split, and a copy per caller is
 * how the list came to preview the quoted message instead of the reply.
 */
internal fun splitQuote(text: String): Pair<String?, String> = Quoting.split(text)

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    m: MessageEntity,
    showSender: Boolean,
    selfName: String? = null,
    dmLine: String? = null,
    signalDetail: Boolean = true,
    canInfo: Boolean = true,
    dmAsk: DmAsk? = null,
    canAskDm: Boolean = false,
    onAskDm: () -> Unit = {},
    canMention: Boolean = false,
    showAvatar: Boolean = false,
    onSwipeReply: () -> Unit = {},
    onMention: () -> Unit = {},
    onReact: (String) -> Unit = {},
    onMoreEmoji: () -> Unit = {},
    onReply: () -> Unit = {},
    onInfo: () -> Unit = {},
    onDelete: () -> Unit = {},
    onResend: () -> Unit = {},
    onHttpLink: (String) -> Unit = {},
    onMeshcoreLink: (String) -> Unit = {},
) {
    // Long-press opens an inline action bar anchored on the bubble —
    // one tap to react, no dialog to read and dismiss first.
    var showActions by remember(m.id) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val outgoing = m.outgoing
    val (quoted, body) = remember(m.text) { splitQuote(m.text) }
    val reactions = remember(m.reactionsJson) { ReactionCounts.decode(m.reactionsJson) }
    // A reaction whose target we couldn't find still has to render as
    // something a human understands, not as "r:1a2b:00" — nor as
    // MeshCore One's "😂@[Someone]\nb0c26wb5", which is what those
    // looked like in the thread until 2026-08-23.
    val orphanReaction = remember(m.text) {
        io.github.thatsfguy.meshcore.protocol.AnyReaction.emojiOf(m.text)
    }
    // Does this message tag the reader? A reading aid and nothing more:
    // the name it matched is unauthenticated display text that anyone on
    // the channel can advertise, so this may tint a bubble and must
    // never gate an action or stand in for identity (Mentions, §12).
    val tagsMe = remember(body, selfName) {
        !outgoing && Mentions.tags(body, selfName)
    }

    // Swipe-right-to-reply: accumulate the rightward drag as a visual
    // pull, and fire on release once past the threshold.
    val density = LocalDensity.current
    val thresholdPx = with(density) { 56.dp.toPx() }
    var dragOffsetX by remember(m.id) { mutableStateOf(0f) }
    val dragState = rememberDraggableState { delta ->
        if (delta > 0f || dragOffsetX > 0f) {
            dragOffsetX = (dragOffsetX + delta).coerceIn(0f, thresholdPx * 1.5f)
        }
    }
    val bubbleShape = RoundedCornerShape(
        topStart = 12.dp, topEnd = 12.dp,
        bottomStart = if (outgoing) 12.dp else 2.dp,
        bottomEnd = if (outgoing) 2.dp else 12.dp,
    )

    Row(
        Modifier
            .fillMaxWidth()
            .offset { IntOffset(dragOffsetX.toInt(), 0) }
            .draggable(
                state = dragState,
                orientation = Orientation.Horizontal,
                onDragStopped = {
                    if (dragOffsetX >= thresholdPx) onSwipeReply()
                    dragOffsetX = 0f
                },
            )
            .combinedClickable(onClick = {}, onLongClick = { showActions = true })
            .padding(horizontal = 8.dp),
        horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom,
    ) {
        // No name, no avatar: a "?" circle on every historical room post
        // (stored before authors were parsed) is noise, not information.
        if (showAvatar && !outgoing && !m.senderName.isNullOrBlank()) {
            // Seeded on the sender NAME, which is unauthenticated display
            // text — the colour is a readability aid, never identity.
            NodeAvatar(
                seed = "sender|" + m.senderName.orEmpty(),
                label = m.senderName.orEmpty(),
                size = 28.dp,
            )
            Spacer(Modifier.width(6.dp))
        }
        Box(
            Modifier
                .widthIn(max = 300.dp)
                .background(
                    color = when {
                        outgoing -> MaterialTheme.colorScheme.primaryContainer
                        // Tagged: the same container the app uses for
                        // "this one is about you" elsewhere, rather than
                        // a colour invented for the occasion.
                        tagsMe -> MaterialTheme.colorScheme.tertiaryContainer
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    },
                    shape = bubbleShape,
                )
                .then(
                    // Colour alone is not a signal on a colour-blind
                    // screen, and a tinted container against a tinted
                    // theme can be nearly the same value. The outline
                    // carries it a second time.
                    if (tagsMe) {
                        Modifier.border(
                            1.dp,
                            MaterialTheme.colorScheme.tertiary,
                            bubbleShape,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Column {
                if (showSender && !outgoing && !m.senderName.isNullOrBlank()) {
                    Text(
                        m.senderName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                quoted?.let { QuoteBlock(it) }
                if (dmLine != null) {
                    Text(
                        dmLine,
                        style = MaterialTheme.typography.bodyMedium,
                        fontStyle = FontStyle.Italic,
                    )
                    dmAsk?.let { ask ->
                        Text(
                            "Their key starts ${ask.keyPrefix}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row {
                            TextButton(onClick = ask.onDecline) { Text("Decline") }
                            TextButton(onClick = ask.onAccept) { Text("Accept") }
                        }
                    }
                } else if (orphanReaction != null) {
                    Text(
                        orphanReaction + "  reacted to an earlier message",
                        style = MaterialTheme.typography.bodyMedium,
                        fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    MessageText(
                        body,
                        selfName = selfName,
                        onHttpLink = onHttpLink,
                        onMeshcoreLink = onMeshcoreLink,
                    )
                }
                if (reactions.isNotEmpty()) ReactionChips(reactions)
                Text(
                    buildString {
                        append(
                            // The sender's time unless it is later than our
                            // arrival (presentation/MessageClock). The thread
                            // is ordered by arrival either way.
                            DateFormat.getTimeInstance(DateFormat.SHORT).format(
                                Date(
                                    io.github.thatsfguy.meshcore.presentation.MessageClock
                                        .shownSec(m.timestamp, m.receivedAt, m.outgoing) * 1000,
                                ),
                            ),
                        )
                        if (outgoing) {
                            append(
                                when (m.status) {
                                    MessageStatus.Delivered.ordinal -> "  ✓✓"
                                    MessageStatus.Sent.ordinal -> "  ✓"
                                    MessageStatus.Failed.ordinal -> "  ✗"
                                    else -> "  …"
                                },
                            )
                            // Surface retries so a struggling route is visible.
                            if (m.attempts > 1) append(" (try ${m.attempts})")
                            // Who picked this up off the air. Absent when
                            // nothing was heard — which is NOT "nobody
                            // carried it", so it renders as nothing at
                            // all rather than as a zero.
                            if (signalDetail) {
                                MessageRepeats.badge(m.repeatHopsHex, m.repeatHashWidth)
                                    ?.let { append("  ·  $it") }
                            }
                        }
                        // Link quality for received traffic: how far it
                        // came and how strong it landed. Both say more
                        // about whether the mesh is healthy than the
                        // delivery tick does.
                        if (signalDetail) {
                            hopsLabel(m.hops)?.let { append("  ·  $it") }
                            // "last hop" unless heard direct: after a relay the
                            // SNR is the last repeater's, not the sender's.
                            io.github.thatsfguy.meshcore.presentation.MessageSignal
                                .bubble(m.snr, m.hops)?.let { append("  ·  $it") }
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (showActions) {
                MessageActionBar(
                    // Reacting to yourself is a round-trip over LoRa that
                    // tells nobody anything; the sibling gates it the
                    // same way.
                    canReact = !m.outgoing,
                    canResend = m.outgoing && m.status == MessageStatus.Failed.ordinal,
                    canMention = canMention,
                    canAskDm = canAskDm,
                    onAskDm = { showActions = false; onAskDm() },
                    canInfo = canInfo,
                    onReact = { emoji -> showActions = false; onReact(emoji) },
                    onMoreEmoji = { showActions = false; onMoreEmoji() },
                    onReply = { showActions = false; onReply() },
                    onMention = { showActions = false; onMention() },
                    onCopy = {
                        showActions = false
                        clipboard.setText(AnnotatedString(m.text))
                    },
                    onInfo = { showActions = false; onInfo() },
                    onDelete = { showActions = false; onDelete() },
                    onResend = { showActions = false; onResend() },
                    onDismiss = { showActions = false },
                )
            }
        }
    }
}

/**
 * The row of names the `@` picker offers, above the composer.
 *
 * A horizontal strip rather than a dropdown: it must not cover the
 * message being replied to, and on a 384dp phone with the keyboard up
 * there is no room above the composer for a list anyway.
 *
 * The names are unauthenticated channel display text (§12) — inserting
 * one writes a string into a message and addresses nobody in
 * particular. That is the whole convention, and the UI must not dress
 * it up as picking a recipient.
 */
@Composable
private fun MentionPicker(names: List<String>, onPick: (String) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (name in names) {
            Text(
                name,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .clickable { onPick(name) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

/**
 * Inline action bar for a message: quick reactions on top, text actions
 * below. A popup anchored on the bubble rather than a modal dialog —
 * reacting should be one tap, not read-dialog-then-tap.
 */
@Composable
private fun MessageActionBar(
    canReact: Boolean,
    canResend: Boolean,
    canMention: Boolean,
    canAskDm: Boolean,
    onAskDm: () -> Unit,
    canInfo: Boolean,
    onReact: (String) -> Unit,
    onMoreEmoji: () -> Unit,
    onReply: () -> Unit,
    onMention: () -> Unit,
    onCopy: () -> Unit,
    onInfo: () -> Unit,
    onDelete: () -> Unit,
    onResend: () -> Unit,
    onDismiss: () -> Unit,
) {
    Popup(
        alignment = Alignment.TopCenter,
        offset = IntOffset(0, -140),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(20.dp))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (canReact) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                for (emoji in Reactions.QUICK) {
                    Text(
                        emoji,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier
                            .clickable { onReact(emoji) }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                    )
                }
                // Overflow to the full list. Unlike the sibling's client
                // we can't offer the system emoji keyboard: the wire
                // format is an index into a fixed list, so anything
                // outside it is unsendable.
                Text(
                    "＋",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clickable { onMoreEmoji() }
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                ActionLabel("Reply", onReply)
                // Separate from Reply on purpose. Reply quotes the text
                // being answered, which costs those bytes out of a
                // ~150-byte frame; Mention costs the name and nothing
                // else. The official app folds them together by seeding
                // a mention on reply — here that would silently double
                // the cost of the commonest action on the tightest
                // budget in the app, so both are offered and neither is
                // implied.
                if (canMention) ActionLabel("Mention", onMention)
                ActionLabel("Copy", onCopy)
                if (canInfo) ActionLabel("Info", onInfo)
                if (canResend) ActionLabel("Resend", onResend)
                ActionLabel("Delete", onDelete, color = MaterialTheme.colorScheme.error)
            }
            // Its own row: the text actions above already fill a 384dp
            // phone, and this one starts a conversation rather than
            // acting on the message.
            if (canAskDm) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ActionLabel("Message privately", onAskDm)
                }
            }
        }
    }
}

@Composable
private fun ActionLabel(
    text: String,
    onClick: () -> Unit,
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface,
) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = color,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    )
}

/** The `>` lines of a reply, rendered as a quote rather than as text. */
@Composable
private fun QuoteBlock(quoted: String) {
    Row(Modifier.padding(bottom = 4.dp)) {
        Box(
            Modifier
                .width(3.dp)
                .height(if (quoted.length > 40) 32.dp else 18.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.primary),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            quoted,
            style = MaterialTheme.typography.bodySmall,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Message body with tappable links and styled `@[Name]` mentions
 * (plain [Text] when it holds neither).
 */
@Composable
private fun MessageText(
    text: String,
    selfName: String?,
    onHttpLink: (String) -> Unit,
    onMeshcoreLink: (String) -> Unit,
) {
    if (!MessageLinks.hasMarkup(text)) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
        return
    }
    val linkColor = MaterialTheme.colorScheme.primary
    val mentionColor = MaterialTheme.colorScheme.primary
    val annotated = remember(text, linkColor, mentionColor, selfName) {
        MessageLinks.annotate(
            text = text,
            linkColor = linkColor,
            mentionColor = mentionColor,
            selfName = selfName,
            onHttpLink = onHttpLink,
            onMeshcoreLink = onMeshcoreLink,
        )
    }
    Text(annotated, style = MaterialTheme.typography.bodyMedium)
}


/** Reaction counts under a bubble; tapping adds one of your own. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ReactionChips(counts: Map<String, Int>) {
    Row(
        Modifier.padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((emoji, count) in counts.entries.sortedByDescending { it.value }) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    if (count > 1) "$emoji $count" else emoji,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

/**
 * Emoji palette for reacting.
 *
 * Only emoji from [Reactions.ALL] can be offered: the wire format is a
 * positional index into that exact list, so anything else is unsendable
 * rather than merely unusual.
 */
@Composable
private fun ReactionPicker(onPick: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("React") },
        text = {
            Column {
                // Six quick emoji don't fit a dialog's width as buttons
                // with default padding — lay them out on the same grid as
                // the rest so none fall off the edge.
                LazyVerticalGrid(
                    columns = GridCells.Fixed(6),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(Reactions.QUICK) { emoji ->
                        TextButton(
                            onClick = { onPick(emoji) },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                        ) { Text(emoji, style = MaterialTheme.typography.titleLarge) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                LazyVerticalGrid(
                    columns = GridCells.Fixed(8),
                    modifier = Modifier.height(220.dp),
                ) {
                    items(Reactions.ALL.drop(Reactions.QUICK.size)) { emoji ->
                        TextButton(
                            onClick = { onPick(emoji) },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                        ) { Text(emoji) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}


/** Everything known about one message, on its own sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MessageInfoSheet(
    m: MessageEntity,
    vm: MeshCoreViewModel,
    senderLabel: String,
    isChannel: Boolean,
    showSender: Boolean,
    contactNames: Map<String, String>,
    metresAway: (String) -> Double?,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        // Every value on the sheet can be selected and copied (issue #11):
        // a route, an ack hash or a reaction id is something people paste
        // into a chat to work a problem out together.
        androidx.compose.foundation.text.selection.SelectionContainer {
        // Scrollable since the route map arrived: the sheet gained
        // ~250dp of map and legend, and a Column that overflows a sheet
        // simply loses whatever is past the bottom — here the hop list,
        // which is the part the map cannot replace.
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
        ) {
            Text("Message info", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(12.dp))
            InfoRow("Direction", if (m.outgoing) "Sent" else "Received")
            InfoRow(
                if (m.outgoing) "Time" else "Received",
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
                    .format(Date(m.receivedAt)),
            )
            // The sender's own clock, unauthenticated. Shown because a
            // node whose clock is wrong is worth being able to spot.
            if (!m.outgoing) {
                InfoRow(
                    "Sender's clock",
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
                        .format(Date(m.timestamp * 1000)),
                )
            }
            if (m.outgoing) {
                InfoRow(
                    "State",
                    when (m.status) {
                        MessageStatus.Delivered.ordinal -> "Delivered (end-to-end ACK)"
                        MessageStatus.Sent.ordinal -> "Accepted by radio, no ACK yet"
                        MessageStatus.Failed.ordinal -> "Failed"
                        else -> "Pending"
                    },
                )
                if (m.attempts > 0) InfoRow("Attempts", m.attempts.toString())
                m.ackHash?.let { InfoRow("Ack hash", "%08x".format(it), mono = true) }
            }
            io.github.thatsfguy.meshcore.presentation.MessageSignal.info(m.snr, m.hops)
                ?.let { InfoRow("SNR", it) }
            // A COUNT, not a path. The inbound message frame carries
            // path_len only (MESHCORE_PROTOCOL §9) — the radio keeps the
            // route to itself — so calling it "Path" implied we knew
            // which repeaters carried it. We don't. And on a routed
            // arrival there is not even a count: see arrivalLabel.
            arrivalLabel(m.hops)?.let { InfoRow("Arrival", it) }
            copiesLabel(m.copies)?.let {
                InfoRow("Copies", it)
                Text(
                    "The sender re-sent this. A direct message is retried when its ACK does " +
                        "not get back in time, and each attempt is a separate packet the mesh " +
                        "will not de-duplicate — so the copies are counted here and shown once " +
                        "in the thread.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!m.outgoing) {
                MessagePathMap(vm, m, senderLabel)
                ArrivalRoute(m, contactNames, metresAway)
            } else {
                RepeatedBy(m, contactNames)
            }
            if (showSender) {
                InfoRow(
                    "Sender name",
                    (m.senderName?.takeIf { it.isNotBlank() } ?: "(none)") +
                        " — unauthenticated",
                )
            }
            InfoRow("Reaction id", Reactions.targetHash(
                m.timestamp,
                if (isChannel) m.senderName.orEmpty() else null,
                m.text,
            ), mono = true)
            InfoRow("Length", m.text.encodeToByteArray().size.toString() + " bytes")
        }
        }
    }
}

/**
 * "How did this get to me" — the route the message arrived on, in the
 * order it travelled: the sender at the top, this radio at the bottom.
 *
 * Only shown when the route is actually known. The message frame states
 * a hop COUNT and nothing more, so this comes from the RX-log packet —
 * exactly for a channel message, by correlation for a direct one — and
 * when no single packet could be credited the honest answer is a
 * sentence saying so, not an empty diagram (see HeardVia).
 */
@Composable
private fun ArrivalRoute(
    m: MessageEntity,
    contactNames: Map<String, String>,
    metresAway: (String) -> Double?,
) {
    val width = m.arrivalHashWidth?.takeIf { it in 1..4 }
    val path = m.arrivalPathHex?.takeIf { it.isNotEmpty() && width != null }
    val bytes = path?.let { io.github.thatsfguy.meshcore.util.hexToBytesOrNull(it) }
    val route = if (path == null || width == null || bytes == null) {
        MessageDetail.Route("Arrived via", HeardVia.summary(m.hops, null, 1), emptyList())
    } else {
        // An ambiguous hop names every node it could be, nearest
        // first, and never picks one. A 2-byte hop is 16 bits: nodes
        // share one honestly and a collision is cheap to manufacture, so
        // naming a winner would be a guess presented as a fact (PARITY
        // §12) — but naming the whole set is just the truth, and it is
        // what the reader came to the sheet for.
        val hops = PathCodec.resolveHops(bytes, width, contactNames, metresAway)
        MessageDetail.Route(
            "Arrived via",
            HeardVia.summary(m.hops, path, width),
            MessageDetail.arrivalSteps(hops.map { it.label }),
        )
    }
    RouteSection(route)
}

/**
 * A route's heading with a Copy button, its sentence, then its steps —
 * the sender first and this radio last for an arrival, so reading it
 * top-to-bottom IS the journey. Copy puts exactly what is shown on the
 * clipboard ([MessageDetail.Route.clipboardText]).
 */
@Composable
private fun RouteSection(route: MessageDetail.Route) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(route) { mutableStateOf(false) }
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(route.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = {
            clipboard.setText(AnnotatedString(route.clipboardText()))
            copied = true
        }) { Text(if (copied) "Copied" else "Copy") }
    }
    Text(
        route.summary,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (route.steps.isEmpty()) return
    Spacer(Modifier.height(4.dp))
    for (step in route.steps) {
        val marker = step.substringBefore(' ')
        RouteStep(marker, step.substringAfter(' '), dim = step.startsWith("↑") || step.startsWith("↓"))
    }
}

/**
 * "Who picked this up" — nodes heard re-broadcasting a message we sent.
 *
 * The outgoing counterpart to [ArrivalRoute], and deliberately NOT
 * called a route: these are nodes observed carrying the message, in the
 * order we first heard them, not an ordered path it travelled.
 *
 * Silence is stated rather than left blank, because an empty section
 * here reads as "nobody repeated it" when what it means is "no repeat
 * reached this radio" — a node that relayed the message away from us
 * never sends a copy back.
 */
@Composable
private fun RepeatedBy(m: MessageEntity, contactNames: Map<String, String>) {
    val relays = MessageRepeats.relays(m.repeatHopsHex, m.repeatHashWidth)
    val width = m.repeatHashWidth
    val steps = if (width == null) emptyList() else relays.mapIndexed { i, hash ->
        // Named through the shared resolver, so an ambiguous hash stays
        // "(N matches)" here exactly as it does everywhere else. A
        // 2-byte hop is 16 bits; naming a winner would be a guess
        // wearing a fact's clothes (PARITY §12).
        val bytes = io.github.thatsfguy.meshcore.util.hexToBytesOrNull(hash)
        val label = bytes
            ?.let { PathCodec.resolveHops(it, width, contactNames).singleOrNull()?.label }
            ?: hash
        "${i + 1}. $label"
    }
    RouteSection(
        MessageDetail.Route("Repeated by", MessageRepeats.summary(m.repeatHopsHex, m.repeatHashWidth), steps),
    )
}

@Composable
private fun RouteStep(marker: String, label: String, dim: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            marker,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(28.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            color = if (dim) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, mono: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.width(120.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (mono) androidx.compose.ui.text.font.FontFamily.Monospace else null,
        )
    }
}


/**
 * "3 hops" / "direct" / "routed" — null when the message predates hop
 * recording or we sent it ourselves.
 *
 * "routed" is the negative-hops case and it used to read "flood",
 * which was exactly backwards: on an arrival the firmware writes 0xFF
 * when the packet was NOT flooded, and a real count when it was (see
 * PathCodec.decodeArrival). A count here therefore means the message
 * flooded — so the word "flood" belonged to every row that does not
 * show one.
 */
internal fun hopsLabel(hops: Int?): String? = when {
    hops == null -> null
    hops < 0 -> "routed"
    hops == 0 -> "direct"
    hops == 1 -> "1 hop"
    else -> "$hops hops"
}

/**
 * The same fact spelled out for the info sheet, where there is room to
 * say which of the two ways it came and what that implies.
 */
internal fun arrivalLabel(hops: Int?): String? = when {
    hops == null -> null
    hops < 0 -> "Routed — the sender had a path, so no hop count was recorded"
    hops == 0 -> "Flooded — heard directly, no repeater in between"
    hops == 1 -> "Flooded — 1 hop"
    else -> "Flooded — $hops hops"
}

/**
 * "Delivered 6 times" — null for the ordinary single delivery.
 *
 * Says DELIVERED, not "received" or "sent": each copy is one the radio
 * handed us, which is a fact about this end. How many the sender
 * transmitted is a different number that nobody here can see.
 */
internal fun copiesLabel(copies: Int): String? =
    if (copies > 1) "Delivered $copies times" else null

/** Newest-N window; "Load older" grows it. */
private const val PAGE_SIZE = 50

/** Accept / Decline on a request addressed to us. */
private class DmAsk(
    val keyPrefix: String,
    val onAccept: () -> Unit,
    val onDecline: () -> Unit,
)
