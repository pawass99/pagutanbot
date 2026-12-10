package com.ibot.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ibot.common.Common.ConfigLoader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkerConfigTest {
    @Test
    void loadsLocalhostDefaults() throws IOException {
        WorkerConfig config = WorkerConfig.load(
                new ConfigLoader(Path.of("config/missing-worker.properties"), Map.of()));

        assertEquals("127.0.0.1", config.coordinatorHost());
        assertEquals(9090, config.coordinatorPort());
        assertEquals(2, config.workerThreads());
    }

    @Test
    void environmentCanOverrideWorkerAndLanSettings() throws IOException {
        WorkerConfig config = WorkerConfig.load(new ConfigLoader(
                Path.of("config/missing-worker.properties"),
                Map.of("COORDINATOR_HOST", "192.168.43.10", "WORKER_ID", "worker-laptop-b")));

        assertEquals("192.168.43.10", config.coordinatorHost());
        assertEquals("worker-laptop-b", config.workerId());
    }

    @Test
    void blankWorkerIdFallsBackToHostnameOrDocumentedDefault() throws IOException {
        String expectedId;
        try {
            expectedId = InetAddress.getLocalHost().getHostName();
            if (expectedId.isBlank()) {
                expectedId = "worker-default";
            }
        } catch (UnknownHostException e) {
            expectedId = "worker-default";
        }
        WorkerConfig config = WorkerConfig.load(new ConfigLoader(
                Path.of("config/missing-worker.properties"), Map.of("WORKER_ID", "  ")));

        assertEquals(expectedId, config.workerId());
        assertFalse(config.workerId().isBlank());
    }

    @Test
    void rejectsInvalidPortThreadCountAndTimeout() {
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerConfig("id", "localhost", 0, 2, Path.of("tmp"), "yt-dlp", "ffmpeg", 120));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerConfig("id", "localhost", 9090, 0, Path.of("tmp"), "yt-dlp", "ffmpeg", 120));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkerConfig("id", "localhost", 9090, 2, Path.of("tmp"), "yt-dlp", "ffmpeg", 9));
    }
}
