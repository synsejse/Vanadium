package com.synsenetwork.vanadium.gradle;

import org.gradle.api.services.BuildServiceRegistry;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class LiveServerTurnTest {
    /** What {@code LiveServer.takeTurn} does. */
    private static final String SERVER = """
            import java.nio.channels.FileChannel;
            import java.nio.file.Path;
            import java.nio.file.StandardOpenOption;

            class Server {
                public static void main(String[] args) throws Exception {
                    try (FileChannel channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE)) {
                        channel.lock(1, 1, false);
                        System.out.println("running");
                        System.in.read();
                    }
                }
            }
            """;

    @TempDir
    private Path directory;

    private LiveServerTurn turn(Path file) {
        BuildServiceRegistry services = ProjectBuilder.builder().withProjectDir(this.directory.toFile()).build()
                .getGradle().getSharedServices();
        return services.registerIfAbsent("turn", LiveServerTurn.class,
                service -> service.getParameters().getLockFile().set(file.toFile())).get();
    }

    @Test
    void aTurnKeepsOthersOutUntilItEnds() throws Exception {
        Path file = this.directory.resolve("live-server.lock");
        LiveServerTurn turn = this.turn(file);
        turn.await();
        // A build's later live runs have the turn already.
        turn.await();
        try (FileChannel other = FileChannel.open(file, StandardOpenOption.WRITE)) {
            // Another process would get null here; within one the JVM objects.
            assertThrows(OverlappingFileLockException.class, other::tryLock);
            turn.close();
            assertNotNull(other.tryLock(), "the turn did not end");
        }
    }

    /** The server is a process of its own: within one, the JVM objects instead of waiting. */
    @Test
    void aServerThatOutlivesItsBuildKeepsTheNextOneWaiting() throws Exception {
        Path file = this.directory.resolve("live-server.lock");
        Path source = Files.writeString(this.directory.resolve("Server.java"), SERVER);
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process server = new ProcessBuilder(java.toString(), source.toString(), file.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertEquals("running", server.inputReader().readLine());
            LiveServerTurn turn = this.turn(file);
            CompletableFuture<Void> waiting = CompletableFuture.runAsync(turn::await);
            assertThrows(TimeoutException.class, () -> waiting.get(500, TimeUnit.MILLISECONDS));
            server.getOutputStream().close();
            waiting.get(20, TimeUnit.SECONDS);
            turn.close();
        } finally {
            server.destroyForcibly();
        }
    }
}
