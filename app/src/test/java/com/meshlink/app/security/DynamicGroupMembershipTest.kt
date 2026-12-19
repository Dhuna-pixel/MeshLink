package com.meshlink.app.security

import com.meshlink.app.data.preferences.PreferenceStorage
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class DynamicGroupMembershipTest {
    private class Memory : PreferenceStorage {
        val data = mutableMapOf<String, String>()
        override fun get(key: String) = data[key]
        override fun put(key: String, value: String) { data[key] = value }
    }

    @Test fun creatorCanAddAndRemoveMembersWithSignedVersionedRosters() {
        val (aliceKey, alice) = PairingQrTest.sampleSignedProfile("alice", "Alice")
        val (bobKey, bob) = PairingQrTest.sampleSignedProfile("bob", "Bob")
        val (_, charlie) = PairingQrTest.sampleSignedProfile("charlie", "Charlie")

        val groupId = UUID.randomUUID().toString()
        val v1 = GroupChat(groupId, "Trail Team", "alice", listOf(alice, bob)).sign(aliceKey.private)
        v1.verify()
        assertEquals(1, v1.version)

        // Bob stores v1
        val bobStorage = Memory()
        val bobStore = GroupStore(bobStorage, "bob")
        bobStore.remember(v1)

        // Alice bumps to v2 adding Charlie
        val v2 = v1.withRoster(listOf(alice, bob, charlie), aliceKey.private)
        assertEquals(2, v2.version)
        val addContext = GroupContext(v2, UUID.randomUUID().toString(), kind = "roster_update")
        addContext.verify("alice", "bob")
        addContext.verify("alice", "charlie")

        assertTrue(bobStore.canReceive(addContext, "alice", emptySet()))
        bobStore.remember(v2)
        bobStore.applyEvent(addContext, "alice")
        assertEquals(3, bobStore.chats().single().members.size)
        assertEquals(2, bobStore.chats().single().version)

        // Version downgrade back to v1 must be rejected
        assertFalse(bobStore.canReceive(GroupContext(v1, UUID.randomUUID().toString()), "alice", emptySet()))
        assertTrue(runCatching { bobStore.remember(v1) }.isFailure)

        // Non-creator (Bob) cannot sign a roster update
        val forged = v2.copy(members = listOf(alice, bob), version = 3, signature = "").sign(bobKey.private)
        assertTrue(runCatching { forged.verify() }.isFailure)

        // Alice bumps to v3 removing Bob
        val v3 = v2.withRoster(listOf(alice, charlie), aliceKey.private)
        assertEquals(3, v3.version)
        val removedContext = GroupContext(v3, UUID.randomUUID().toString(), kind = "removed")
        removedContext.verify("alice", "bob")

        assertTrue(bobStore.canReceive(removedContext, "alice", emptySet()))
        bobStore.remember(v3)
        bobStore.applyEvent(removedContext, "alice")
        assertTrue(groupId in bobStore.removed())
        // Persists across restarts
        assertTrue(groupId in GroupStore(bobStorage, "bob").removed())
        // Removed member cannot receive subsequent messages
        assertFalse(bobStore.canReceive(GroupContext(v3, UUID.randomUUID().toString()), "alice", emptySet()))

        // Alice re-adds Bob in v4 -> Bob is active again
        val v4 = v3.withRoster(listOf(alice, charlie, bob), aliceKey.private)
        val reAdd = GroupContext(v4, UUID.randomUUID().toString(), kind = "roster_update")
        reAdd.verify("alice", "bob")
        assertTrue(bobStore.canReceive(reAdd, "alice", emptySet()))
        bobStore.remember(v4)
        bobStore.applyEvent(reAdd, "alice")
        assertFalse(groupId in bobStore.removed())
        assertEquals(4, bobStore.chats().single().version)
    }
}
