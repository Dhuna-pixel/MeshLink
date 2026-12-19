package com.meshlink.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.meshlink.app.domain.models.MessagePacket
import com.meshlink.app.domain.models.Node
import com.meshlink.app.domain.notifications.NotificationTarget
import com.meshlink.app.security.Identity
import com.meshlink.app.security.MessageJournal
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class MessageActionsUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun deletedGroupCopiesKeepTransportAuthorizationAndOtherMessages() {
        val repo = (compose.activity.application as MeshLinkApp).meshRepository
        compose.waitUntil(10000) { !repo.loadingHistory.value }
        val suffix = UUID.randomUUID().toString()
        val peer = Identity(compose.activity,"group-actions-$suffix").profile(Node("peer-$suffix","Peer"))
        repo.identity.learn(peer,repo.identity.profile(repo.currentNode.value).profile.card)
        compose.runOnUiThread {
            val group = repo.createGroup("Local deletion",setOf(peer.profile.card.id))
            assertTrue(repo.sendGroup(group.id,"Delete this group text"))
            val packet = repo.messages.value.first { it.group?.chat?.id == group.id }
            assertTrue(repo.sendGroup(group.id,"Keep this group text"))
            repo.setBlocked(peer.profile.card.id,true)
            // Group peers can still exchange group messages when personal messages are blocked.
            val transportPacket = packet.copy(group = null, payload = "sealed payload")
            val ack = MessagePacket("ack-$suffix",peer.profile.card.id,destinationId = packet.sourceId,
                payload = "",ackFor = packet.messageId)
            assertNotNull(repo.outgoingPeer(transportPacket))
            assertTrue(repo.incomingAllowed(ack))
            assertTrue(repo.deleteMessageForMe(packet))
            assertNotNull(repo.outgoingPeer(transportPacket))
            assertTrue(repo.incomingAllowed(ack))
            assertFalse(repo.messages.value.any { it.messageId == packet.messageId })
            assertTrue(repo.messages.value.any { it.payload == "Keep this group text" })
            repo.setBlocked(peer.profile.card.id,false)
        }
    }

    @Test fun headerProfilePreservesDraftAndMessageDeletionRequiresConfirmation() {
        val repo = (compose.activity.application as MeshLinkApp).meshRepository
        compose.waitUntil(10000) { !repo.loadingHistory.value }
        val suffix = UUID.randomUUID().toString()
        val peer = Identity(compose.activity,"actions-$suffix").profile(Node("peer-$suffix", "Contact $suffix", about = "Offline profile bio"))
        val owner = repo.currentNode.value.nodeId
        repo.identity.learn(peer,repo.identity.profile(repo.currentNode.value).profile.card)
        val packet = MessagePacket("message-$suffix",peer.profile.card.id,peer.profile.card.name,owner,
            payload = "Long press this message $suffix",hopCount = 1,routeHistory = listOf(peer.profile.card.id,owner))
        compose.runOnUiThread { repo.deliverIncoming(packet) }
        compose.onNodeWithText(peer.profile.card.name).performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Retained draft")
        // Both avatar and name belong to the same accessible profile action.
        compose.onNodeWithContentDescription("View contact profile").performClick()
        compose.onNodeWithText("Contact Profile").assertIsDisplayed()
        compose.onNodeWithText(peer.profile.card.id).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to conversation").performClick()
        compose.onNodeWithText("Retained draft").assertIsDisplayed()
        compose.onNodeWithText(packet.payload).performTouchInput { longClick() }
        compose.onNodeWithText("Delete for me").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText(packet.payload).assertIsDisplayed()
        compose.onNodeWithText(packet.payload).performTouchInput { longClick() }
        compose.onNodeWithText("Delete for me").performClick()
        compose.onNodeWithText("Delete for me").performClick()
        compose.waitUntil(5000) { repo.messages.value.none { it.messageId == packet.messageId } }
        compose.onNodeWithText("Start the conversation").assertIsDisplayed()
        assertFalse(repo.hasReceivedMessage(NotificationTarget(packet.messageId,packet.sourceId)))
        compose.runOnUiThread {
            assertTrue(repo.deleteMessageForMe(packet)) // rapid repeated action is idempotent
            repo.deliverIncoming(packet)
        }
        assertFalse(repo.messages.value.any { it.messageId == packet.messageId })
        MessageJournal(compose.activity).use { assertTrue(it.isDeleted(owner,packet.sourceId,packet.messageId)) }
        compose.onNodeWithText("Retained draft").assertIsDisplayed()
    }
}
