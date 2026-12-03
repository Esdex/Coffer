package me.esdex.coffer.desktop

import me.esdex.coffer.desktop.drive.DriveTree
import me.esdex.coffer.desktop.drive.VaultDrive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * In a process of its own, and asked of the kernel from outside: /proc/<pid>/environ belongs to the user while the process
 * may be dumped, and to root once it may not (proc(5)).
 */
class CoreDumpsTest {
    private fun <T> child(vararg args: String, check: (pid: Long, said: String?) -> T): T {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), CoreDumpsChild::class.java.name, *args)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        return try {
            check(process.pid(), process.inputStream.bufferedReader().readLine())
        } finally {
            // Its end of the pipe closes: the child ends by itself, its drive unmounted.
            process.outputStream.close()
            process.waitFor()
        }
    }

    private fun owner(pid: Long) = Files.getAttribute(Path.of("/proc/$pid/environ"), "unix:uid") as Int

    private val user = Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Int

    @Test
    fun theKernelTakesTheProcessForOneNotToBeDumped() {
        child("plain") { pid, said ->
            assertEquals("ready", said)
            assertEquals("the check tells the two apart", user, owner(pid))
        }
        child("forbid") { pid, said ->
            assertEquals("ready", said)
            assertNotEquals(user, owner(pid))
        }
    }

    @Test
    fun theDriveMountsAndProgramsStartAllTheSame() {
        assumeTrue("no FUSE here", File("/dev/fuse").exists())
        val at = Files.createTempDirectory(Path.of("build").toAbsolutePath().also(Files::createDirectories), "dumps")
        child("forbid", at.toString()) { _, said ->
            assertEquals("mounted 0", said)
            assertEquals("fuse.coffer", Files.getFileStore(at).type())
        }
        assertEquals("unmounted", false, Files.exists(at))
    }
}

object CoreDumpsChild {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args[0] == "forbid") CoreDumps.forbid()
        val drive = args.getOrNull(1)?.let { VaultDrive.mount(Path.of(it), { DriveTree.EMPTY }, { null }, { null }, Path.of("build")) }
        println(if (drive == null) "ready" else "mounted ${ProcessBuilder("ls", args[1]).start().waitFor()}")
        System.`in`.read()
        drive?.close()
    }
}
