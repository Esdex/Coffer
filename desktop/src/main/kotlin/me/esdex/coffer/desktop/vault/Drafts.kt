package me.esdex.coffer.desktop.vault

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.esdex.coffer.core.crypto.Id
import me.esdex.coffer.core.crypto.format.LocalUpload
import me.esdex.coffer.core.index.FileStatus
import me.esdex.coffer.core.index.IndexedFile
import me.esdex.coffer.core.index.PendingUpload
import me.esdex.coffer.core.index.VaultIndex
import me.esdex.coffer.core.storage.FloodWaitException
import me.esdex.coffer.core.storage.StorageBackend
import me.esdex.coffer.core.storage.StorageException
import me.esdex.coffer.core.index.OpMessage
import me.esdex.coffer.core.sync.OpKind
import me.esdex.coffer.core.sync.OpQueue
import me.esdex.coffer.core.sync.SourceChangedException
import me.esdex.coffer.core.sync.TransferStage
import me.esdex.coffer.core.sync.UploadPreparer
import me.esdex.coffer.core.sync.UploadRunner
import me.esdex.coffer.core.sync.UploadSource
import me.esdex.coffer.core.sync.VaultKeys
import me.esdex.coffer.core.sync.reader
import me.esdex.coffer.core.sync.transferKeys
import me.esdex.coffer.desktop.drive.DriveTree
import me.esdex.coffer.desktop.drive.OpenFile
import java.io.File
import java.io.IOException
import java.net.URLConnection
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Files written on the drive (Esdex, 2026-11-22): each is a draft, a copy in [dir] on this computer, readable
 * by this user only, queued as an upload (SPEC §6) the moment it is made, so the queue outlives the app as
 * the phone's does. Once nothing has it open and it has been quiet for a moment, it goes up as the phone
 * uploads a file, and the copy is deleted. A draft that takes a file's place (an edit, or a save that renames
 * over the old file) uploads as a replacement: the old file goes once the new one is whole.
 *
 * One upload at a time; a draft opened for writing again while it goes up is taken back and goes up later.
 *
 * A draft is marked while an app writes to it, until that app closes it. One still marked when it would go up was cut
 * short, by a lock, a quit or a crash, and takes no file's place: it goes up beside it (audit 4, D4-3).
 */
class Drafts(
    private val scope: CoroutineScope,
    private val index: VaultIndex,
    private val keys: VaultKeys,
    private val storage: suspend () -> StorageBackend,
    private val dir: File,
    private val clock: () -> Long,
    /**
     * After an upload: a name, folder or replaced file that changed while it went up goes as operations,
     * held deletes are packed, the drive redrawn. [uploaded] is what went up, [now] what the draft says now.
     */
    private val afterUpload: suspend (fileId: Id, uploaded: PendingUpload, now: Wanted) -> Unit,
    private val changed: suspend () -> Unit,
) {
    /**
     * Where a draft is to go, as last asked: kept here too, as the runner takes its upload out of the queue.
     * [sealed] is [request] as the queue keeps it, made while the key was there: a lock may come before it goes back.
     */
    class Wanted(val request: LocalUpload, val replaces: Id?, val sealed: ByteArray)

    private class State {
        val open = AtomicInteger()
        @Volatile var quiet: Job? = null
        @Volatile var upload: Job? = null
        @Volatile var wanted: Wanted? = null

        /** The handles that wrote and are not done. */
        val writing = HashSet<Any>()
    }

    /** An upload going on: what it is called, how far it got, and whether bytes are on the wire yet. */
    data class Progress(val name: String, val done: Long, val total: Long, val stage: TransferStage)

    private val progressFlow = MutableStateFlow<Map<String, Progress>>(emptyMap())

    /** The uploads going on, by upload id; one at a time for now. */
    val progress: StateFlow<Map<String, Progress>> = progressFlow.asStateFlow()

    private val states = ConcurrentHashMap<String, State>()
    private val lock = Mutex()
    private val ready = Channel<String>(Channel.UNLIMITED)

    private fun state(uploadId: String) = states.getOrPut(uploadId, ::State)

    fun file(uploadId: String) = File(dir, uploadId)

    /** There while an app writes to the draft, and after it was cut short. */
    private fun mark(uploadId: String) = File(dir, uploadId + WRITING)

    /** Uploads queued before, here or in an earlier session, go up again; one whose copy is gone is taken back. */
    suspend fun start() {
        dir.mkdirs()
        // Copies of the vault's files that a crash cut short: in no queue, and plain.
        dir.listFiles { file -> file.name.endsWith(FILLING) }?.forEach { it.delete() }
        dir.listFiles { file -> file.name.endsWith(WRITING) && !file(file.name.removeSuffix(WRITING)).exists() }?.forEach { it.delete() }
        for (upload in index.uploads()) {
            // Whole in Telegram, its copy gone, the end cut short: it is finished, not taken back.
            if (file(upload.uploadId).exists() || whole(upload)) ready.trySend(upload.uploadId) else discard(upload)
        }
        scope.launch { for (uploadId in ready) uploadWhenIdle(uploadId) }
    }

    /** The drafts the drive shows: where each goes, under which name, and what it holds so far. */
    suspend fun infos(): List<DriveTree.DraftInfo> = index.uploads().mapNotNull { upload ->
        val request = keys.local.openUpload(upload.uploadId, upload.sealedRequest) ?: return@mapNotNull null
        val copy = file(upload.uploadId)
        DriveTree.DraftInfo(upload.uploadId, request.folderId, request.name, copy.length(), copy.lastModified(), upload.replaces)
    }

    /** A new, empty draft named [name] in the folder [folderId], open for writing; or one holding [content], moved in. */
    suspend fun create(folderId: Id?, name: String, replaces: Id? = null, content: File? = null): OpenFile = lock.withLock {
        val uploadId = newId()
        dir.mkdirs()
        if (content == null) {
            check(file(uploadId).createNewFile()) { "a draft's copy exists already" }
            // Empty, in a file's place: not to take it before anything is written.
            if (replaces != null) mark(uploadId).createNewFile()
        }
        val request = LocalUpload(file(uploadId).toURI().toString(), name, mimeOf(name), folderId)
        putWaiting(uploadId, Wanted(request, replaces, keys.local.sealUpload(uploadId, request)))
        // After the queue knows it: cut in between, an upload with no copy is taken back, where a copy in no queue would stay.
        if (content != null) {
            Files.move(content.toPath(), file(uploadId).toPath(), StandardCopyOption.ATOMIC_MOVE)
            syncFolder()
        }
        handle(uploadId, write = true, truncate = false, writing = content == null && replaces != null)
    }.also { changed() }

    /**
     * The vault's file [fileId] open for writing, as a draft that takes its place under the same name and
     * folder: its content is copied out first, unless [truncate] would empty it anyway. Only a whole copy becomes a
     * draft: one cut short by a broken connection went up and took the file's place (audit 4, D4-2).
     */
    suspend fun edit(fileId: Id, truncate: Boolean): OpenFile = editing.computeIfAbsent(fileId) { Mutex() }.withLock {
        // Opened twice at once: the second waited for the first one's copy, and opens that draft rather than a second
        // one, which made two files of one name (audit 4, IND1-19).
        index.uploads().firstOrNull { it.replaces == fileId && file(it.uploadId).exists() }?.let { draft ->
            return@withLock reserved(draft.uploadId, write = true, truncate = truncate)
        }
        val indexed = checkNotNull(index.file(fileId)) { "the file is gone" }
        val meta = checkNotNull(keys.local.openFileMeta(fileId, indexed.sealedMeta)) { "the file does not open" }
        if (truncate) return@withLock create(meta.folderId, meta.name, replaces = fileId)
        dir.mkdirs()
        val copy = File(dir, newId() + FILLING)
        try {
            copyOut(indexed, copy)
            create(meta.folderId, meta.name, replaces = fileId, content = copy)
        } finally {
            copy.delete()
        }
    }

    private val editing = ConcurrentHashMap<Id, Mutex>()

    /** All of [file] into [to]; a lock cuts it off, as it does a read. */
    private suspend fun copyOut(file: IndexedFile, to: File) {
        val transfer = checkNotNull(keys.transferKeys(file.fileId, file.sealedMeta)) { "the file's key does not open" }
        val buffer = ByteArray(COPY_BUFFER)
        try {
            keys.reader(storage(), file, transfer).use { reader ->
                to.outputStream().use { out ->
                    var at = 0L
                    while (at < file.plainSize) {
                        scope.ensureActive()
                        val n = reader.read(at, buffer, 0, buffer.size)
                        if (n <= 0) throw IOException("the file ended at $at of ${file.plainSize} bytes")
                        out.write(buffer, 0, n)
                        at += n
                    }
                    // On the disk before it is renamed into a draft: after a power cut a copy that is there but short
                    // would have taken the file's place (audit 4, IND1-5).
                    out.fd.sync()
                }
            }
        } finally {
            buffer.fill(0)
            transfer.close()
        }
    }

    /** The folder's entries on the disk: a rename is not, until then. */
    private fun syncFolder() {
        runCatching { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
            .onFailure { log("syncing the drafts' folder failed (${it.javaClass.simpleName})") }
    }

    private fun newId() = Id.random(keys.sodium).toByteArray().joinToString("") { "%02x".format(it) }

    /** [draft] open; for writing too if [write], emptied first if [truncate]. */
    suspend fun open(draft: DriveTree.Draft, write: Boolean, truncate: Boolean): OpenFile = reserved(draft.uploadId, write, truncate)

    /**
     * Opens the draft [uploadId], counted as open before an upload of it is taken back: one starting meanwhile sees it
     * and waits, where it went up under the app and deleted the copy it wrote on (audit 4, IND1-4). One that went up
     * whole meanwhile has no copy left to open: the app gets an error, not a file whose changes go nowhere.
     */
    private suspend fun reserved(uploadId: String, write: Boolean, truncate: Boolean): OpenFile {
        val state = state(uploadId)
        state.open.incrementAndGet()
        return try {
            if (write) takeBack(uploadId)
            handle(uploadId, write, truncate, counted = true)
        } catch (e: Throwable) {
            if (state.open.decrementAndGet() == 0) idle(uploadId)
            throw e
        }
    }

    /** Sets the draft's size, as truncate(2) does on a closed file. */
    suspend fun resize(draft: DriveTree.Draft, size: Long) {
        val state = state(draft.uploadId)
        state.open.incrementAndGet()
        try {
            takeBack(draft.uploadId)
            FileChannel.open(file(draft.uploadId).toPath(), StandardOpenOption.WRITE).use { it.truncateOrExtend(size) }
        } finally {
            state.open.decrementAndGet()
        }
        idle(draft.uploadId)
        changed()
    }

    /**
     * [draft] to the folder [folderId] under [name], in the place of [taking] if that is given; the file it was to
     * replace before, if it leaves one for another, is returned, for the caller to let go.
     */
    suspend fun move(draft: DriveTree.Draft, folderId: Id?, name: String, taking: Id?): Id? {
        val left = lock.withLock {
            val upload = index.uploads().find { it.uploadId == draft.uploadId } ?: return@withLock null
            val request = keys.local.openUpload(upload.uploadId, upload.sealedRequest) ?: return@withLock null
            val moved = request.copy(name = name, mime = mimeOf(name), folderId = folderId)
            val wanted = Wanted(moved, taking ?: upload.replaces, keys.local.sealUpload(upload.uploadId, moved))
            state(upload.uploadId).wanted = wanted
            index.putUpload(upload.going(wanted))
            upload.replaces?.takeIf { taking != null && it != taking }
        }
        changed()
        return left
    }

    /** The file [draft] is to take the place of, if any. */
    suspend fun replaces(draft: DriveTree.Draft): Id? = index.uploads().find { it.uploadId == draft.uploadId }?.replaces

    /** Gone: its upload taken back, what was sent of it deleted, its copy too. The file it was to replace, if any. */
    suspend fun delete(draft: DriveTree.Draft): Id? {
        states.remove(draft.uploadId)?.let { it.quiet?.cancel(); it.upload?.cancel(); it.upload?.join() }
        val upload = index.uploads().find { it.uploadId == draft.uploadId }
        upload?.let { discard(it) }
        changed()
        return upload?.replaces
    }

    private suspend fun discard(upload: PendingUpload) {
        withContext(NonCancellable) {
            takeBackSent(upload)
            index.removeUpload(upload.uploadId)
            file(upload.uploadId).delete()
            mark(upload.uploadId).delete()
        }
    }

    /** In the queue from its start, nothing of it sent. */
    private suspend fun putWaiting(uploadId: String, wanted: Wanted) =
        index.putUpload(PendingUpload(uploadId, wanted.sealed, null, emptyList(), null, wanted.replaces))

    /** The same upload, as far as it got, to go where [wanted] says. */
    private fun PendingUpload.going(wanted: Wanted) = PendingUpload(uploadId, wanted.sealed, fileId, captions, abandonOp, wanted.replaces)

    /** [counted]: already counted as open, by [reserved]. */
    private fun handle(uploadId: String, write: Boolean, truncate: Boolean, writing: Boolean = false, counted: Boolean = false): OpenFile {
        val state = state(uploadId)
        val writer = Any()
        var failed = false
        // Emptied, and nothing written since: a shell's `cmd > file` closes a copy of its descriptor right then, long
        // before the first byte, and that is no sign of being done (audit 4, IND1-3).
        var emptied = truncate || writing
        fun begin() = synchronized(state.writing) { if (state.writing.add(writer)) mark(uploadId).createNewFile() }

        /** A change of the draft: one that fails leaves it marked, whatever the app does next. */
        fun <T> change(block: () -> T): T {
            begin()
            return try {
                block()
            } catch (e: Exception) {
                failed = true
                throw e
            }
        }
        if (!counted) state.open.incrementAndGet()
        state.quiet?.cancel()
        val options = if (write) setOf(StandardOpenOption.READ, StandardOpenOption.WRITE) else setOf(StandardOpenOption.READ)
        val channel = try {
            FileChannel.open(file(uploadId).toPath(), options)
        } catch (e: Exception) {
            // Not open after all: counted, it would never be idle and go up.
            if (!counted) state.open.decrementAndGet()
            throw e
        }
        if (writing) begin()
        if (truncate) change { channel.truncate(0) }
        return OpenFile(
            read = { position, buffer, offset, length ->
                channel.read(ByteBuffer.wrap(buffer, offset, length), position)
            },
            write = if (write) { position, buffer, length -> change { channel.write(ByteBuffer.wrap(buffer, 0, length), position).also { emptied = false } } } else null,
            truncate = if (write) { size -> change { channel.truncateOrExtend(size).also { emptied = size == 0L } } } else null,
            sync = if (write) { -> channel.force(false) } else null,
            onFinished = { released ->
                if (released || !emptied) synchronized(state.writing) {
                    if (!failed && state.writing.remove(writer) && state.writing.isEmpty()) mark(uploadId).delete()
                }
            },
            onClose = {
                synchronized(state.writing) { state.writing.remove(writer) }
                channel.close()
                if (state.open.decrementAndGet() == 0) idle(uploadId)
            },
        )
    }

    /** Uploaded once nothing has it open and it has been quiet for a moment: an editor saves in several steps. */
    private fun idle(uploadId: String) {
        val state = state(uploadId)
        state.quiet?.cancel()
        state.quiet = scope.launch {
            delay(QUIET_MS)
            if (state.open.get() == 0) ready.trySend(uploadId)
        }
    }

    /** A draft that goes up while it is written to again is taken back, to go up whole later. */
    private suspend fun takeBack(uploadId: String) {
        val state = state(uploadId)
        state.quiet?.cancel()
        val running = state.upload ?: return
        running.cancel()
        running.join()
    }

    // The job is known before the count is read, and an open counts itself before it looks for the job ([reserved]):
    // of an upload starting and an app opening at once, one always sees the other.
    private suspend fun uploadWhenIdle(uploadId: String) {
        val state = state(uploadId)
        val job = scope.launch(start = CoroutineStart.LAZY) { upload(uploadId) }
        state.upload = job
        if (state.open.get() > 0) {
            state.upload = null
            job.cancel()
            return
        }
        job.start()
        job.join()
        state.upload = null
    }

    private suspend fun upload(uploadId: String) = try {
        attempts(uploadId)
    } finally {
        progressFlow.update { it - uploadId }
    }

    private suspend fun attempts(uploadId: String) {
        var pause = FIRST_RETRY_MS
        while (true) {
            val queued = index.uploads().find { it.uploadId == uploadId } ?: return
            val request = keys.local.openUpload(uploadId, queued.sealedRequest) ?: return discard(queued)
            if (whole(queued)) return finish(uploadId, queued, wantedOf(request, queued))
            val copy = file(uploadId)
            if (!copy.exists()) return discard(queued)
            if (mark(uploadId).exists() && state(uploadId).open.get() == 0) {
                setAside(queued, request)
                continue
            }
            val source = object : UploadSource {
                override fun open() = copy.inputStream()
            }
            val wait = try {
                // Prepared, but with no file in the index: a lock came between the two, so it is prepared again.
                val begun = queued.fileId?.let { index.file(it) }
                val (upload, transfer) = if (begun == null) {
                    UploadPreparer(keys, index, padSizes = true, clock).prepare(queued, request, source).let { it.upload to it.keys }
                } else {
                    queued to checkNotNull(keys.transferKeys(begun.fileId, begun.sealedMeta))
                }
                try {
                    log("uploading a file of ${copy.length()} bytes")
                    val name = wantedOf(request, queued).request.name
                    UploadRunner(keys.sodium, storage(), keeping, File(dir, TEMP)).run(upload, transfer, source) { done, total, stage ->
                        progressFlow.update { it + (uploadId to Progress(name, done, total, stage)) }
                    }
                } finally {
                    transfer.close()
                }
                return finish(uploadId, upload, wantedOf(request, queued))
            } catch (e: CancellationException) {
                takenBack(uploadId, wantedOf(request, queued))
                throw e
            } catch (_: SourceChangedException) {
                // Changed under it: what went up is taken back (the runner may have, or found it shorter than what went
                // up already and left that), and it waits again, to go up as it is now.
                requeue(uploadId, wantedOf(request, queued))
                putWaiting(uploadId, wantedOf(request, queued))
                0L
            } catch (e: FloodWaitException) {
                log("Telegram asks to wait ${e.seconds} s before the next upload")
                e.seconds * 1000L
            } catch (e: StorageException) {
                log("an upload failed (${e.javaClass.simpleName}); trying again")
                pause.also { pause = minOf(pause * 2, MAX_RETRY_MS) }
            } catch (e: Exception) {
                // Anything else, a row gone under it for one: tried again from what the index says then,
                // rather than left to wait for the next start.
                log("an upload stopped (${e.javaClass.simpleName}); trying again")
                pause.also { pause = minOf(pause * 2, MAX_RETRY_MS) }
            }
            changed()
            // Taken back while it waits as well, where a take-back in the pause left it as it was.
            try {
                delay(wait)
            } catch (e: CancellationException) {
                takenBack(uploadId, wantedOf(request, queued))
                throw e
            }
        }
    }

    /** Its file whole in Telegram: the upload ended, and only what comes after may be left. */
    private suspend fun whole(upload: PendingUpload) = upload.fileId?.let { index.file(it)?.status } == FileStatus.READY

    /**
     * After the upload: the copy goes, what changed while it went up is queued, and only then the upload leaves the
     * queue, its one lasting record of a name, folder or file to replace that came meanwhile (audit 4, IND1-16).
     * Cut short anywhere, it is done again from the start ([start], [attempts]); a lock leaves the row for the unlock.
     */
    private suspend fun finish(uploadId: String, upload: PendingUpload, wanted: Wanted) = withContext(NonCancellable) {
        file(uploadId).delete()
        mark(uploadId).delete()
        states.remove(uploadId)
        log("uploaded")
        afterUpload(checkNotNull(upload.fileId), upload, wanted)
        index.removeUpload(uploadId)
    }

    // The runner's index: the upload stays in the queue until [finish] takes it out.
    private val keeping = object : VaultIndex by index {
        override suspend fun removeUpload(uploadId: String) = Unit
    }

    private fun wantedOf(request: LocalUpload, queued: PendingUpload) =
        states[queued.uploadId]?.wanted ?: Wanted(request, queued.replaces, queued.sealedRequest)

    /** A draft cut short lets go of the file it was to replace, and says so in its name; one that replaces nothing goes as it is. */
    private suspend fun setAside(queued: PendingUpload, request: LocalUpload) {
        lock.withLock {
            val wanted = wantedOf(request, queued)
            if (wanted.replaces != null) {
                val aside = wanted.request.copy(name = DriveTree.unfinished(wanted.request.name))
                val now = Wanted(aside, null, keys.local.sealUpload(queued.uploadId, aside))
                state(queued.uploadId).wanted = now
                if (queued.fileId == null) putWaiting(queued.uploadId, now) else requeue(queued.uploadId, now)
                log("a file was cut short while it was written; it goes up beside the one it was to replace")
            }
            mark(queued.uploadId).delete()
        }
        changed()
    }

    private suspend fun requeue(uploadId: String, wanted: Wanted) {
        val upload = index.uploads().find { it.uploadId == uploadId } ?: return
        if (upload.fileId == null) return
        // Not out of the queue for a moment: a crash right then would leave a copy nothing knows of.
        takeBackSent(upload)
        putWaiting(uploadId, wanted)
    }

    /**
     * What went up of [upload] is deleted by way of the queue of operations, as any delete: it outlives a refusal, a
     * pause Telegram asks for and the app, and waits for the network without holding anyone up. Taken back straight
     * from here, a refused delete left its parts in Telegram, and no network hung the app (audit 4, IND1-17).
     */
    private suspend fun takeBackSent(upload: PendingUpload) {
        val fileId = upload.fileId ?: return
        val parts = index.parts(fileId).values.toList()
        val op = upload.abandonOp
        if (parts.isNotEmpty() && op != null) {
            OpQueue(index).enqueue(OpKind.DELETE, listOf(OpMessage(op, 1, deletedFiles = listOf(fileId), parts = parts)))
        }
        index.removeFile(fileId)
    }

    /**
     * Taken back to be written again: what went up is deleted, and it waits in the queue as it was. Locked: it stays
     * there as far as it got and goes on after the unlock. Neither needs the keys, which a lock has wiped already
     * (audit 4, D4-1). Whole already, the take-back too late: finished, not taken back.
     */
    private suspend fun takenBack(uploadId: String, wanted: Wanted) = withContext(NonCancellable) {
        val now = index.uploads().find { it.uploadId == uploadId } ?: return@withContext
        when {
            whole(now) -> runCatching { finish(uploadId, now, wanted) }.onFailure { log("finishing an upload failed (${it.javaClass.simpleName})") }
            scope.isActive -> requeue(uploadId, wanted)
            else -> index.putUpload(now.going(wanted))
        }
    }

    /**
     * Held deletes of replaced files, packed now that no replacing upload is left (see [OpQueue.sealHeld]) but [ending],
     * whose row stays in the queue until it is through.
     */
    suspend fun sealHeld(queue: OpQueue, ending: String? = null) = queue.sealHeld(keys, failed = setOfNotNull(ending), clock = clock)

    private companion object {
        const val QUIET_MS = 2_000L
        const val FIRST_RETRY_MS = 5_000L
        const val MAX_RETRY_MS = 5 * 60_000L
        const val COPY_BUFFER = 1 shl 20
        const val TEMP = "parts"

        /** Ends the name of a copy of a vault's file while it is being made. */
        const val FILLING = ".filling"

        /** Ends the name of a draft's mark. */
        const val WRITING = ".writing"
    }
}

/** The type the vault stores for a name, from its extension; the phone asks the system the same way. */
internal fun mimeOf(name: String): String? = URLConnection.guessContentTypeFromName(name)

/** truncate(2): shorter cuts, longer pads with zeros, which FileChannel.truncate alone does not do. */
private fun FileChannel.truncateOrExtend(size: Long) {
    if (size < size()) truncate(size) else if (size > size()) write(ByteBuffer.wrap(ByteArray(1)), size - 1)
}
