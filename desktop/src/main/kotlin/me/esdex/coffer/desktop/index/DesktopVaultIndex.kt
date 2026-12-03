package me.esdex.coffer.desktop.index

import androidx.room.Room
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.esdex.coffer.core.index.IndexDatabase
import me.esdex.coffer.core.index.IndexDatabase_Impl
import me.esdex.coffer.core.index.IndexPlatform
import me.esdex.coffer.core.index.RoomVaultIndex
import me.esdex.coffer.desktop.vault.log
import java.io.File
import java.nio.file.Files

/**
 * The desktop's index: the same Room database as the phone's, in [file], encrypted with [key] by
 * [SqlCipherDriver] (audit 1, M9).
 */
fun desktopVaultIndex(file: File, key: ByteArray): RoomVaultIndex {
    val db = Room.databaseBuilder<IndexDatabase>(name = file.path, factory = { IndexDatabase_Impl() })
        .setDriver(SqlCipherDriver(key))
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
    return RoomVaultIndex(
        db,
        object : IndexPlatform {
            // Room's own transaction API: what room-ktx's withTransaction is on Android.
            override suspend fun <R> transaction(block: suspend () -> R): R =
                db.useWriterConnection { connection -> connection.immediateTransaction { block() } }
        },
    )
}

/**
 * The index in [file], or a new one if [key] does not open it, as when the keyring was lost or replaced and made a key
 * of its own: it is rebuilt from Saved Messages, where it would otherwise never open again (audit 4, D4-5). The old one
 * is kept beside it ([unreadableIndex]) until the vault is forgotten: the keyring may come back.
 */
fun openOrRebuildIndex(file: File, key: ByteArray): RoomVaultIndex {
    val index = desktopVaultIndex(file, key)
    if (!file.exists()) return index
    val failure = runCatching { runBlocking { index.lastApplied() } }.exceptionOrNull()
    // Anything else, a disk error for one, is no word about the key.
    if (generateSequence(failure) { it.cause }.none { "SQLITE_NOTADB" in it.message.orEmpty() }) return index
    index.close()
    log("the index does not open with the keyring's key; rebuilding it")
    val old = unreadableIndex(file)
    for (suffix in listOf("", "-wal")) {
        File(old.path + suffix).delete()
        val from = File(file.path + suffix)
        if (from.exists()) Files.move(from.toPath(), File(old.path + suffix).toPath())
    }
    File(file.path + "-shm").delete()
    return desktopVaultIndex(file, key)
}

/** Where [openOrRebuildIndex] puts an index no key opens. */
fun unreadableIndex(file: File) = File(file.path + ".unreadable")
