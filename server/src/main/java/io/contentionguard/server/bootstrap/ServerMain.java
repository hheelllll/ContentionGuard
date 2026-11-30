package io.contentionguard.server.bootstrap;

import io.contentionguard.server.config.ServerConfig;
import io.contentionguard.server.controller.ApiRoutes;
import io.contentionguard.server.controller.Probes;
import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class ServerMain {
    private static final Logger LOG = LoggerFactory.getLogger(ServerMain.class);

    private ServerMain() {
    }

    public static void main(String[] args) {
        try {
            ServerConfig config = ServerConfig.from(System.getenv());
            Path control = null;
            if (args.length == 2 && "--control-dir".equals(args[0]) && Files.isDirectory(Path.of(args[1]))) {
                control = Path.of(args[1]);
            } else if (args.length != 0) {
                throw new IllegalArgumentException("Usage: java -jar server-exec.jar [--control-dir DIRECTORY]");
            }
            serve(config, control);
        } catch (IllegalArgumentException invalid) {
            System.err.println("Configuration error: " + invalid.getMessage());
            System.exit(2);
        } catch (Exception failure) {
            LOG.error("Server startup or lifecycle failed ({}). Check the bind address, port and control directory.",
                    failure.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static void serve(ServerConfig config, Path control) throws Exception {
        var stopping = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        Thread hook = new Thread(() -> {
            stopping.countDown();
            try {
                closed.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "graceful-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try (var pool = DatabasePool.open(config)) {
            var app = Javalin.create(options -> {
                options.showJavalinBanner = false;
                options.jetty.modifyServer(server -> server.setStopTimeout(5000));
            });
            Probes.register(app, pool);
            ApiRoutes.register(app, pool);
            try {
                app.start(config.host(), config.port());
                if (control != null) {
                    Files.createFile(control.resolve("started"));
                    while (!Files.exists(control.resolve("stop"))
                            && !stopping.await(200, TimeUnit.MILLISECONDS)) {
                        // Observe only this launch's private control directory.
                    }
                } else {
                    stopping.await();
                }
            } finally {
                app.stop();
            }
        } finally {
            closed.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException alreadyStopping) {
                // The VM has already started its shutdown hooks.
            }
        }
    }
}
