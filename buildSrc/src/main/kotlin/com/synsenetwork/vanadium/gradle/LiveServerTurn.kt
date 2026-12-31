package com.synsenetwork.vanadium.gradle

import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/**
 * This build's turn to run live servers. One server runs at a time on the machine, whichever worktree or clone it belongs
 * to: two would take each other's memory and spoil each other's measurements. The turn ends with the build, or with the process
 * that has it. A server holds a part of the lock itself (`LiveServer.takeTurn`), since it can outlive its build.
 */
abstract class LiveServerTurn : BuildService<LiveServerTurn.Parameters>, AutoCloseable {
    interface Parameters : BuildServiceParameters {
        val lockFile: RegularFileProperty
    }

    private var lock: FileChannel? = null

    @Synchronized
    fun await() {
        if (lock != null) return
        val channel = FileChannel.open(parameters.lockFile.get().asFile.toPath(), CREATE, WRITE)
        lock = channel
        lock(channel, BUILD_PART)
        lock(channel, SERVER_PART).release()
    }

    private fun lock(channel: FileChannel, part: Long): FileLock {
        val free = channel.tryLock(part, 1, false)
        if (free != null) return free
        Logging.getLogger(LiveServerTurn::class.java).lifecycle("Another live server is running; waiting until it has finished")
        return channel.lock(part, 1, false)
    }

    override fun close() {
        lock?.close()
    }

    /** The bytes of the lock file that a build and its server lock. */
    private companion object {
        const val BUILD_PART = 0L
        const val SERVER_PART = 1L
    }
}
