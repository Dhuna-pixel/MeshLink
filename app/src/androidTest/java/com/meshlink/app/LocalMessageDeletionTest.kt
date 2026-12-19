package com.meshlink.app

import androidx.test.platform.app.InstrumentationRegistry
import com.meshlink.app.domain.models.MessagePacket
import com.meshlink.app.security.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class LocalMessageDeletionTest {
    @Test fun versionFourUpgradePreservesExistingHistory() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = "local-delete-upgrade-${UUID.randomUUID()}.db"
        val packet = MessagePacket("old","peer",destinationId = "owner",payload = "encrypted history")
        try {
            MessageJournal(context,database).use { j ->
                j.save("owner",packet,"Received")
                j.writableDatabase.execSQL("DROP TABLE local_deletions")
                j.writableDatabase.version = 4
            }
            MessageJournal(context,database).use { j ->
                assertEquals(packet,j.load("owner").single().first)
                assertEquals(5,j.readableDatabase.version)
                j.deleteForMe("owner",listOf(packet))
                assertTrue(j.isDeleted("owner","peer","old"))
            }
        } finally { context.deleteDatabase(database) }
    }

    @Test fun deletionSurvivesReopenReplayExpiryRestorationAndAckWithoutAffectingOtherOwners() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = "local-delete-${UUID.randomUUID()}.db"
        val incoming = MessagePacket("same-id", "peer", destinationId = "owner", payload = "received")
        val outgoing = incoming.copy(sourceId = "owner", destinationId = "peer", payload = "sent")
        val otherSender = incoming.copy(sourceId = "other-peer")
        try {
            MessageJournal(context,database).use { j ->
                assertTrue(j.deliverOnce("owner",incoming))
                j.save("owner",outgoing,"Sending")
                j.save("owner",otherSender,"Received")
                j.save("peer",outgoing,"Received")
                repeat(2) { j.deleteForMe("owner",listOf(incoming,outgoing)) }
                assertTrue(j.unread("owner").isEmpty())
                // Simulate expiry/eviction of the independent transport replay window.
                j.writableDatabase.delete("replay",null,null)
            }
            MessageJournal(context,database).use { j ->
                assertFalse(j.deliverOnce("owner",incoming.copy(timestamp = System.currentTimeMillis())))
                j.saveBatch("owner",listOf(incoming,outgoing)) // stale history restoration
                j.status("owner",outgoing.messageId,"Delivered (destination ACK)")
                assertEquals(listOf(otherSender),j.load("owner").map { it.first })
                assertEquals(listOf(outgoing),j.load("peer").map { it.first })
                assertTrue(j.deliverOnce("owner",incoming.copy(messageId = "fresh")))
            }
        } finally { context.deleteDatabase(database) }
    }

    @Test fun failedDeletionRollsBackContentAndSuppressionTogether() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = "local-delete-atomic-${UUID.randomUUID()}.db"
        val packet = MessagePacket("id","peer",destinationId = "owner",payload = "keep on failure")
        try {
            MessageJournal(context,database).use { j ->
                j.save("owner",packet,"Received")
                j.writableDatabase.execSQL("CREATE TRIGGER fail_delete BEFORE DELETE ON history BEGIN SELECT RAISE(ABORT,'test'); END")
                assertTrue(runCatching { j.deleteForMe("owner",listOf(packet)) }.isFailure)
                assertFalse(j.isDeleted("owner","peer","id"))
                assertEquals(packet,j.load("owner").single().first)
            }
        } finally { context.deleteDatabase(database) }
    }

    @Test fun legacyAudioIsRemovedAndReplayCannotRestoreItOrDeleteUnrelatedFiles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = "local-delete-voice-${UUID.randomUUID()}.db"
        val audio = File.createTempFile("unrelated-voice", ".m4a", context.cacheDir).apply { writeBytes(byteArrayOf(1,2,3)) }
        val metadata = VoicePayloadMetadata(transferId = "voice-id", sourceId = "peer", destinationId = "owner",
            conversationId = "chat", createdAt = System.currentTimeMillis(), durationMs = 1000, audioBytes = 3, chunkCount = 1)
        try {
            MessageJournal(context,database).use { j ->
                assertTrue(j.storeVoice("owner",metadata,audio))
                j.deleteForMe("owner",listOf(j.load("owner").single().first.copy(payload = audio.path)))
                assertNull(j.voiceReceipt("owner","peer","voice-id"))
                assertFalse(j.storeVoice("owner",metadata,audio))
                assertTrue(j.load("owner").isEmpty())
                assertTrue(audio.exists())
                val outgoing = MessagePacket("queued", "owner", destinationId = "peer", payload = "Voice message",
                    voice = metadata.copy(transferId = "queued", sourceId = "owner", destinationId = "peer"), voiceAudio = "AQID")
                j.enqueueVoice("owner",outgoing)
                j.deleteForMe("owner",listOf(outgoing))
                j.enqueueVoice("owner",outgoing)
                assertTrue(j.queuedVoiceIds("owner").isEmpty())
                assertTrue(j.load("owner").isEmpty())
            }
        } finally { audio.delete(); context.deleteDatabase(database) }
    }
}
