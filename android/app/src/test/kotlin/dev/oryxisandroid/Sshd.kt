package dev.oryxisandroid

import java.io.File
import java.net.ServerSocket
import java.net.Socket

/** A real OpenSSH server on a free local port, taking one key. [options] are
 *  more lines for its configuration. */
class Sshd(private val dir: File, authorizedKey: String, options: String = "") : AutoCloseable {
    val port = ServerSocket(0).use { it.localPort }
    val user: String = System.getProperty("user.name")
    private val process: Process

    /** How many clients it serves right now, each with a process of its own. */
    fun connections(): Int {
        val pid = dir.resolve("pid").readText().trim()
        return File("/proc/$pid/task/$pid/children").readText().split(' ').count { it.isNotBlank() }
    }

    /** Breaks off every connection, as a lost network does. */
    fun cut() {
        val pid = dir.resolve("pid").readText().trim()
        File("/proc/$pid/task/$pid/children").readText().split(' ').filter { it.isNotBlank() }
            .forEach { ProcessBuilder("kill", "-9", it).start().waitFor() }
    }

    init {
        val hostKey = dir.resolve("host_key")
        check(ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", hostKey.path).start().waitFor() == 0)
        dir.resolve("authorized_keys").writeText(authorizedKey + "\n")
        dir.resolve("sshd_config").writeText(
            """
            Port $port
            ListenAddress 127.0.0.1
            HostKey $hostKey
            AuthorizedKeysFile $dir/authorized_keys
            PidFile $dir/pid
            StrictModes no
            PasswordAuthentication no
            KbdInteractiveAuthentication no
            UsePAM no
            PermitRootLogin yes
            Subsystem sftp internal-sftp
            """.trimIndent() + "\n$options\n",
        )
        // Started by root, it wants this directory.
        File("/run/sshd").mkdirs()
        process = ProcessBuilder("/usr/sbin/sshd", "-D", "-e", "-f", dir.resolve("sshd_config").path)
            .redirectErrorStream(true).redirectOutput(dir.resolve("log")).start()
        val deadline = System.nanoTime() + 10_000_000_000
        while (runCatching { Socket("127.0.0.1", port).close() }.isFailure) {
            check(System.nanoTime() < deadline) { "sshd did not start: ${dir.resolve("log").readText()}" }
            Thread.sleep(50)
        }
    }

    override fun close() {
        process.destroy()
        process.waitFor()
    }
}
