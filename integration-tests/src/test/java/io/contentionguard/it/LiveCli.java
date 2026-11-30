package io.contentionguard.it;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

final class LiveCli implements AutoCloseable {
    private record Reply(String text, boolean complete) {
    }

    private final Process process;
    private final BufferedWriter input;
    private final LinkedBlockingQueue<Reply> replies = new LinkedBlockingQueue<>();
    private long commandNanos;

    LiveCli(Phase2Server server) throws IOException {
        process = server.client().start();
        input = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), UTF_8));
        Thread.startVirtualThread(this::readReplies);
    }

    void awaitStartup() throws InterruptedException {
        assertEquals("ContentionGuard. Type help for commands.", awaitReply());
    }

    String command(String... lines) throws IOException, InterruptedException {
        long started = System.nanoTime();
        input.write(String.join("\n", lines));
        input.newLine();
        input.flush();
        String response = awaitReply();
        commandNanos += System.nanoTime() - started;
        return response;
    }

    long commandNanos() {
        return commandNanos;
    }

    void finish(int expectedExit) throws IOException, InterruptedException {
        input.write("exit");
        input.newLine();
        input.flush();
        assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Client did not exit");
        assertEquals(expectedExit, process.exitValue(), "Client exit code");
    }

    private String awaitReply() throws InterruptedException {
        Reply reply = replies.poll(10, TimeUnit.SECONDS);
        assertNotNull(reply, "Timed out waiting for a CLI response");
        assertTrue(reply.complete(), () -> "Client closed its output before completing a command: " + reply.text());
        return reply.text();
    }

    private void readReplies() {
        var text = new StringBuilder();
        try (var output = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8))) {
            String line;
            while ((line = output.readLine()) != null) {
                if (line.equals("[CLI-READY]")) {
                    replies.add(new Reply(text.toString().strip(), true));
                    text.setLength(0);
                } else {
                    text.append(line).append('\n');
                }
            }
        } catch (IOException failure) {
            text.append(failure);
        }
        replies.add(new Reply(text.toString().strip(), false));
    }

    @Override
    public void close() throws IOException, InterruptedException {
        try {
            input.close();
        } finally {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Could not terminate Client JVM");
            }
        }
    }
}
