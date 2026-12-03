package me.esdex.coffer.desktop.vault

import com.goterl.lazysodium.LazySodiumJava
import com.goterl.lazysodium.SodiumJava
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.esdex.coffer.core.crypto.KeyRing
import me.esdex.coffer.core.crypto.LocalKeys
import me.esdex.coffer.core.crypto.SecretKey
import me.esdex.coffer.core.crypto.sodium.LazySodiumAdapter
import me.esdex.coffer.core.index.FileStatus
import me.esdex.coffer.core.index.InMemoryVaultIndex
import me.esdex.coffer.core.index.PendingUpload
import me.esdex.coffer.core.index.VaultIndex
import me.esdex.coffer.core.storage.FakeCloud
import me.esdex.coffer.core.storage.MessageId
import me.esdex.coffer.core.storage.Progress
import me.esdex.coffer.core.storage.StorageBackend
import me.esdex.coffer.core.storage.StorageException
import me.esdex.coffer.core.storage.StoredMessage
import me.esdex.coffer.core.sync.DownloadRunner
import me.esdex.coffer.core.sync.Indexer
import me.esdex.coffer.core.sync.VaultKeys
import me.esdex.coffer.core.sync.transferKeys
import me.esdex.coffer.desktop.drive.DriveTree
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/**
 * Drafts cut short by a lock or a broken connection (audit 4): the keys closed and the session cancelled, as a lock
 * does it, then the vault opened again with keys of its own. What came of it is read from a second device.
 */
class DraftsTest {
    private val sodium = LazySodiumAdapter(LazySodiumJava(SodiumJava()))
    private val master = ByteArray(32).also(SecureRandom()::nextBytes)
    private val cloud = FakeCloud()
    private val storage = cloud.device()
    private val removed = CopyOnWriteArrayList<String>()

    /** Uploads leave no trace of leaving the queue: as a crash right before that step. */
    @Volatile private var crashBeforeRemoving = false

    /** The runner stops, cancellable, right after it marked the file whole. */
    @Volatile private var holdWhenWhole = false
    private val whole = CompletableDeferred<Unit>()

    /** For each draft queued to replace a file: whether its mark was there by then. */
    private val marked = CopyOnWriteArrayList<Boolean>()
    private val inMemory = InMemoryVaultIndex()
    private val index = object : VaultIndex by inMemory {
        override suspend fun removeUpload(uploadId: String) {
            removed += uploadId
            if (!crashBeforeRemoving) inMemory.removeUpload(uploadId)
        }

        override suspend fun setStatus(fileId: me.esdex.coffer.core.crypto.Id, status: FileStatus) {
            inMemory.setStatus(fileId, status)
            whole.complete(Unit)
            if (holdWhenWhole) awaitCancellation()
        }

        override suspend fun putUpload(upload: PendingUpload) {
            if (upload.replaces != null && upload.fileId == null) marked += File(dir, upload.uploadId + ".writing").exists()
            inMemory.putUpload(upload)
        }
    }
    private val dir = Files.createTempDirectory("drafts").toFile()
    private val sessions = mutableListOf<Session>()

    /** The vault open once, until [lock]. */
    private inner class Session(storage: StorageBackend) {
        private val ring: KeyRing
        private val local: SecretKey
        val keys: VaultKeys
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        init {
            SecretKey.adopt(master.copyOf()).use {
                ring = KeyRing.derive(sodium, it)
                local = LocalKeys.derive(sodium, it)
            }
            keys = VaultKeys(sodium, ring.metaKey, ring.indexKey, ring.wrapKey, local)
        }

        val writer = VaultWriter(scope, index, keys, { storage }, dir)

        suspend fun lock() {
            ring.close()
            local.close()
            scope.coroutineContext.job.cancelAndJoin()
        }

        suspend fun file(path: String): DriveTree.File {
            until("$path listed") { writer.tree.value[path] is DriveTree.File }
            return writer.tree.value[path] as DriveTree.File
        }
    }

    private suspend fun unlock(storage: StorageBackend = this.storage) = Session(storage).also {
        sessions += it
        it.writer.start()
    }

    @After
    fun stop() {
        sessions.forEach { it.scope.cancel() }
        dir.deleteRecursively()
    }

    private suspend fun until(what: String, check: suspend () -> Boolean) = try {
        withTimeout(15_000) { while (!check()) delay(20) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("never: $what", e)
    }

    private fun copies() = dir.walkTopDown().filter { it.isFile }.toList()

    private suspend fun settled(session: Session) {
        until("all sent") { index.uploads().isEmpty() && index.ops().isEmpty() && copies().isEmpty() }
        Indexer(storage, index, session.keys).catchUp()
        // What changed while a file went up is queued a moment after it.
        delay(300)
        until("all sent") { index.ops().isEmpty() }
    }

    /** The vault as a second device downloads it: names and content. */
    private suspend fun elsewhere(session: Session): Map<String, ByteArray> {
        val there = cloud.device()
        val thereIndex = InMemoryVaultIndex()
        Indexer(there, thereIndex, session.keys).catchUp()
        return thereIndex.files().filter { it.status == FileStatus.READY }.associate { file ->
            val out = ByteArrayOutputStream()
            DownloadRunner(sodium, there, thereIndex).run(file.fileId, session.keys.transferKeys(file.fileId, file.sealedMeta)!!, out)
            session.keys.local.openFileMeta(file.fileId, file.sealedMeta)!!.name to out.toByteArray()
        }
    }

    private suspend fun Session.write(name: String, bytes: ByteArray) = writer.createFile(null, name).use { it.write!!(0, bytes, bytes.size) }

    private fun held(started: CompletableDeferred<Unit>) = object : StorageBackend by storage {
        override suspend fun sendBlob(
            file: File,
            caption: String,
            onProgress: (Progress) -> Unit,
        ): StoredMessage {
            started.complete(Unit)
            awaitCancellation()
        }
    }

    @Test
    fun aFileGoingUpWhenTheVaultLocksGoesUpAfterTheUnlock() = runBlocking {
        val bytes = Random(1).nextBytes(100_000)
        val started = CompletableDeferred<Unit>()
        val first = unlock(held(started))
        first.write("new.bin", bytes)
        withTimeout(15_000) { started.await() }
        first.lock()
        assertEquals("still queued", 1, index.uploads().size)
        val again = unlock()
        settled(again)
        val there = elsewhere(again)
        assertEquals(setOf("new.bin"), there.keys)
        assertArrayEquals(bytes, there["new.bin"])
    }

    @Test
    fun aRenameWhileItGoesUpOutlivesALock() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val first = unlock(held(started))
        first.write("old name.bin", byteArrayOf(1, 2, 3))
        withTimeout(15_000) { started.await() }
        val root = first.writer.tree.value["/"] as DriveTree.Folder
        first.writer.move(first.writer.tree.value["/old name.bin"]!!, root, "old name.bin", root, "new name.bin", replacing = null)
        first.lock()
        val again = unlock()
        settled(again)
        assertEquals(setOf("new name.bin"), elsewhere(again).keys)
    }

    @Test
    fun anUploadPreparedWithNoFileInTheIndexIsPreparedAgain() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val first = unlock(held(started))
        first.write("new.bin", byteArrayOf(1, 2, 3))
        withTimeout(15_000) { started.await() }
        first.lock()
        // As a lock between the two writes of UploadPreparer leaves it.
        index.removeFile(index.uploads().single().fileId!!)
        val again = unlock()
        settled(again)
        assertEquals(setOf("new.bin"), elsewhere(again).keys)
    }

    @Test
    fun aDraftTakenBackIsNeverOutOfTheQueue() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val session = unlock(held(started))
        session.write("new.bin", byteArrayOf(1, 2, 3))
        withTimeout(15_000) { started.await() }
        session.writer.openDraft(session.writer.tree.value["/new.bin"] as DriveTree.Draft, write = true, truncate = false).use {
            assertEquals(emptyList<String>(), removed.toList())
            assertEquals("waits from its start", null, index.uploads().single().fileId)
        }
    }

    /** The vault holding [bytes] as doc.bin, whole, and the session that sent it. */
    private suspend fun withDoc(bytes: ByteArray): Session = unlock().also {
        it.write("doc.bin", bytes)
        settled(it)
    }

    @Test
    fun aFileOpenedForWritingOverABrokenConnectionStaysAsItWas() = runBlocking {
        val bytes = Random(2).nextBytes(5 * 1024 * 1024)
        withDoc(bytes).lock()
        var reads = 0
        val broken = object : StorageBackend by storage {
            override suspend fun openBlob(id: MessageId, offset: Long, length: Long, onProgress: (Progress) -> Unit): InputStream {
                if (++reads > 1) throw StorageException("the connection broke")
                return storage.openBlob(id, offset, length, onProgress)
            }
        }
        val session = unlock(broken)
        val doc = session.file("/doc.bin")
        assertTrue("it opened", runCatching { session.writer.editFile(doc, truncate = false) }.isFailure)
        assertTrue("part of it was read", reads > 1)
        assertEquals("no copy left", emptyList<File>(), copies())
        assertEquals("nothing queued", 0, index.uploads().size)
        session.lock()
        val again = unlock()
        settled(again)
        assertArrayEquals(bytes, elsewhere(again)["doc.bin"])
    }

    @Test
    fun aLockCutsOffTheCopyOfAFileOpenedForWriting() = runBlocking {
        val bytes = Random(3).nextBytes(5 * 1024 * 1024)
        withDoc(bytes).lock()
        val reading = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        var reads = 0
        val slow = object : StorageBackend by storage {
            override suspend fun openBlob(id: MessageId, offset: Long, length: Long, onProgress: (Progress) -> Unit): InputStream {
                reads++
                reading.complete(Unit)
                locked.await()
                return storage.openBlob(id, offset, length, onProgress)
            }
        }
        val session = unlock(slow)
        val doc = session.file("/doc.bin")
        // On a thread of its own, as FUSE's: the session's cancelling does not reach it.
        val opening = async(Dispatchers.IO) { runCatching { session.writer.editFile(doc, truncate = false) } }
        reading.await()
        session.lock()
        locked.complete(Unit)
        assertTrue("it opened", opening.await().isFailure)
        assertEquals("read on after the lock", 1, reads)
        assertEquals("no copy left", emptyList<File>(), copies())
    }

    @Test
    fun aCopyLeftHalfMadeByACrashIsDeletedAtTheNextUnlock() = runBlocking {
        val left = File(dir, "0123.filling").apply { writeText("plain") }
        val session = unlock()
        assertTrue("still there", !left.exists())
        settled(session)
        assertEquals(emptySet<String>(), elsewhere(session).keys)
    }

    @Test
    fun aSaveCutShortByALockLeavesTheOldFileAndGoesUpBesideIt() = runBlocking {
        val old = Random(4).nextBytes(300_000)
        val session = withDoc(old)
        val file = session.writer.editFile(session.file("/doc.bin"), truncate = true)
        file.write!!(0, byteArrayOf(1, 2, 3), 3)
        session.lock()
        file.cut()
        val again = unlock()
        settled(again)
        val there = elsewhere(again)
        assertEquals(setOf("doc.bin", "doc (unfinished).bin"), there.keys)
        assertArrayEquals(old, there["doc.bin"])
        assertArrayEquals(byteArrayOf(1, 2, 3), there["doc (unfinished).bin"])
    }

    @Test
    fun aFileEmptiedToBeWrittenAndCutBeforeThatStays() = runBlocking {
        val session = withDoc(byteArrayOf(9, 9))
        val file = session.writer.editFile(session.file("/doc.bin"), truncate = true)
        assertEquals("marked before it was queued", listOf(true), marked.toList())
        // Killed: nothing is closed.
        session.lock()
        val again = unlock()
        settled(again)
        assertArrayEquals(byteArrayOf(9, 9), elsewhere(again)["doc.bin"])
        file.cut()
    }

    @Test
    fun aWriteThatFailedDoesNotTakeTheFilesPlaceThoughTheAppClosedIt() = runBlocking {
        val session = withDoc(byteArrayOf(9, 9))
        val file = session.writer.editFile(session.file("/doc.bin"), truncate = true)
        file.write!!(0, byteArrayOf(1), 1)
        // Refused by the channel, as a full disk refuses.
        assertTrue("it was written", runCatching { file.write(-1, byteArrayOf(1), 1) }.isFailure)
        file.close()
        settled(session)
        assertArrayEquals(byteArrayOf(9, 9), elsewhere(session)["doc.bin"])
    }

    @Test
    fun aSaveTheAppFinishedReplacesTheFileThoughTheLockCameFirst() = runBlocking {
        val session = withDoc(byteArrayOf(9, 9))
        val file = session.writer.editFile(session.file("/doc.bin"), truncate = true)
        file.write!!(0, byteArrayOf(1, 2, 3), 3)
        // close(2) returned, its release had not come yet.
        file.finished()
        session.lock()
        file.cut()
        val again = unlock()
        settled(again)
        val there = elsewhere(again)
        assertEquals(setOf("doc.bin"), there.keys)
        assertArrayEquals(byteArrayOf(1, 2, 3), there["doc.bin"])
    }

    @Test
    fun aFileOpenedForWritingTwiceAtOnceGetsOneDraft() = runBlocking {
        val bytes = Random(5).nextBytes(3 * 1024 * 1024)
        withDoc(bytes).lock()
        val reading = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val slow = object : StorageBackend by storage {
            override suspend fun openBlob(id: MessageId, offset: Long, length: Long, onProgress: (Progress) -> Unit): InputStream {
                reading.complete(Unit)
                go.await()
                return storage.openBlob(id, offset, length, onProgress)
            }
        }
        val session = unlock(slow)
        val doc = session.file("/doc.bin")
        val first = async(Dispatchers.IO) { session.writer.editFile(doc, truncate = false) }
        reading.await()
        val second = async(Dispatchers.IO) { session.writer.editFile(doc, truncate = false) }
        delay(300)
        go.complete(Unit)
        val a = first.await()
        val b = second.await()
        assertEquals("one draft", 1, index.uploads().size)
        b.write!!(bytes.size.toLong(), byteArrayOf(1), 1)
        a.close()
        b.close()
        settled(session)
        val there = elsewhere(session)
        assertEquals(setOf("doc.bin"), there.keys)
        assertArrayEquals(bytes + byteArrayOf(1), there["doc.bin"])
    }

    @Test
    fun anUploadWholeInTelegramButCutBeforeItsEndIsFinishedNotTakenBack() = runBlocking {
        val first = unlock()
        crashBeforeRemoving = true
        first.write("new.bin", byteArrayOf(1, 2, 3))
        until("its copy gone") { copies().isEmpty() && index.files().any { it.status == FileStatus.READY } }
        first.lock()
        crashBeforeRemoving = false
        assertEquals("still queued", 1, index.uploads().size)
        val again = unlock()
        settled(again)
        assertArrayEquals(byteArrayOf(1, 2, 3), elsewhere(again)["new.bin"])
    }

    @Test
    fun aDraftOpenedForWritingJustAsItWentUpWholeIsNotWrittenToForNothing() = runBlocking {
        holdWhenWhole = true
        val session = unlock()
        session.write("new.bin", byteArrayOf(1, 2, 3))
        whole.await()
        val draft = session.writer.tree.value["/new.bin"] as DriveTree.Draft
        val opened = runCatching { session.writer.openDraft(draft, write = true, truncate = false) }
        assertTrue("an app writing there would lose its changes", opened.isFailure)
        holdWhenWhole = false
        settled(session)
        assertArrayEquals(byteArrayOf(1, 2, 3), elsewhere(session)["new.bin"])
        assertEquals(emptyList<File>(), copies())
    }

    @Test
    fun aDraftOpenedForWritingAgainAndAgainWhileItGoesUpLosesNothing() = runBlocking {
        val session = unlock()
        var expected = ByteArray(0)
        session.write("log.bin", expected)
        repeat(20) { round ->
            val draft = session.writer.tree.value["/log.bin"]
            if (draft is DriveTree.Draft) {
                // Read, as a thumbnailer does, then written to, as its app does.
                session.writer.openDraft(draft, write = false, truncate = false).close()
                delay(Random(round).nextLong(0, 40))
                val file = runCatching { session.writer.openDraft(draft, write = true, truncate = false) }.getOrNull() ?: return@repeat
                val more = byteArrayOf(round.toByte())
                file.write!!(expected.size.toLong(), more, 1)
                expected += more
                file.close()
            } else if (draft is DriveTree.File) {
                val file = session.writer.editFile(draft, truncate = false)
                val more = byteArrayOf(round.toByte())
                file.write!!(expected.size.toLong(), more, 1)
                expected += more
                file.close()
            }
            delay(Random(round + 100).nextLong(1_500, 2_600))
        }
        settled(session)
        assertArrayEquals(expected, elsewhere(session)["log.bin"])
    }

    @Test
    fun aRenameWhileItGoesUpOutlivesALockRightAtItsEnd() = runBlocking {
        holdWhenWhole = true
        val first = unlock()
        first.write("old name.bin", byteArrayOf(1, 2, 3))
        whole.await()
        val root = first.writer.tree.value["/"] as DriveTree.Folder
        first.writer.move(first.writer.tree.value["/old name.bin"]!!, root, "old name.bin", root, "new name.bin", replacing = null)
        first.lock()
        holdWhenWhole = false
        val again = unlock()
        settled(again)
        assertEquals(setOf("new name.bin"), elsewhere(again).keys)
    }

    @Test
    fun whatWentUpOfAnUploadTakenBackOfflineIsDeletedOnceTheNetworkIsBack() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val first = unlock(held(started))
        first.write("new.bin", byteArrayOf(1, 2, 3))
        withTimeout(15_000) { started.await() }
        first.lock()
        // A part already in Telegram, and the copy gone: taken back at the next start.
        val fileId = index.uploads().single().fileId!!
        val part = cloud.postBlobOfSize("a part", 10).id
        index.putPart(fileId, 0, part)
        copies().forEach { it.delete() }
        val offline = object : StorageBackend by storage {
            override suspend fun sendText(text: String): StoredMessage = throw StorageException("no network")
            override suspend fun delete(ids: Collection<MessageId>) = throw StorageException("no network")
        }
        val second = unlock(offline)
        until("taken back without the network") { index.uploads().isEmpty() }
        assertEquals("its delete waits in the queue", listOf(listOf(part)), index.ops().map { it.parts })
        second.lock()
        val third = unlock()
        until("deleted") { index.ops().isEmpty() }
        assertTrue("the part is gone", cloud.allMessages().none { it.id == part })
        settled(third)
    }

    @Test
    fun aDraftOpenedForWritingWhileItsUploadWaitsToTryAgainIsTakenBack() = runBlocking {
        val failed = CompletableDeferred<Unit>()
        val failing = object : StorageBackend by storage {
            override suspend fun sendBlob(file: File, caption: String, onProgress: (Progress) -> Unit): StoredMessage {
                failed.complete(Unit)
                throw StorageException("refused")
            }
        }
        val session = unlock(failing)
        session.write("new.bin", byteArrayOf(1, 2, 3))
        failed.await()
        delay(200)
        assertTrue("prepared, waiting to try again", index.uploads().single().fileId != null)
        session.writer.openDraft(session.writer.tree.value["/new.bin"] as DriveTree.Draft, write = true, truncate = false).use {
            assertEquals("taken back", null, index.uploads().single().fileId)
        }
    }
}
