package me.esdex.coffer.desktop

import me.esdex.coffer.desktop.vault.log
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG

/**
 * No core dump of this process, whatever the system is set to: after a crash systemd keeps the memory on the disk, and
 * with it the vault's keys and what was read from it (audit 4, D4-6). The same flag keeps the user's other processes from
 * reading its memory (ptrace, /proc/<pid>/mem). Programs it starts are not bound by it: the kernel resets the flag there.
 */
object CoreDumps {
    private const val PR_SET_DUMPABLE = 4

    fun forbid() {
        runCatching {
            val linker = Linker.nativeLinker()
            val prctl = linker.downcallHandle(
                linker.defaultLookup().find("prctl").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG),
                Linker.Option.firstVariadicArg(1),
            )
            check(prctl.invokeWithArguments(PR_SET_DUMPABLE, 0L, 0L, 0L, 0L) == 0) { "refused" }
        }.onFailure { log("core dumps could not be turned off (${it.javaClass.simpleName})") }
    }
}
