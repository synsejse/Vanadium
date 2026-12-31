package com.synsenetwork.vanadium.gradle

import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.io.TempDir

class LiveServerTurnTest {
    @TempDir lateinit var directory: Path

    private fun turn(file: Path): LiveServerTurn {
        val services = ProjectBuilder.builder().withProjectDir(directory.toFile()).build().gradle.sharedServices
        return services.registerIfAbsent("turn", LiveServerTurn::class.java) { parameters.lockFile.set(file.toFile()) }.get()
    }

    @Test
    fun aTurnKeepsOthersOutUntilItEnds() {
        val file = directory.resolve("live-server.lock")
        val turn = turn(file)
        turn.await()
        // A build's later live runs have the turn already.
        turn.await()
        FileChannel.open(file, WRITE).use { other ->
            // Another process would get null here; within one the JVM objects.
            assertFailsWith<OverlappingFileLockException> { other.tryLock() }
            turn.close()
            assertNotNull(other.tryLock(), "the turn did not end")
        }
    }

    /** What `LiveServer.takeTurn` does, in a process of its own: within one, the JVM objects instead of waiting. */
    @Test
    fun aServerThatOutlivesItsBuildKeepsTheNextOneWaiting() {
        val file = directory.resolve("live-server.lock")
        val source = directory.resolve("Server.java").toFile()
        source.writeText("""
            import java.nio.channels.FileChannel;
            import java.nio.file.Path;
            import java.nio.file.StandardOpenOption;

            class Server {
                public static void main(String[] args) throws Exception {
                    try (FileChannel channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                        channel.lock(1, 1, false);
                        System.out.println("running");
                        System.in.read();
                    }
                }
            }
        """.trimIndent())
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val server = ProcessBuilder("$java", "$source", "$file").redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            assertEquals("running", server.inputReader().readLine())
            val turn = turn(file)
            val waiting = CompletableFuture.runAsync(turn::await)
            assertFailsWith<TimeoutException> { waiting.get(500, TimeUnit.MILLISECONDS) }
            server.outputStream.close()
            waiting.get(20, TimeUnit.SECONDS)
            turn.close()
        } finally {
            server.destroyForcibly()
        }
    }
}
