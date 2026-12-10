package com.ibot.worker;

import com.ibot.common.Common.ConfigLoader;
import com.ibot.common.Common.DownloadJob;
import com.ibot.common.Common.DownloadResultHeader;
import com.ibot.common.Common.ProtocolConstants;
import com.ibot.common.Common.WorkerAuthenticator;
import com.ibot.common.Common.WorkerProtocol;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Worker {
    private static final Logger LOGGER = LoggerFactory.getLogger(Worker.class);

    private Worker() {
    }

    public static void main(String[] args) throws IOException {
        ConfigLoader configLoader = ConfigLoader.fromArgs(args, "worker");
        WorkerConfig config = WorkerConfig.load(configLoader);
        config.requireWorkerAuthToken();
        Files.createDirectories(config.tempDir());
        Downloader downloader = new Downloader(config.ytDlpPath(), config.tempDir(),
                config.downloadTimeoutSeconds(), ProtocolConstants.MAX_RESULT_BYTES);
        List<WorkerClient> clients = new ArrayList<>();
        ExecutorService workers = Executors.newFixedThreadPool(config.workerThreads());
        for (int i = 0; i < config.workerThreads(); i++) {
            WorkerClient client = new WorkerClient(config.workerId(), config.workerAuthToken(), config.coordinatorHost(),
                    config.coordinatorPort(), config.downloadTimeoutSeconds(), downloader);
            clients.add(client);
            workers.submit(client);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            clients.forEach(WorkerClient::close);
            workers.shutdownNow();
        }, "ibot-worker-shutdown"));
        LOGGER.info("Worker started: workerId={} coordinator={}:{} threads={} tempDir={} ytDlpPath={}",
                config.workerId(), config.coordinatorHost(), config.coordinatorPort(), config.workerThreads(),
                config.tempDir(), config.ytDlpPath());
    }
}

record WorkerConfig(
        String workerId,
        String workerAuthToken,
        String coordinatorHost,
        int coordinatorPort,
        int workerThreads,
        Path tempDir,
        String ytDlpPath,
        String ffmpegPath,
        int downloadTimeoutSeconds) {

    public WorkerConfig {
        workerId = workerId == null || workerId.isBlank() ? localWorkerId() : workerId;
        Objects.requireNonNull(coordinatorHost, "coordinatorHost");
        Objects.requireNonNull(tempDir, "tempDir");
        Objects.requireNonNull(ytDlpPath, "ytDlpPath");
        Objects.requireNonNull(ffmpegPath, "ffmpegPath");
        if (coordinatorPort < 1 || coordinatorPort > 65535) {
            throw new IllegalArgumentException("coordinator.port must be between 1 and 65535");
        }
        if (workerThreads < 1 || workerThreads > 32) {
            throw new IllegalArgumentException("worker.threads must be between 1 and 32");
        }
        if (downloadTimeoutSeconds < 10) {
            throw new IllegalArgumentException("worker.download.timeout.seconds must be at least 10");
        }
    }

    public WorkerConfig(String workerId, String coordinatorHost, int coordinatorPort, int workerThreads,
            Path tempDir, String ytDlpPath, String ffmpegPath, int downloadTimeoutSeconds) {
        this(workerId, "", coordinatorHost, coordinatorPort, workerThreads, tempDir, ytDlpPath,
                ffmpegPath, downloadTimeoutSeconds);
    }

    public void requireWorkerAuthToken() {
        if (workerAuthToken == null || workerAuthToken.length() < 32
                || !workerAuthToken.equals(workerAuthToken.trim()) || workerAuthToken.startsWith("REPLACE_")) {
            throw new IllegalArgumentException("worker.auth.token must be at least 32 characters");
        }
    }

    public static WorkerConfig load(ConfigLoader config) {
        return new WorkerConfig(
                config.getString("worker.id", "WORKER_ID", ""),
                config.getString("worker.auth.token", "WORKER_AUTH_TOKEN", ""),
                config.getString("coordinator.host", "COORDINATOR_HOST", "127.0.0.1"),
                config.getInt("coordinator.port", "COORDINATOR_PORT", ProtocolConstants.DEFAULT_COORDINATOR_PORT),
                config.getInt("worker.threads", "WORKER_THREADS", 2),
                Path.of(config.getString("worker.temp.dir", "WORKER_TEMP_DIR", "./tmp/worker")),
                config.getString("tools.ytdlp.path", "TOOLS_YTDLP_PATH", "yt-dlp"),
                config.getString("tools.ffmpeg.path", "TOOLS_FFMPEG_PATH", "ffmpeg"),
                config.getInt("worker.download.timeout.seconds", "WORKER_DOWNLOAD_TIMEOUT_SECONDS", 120));
    }

    private static String localWorkerId() {
        try {
            String hostname = InetAddress.getLocalHost().getHostName();
            return hostname.isBlank() ? "worker-default" : hostname;
        } catch (UnknownHostException e) {
            return "worker-default";
        }
    }
}

final class WorkerClient implements Runnable, AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(WorkerClient.class);
    private final String workerId;
    private final String workerAuthToken;
    private final String host;
    private final int port;
    private final int timeoutSeconds;
    private final Downloader downloader;
    private volatile boolean running = true;
    private volatile Socket activeSocket;

    public WorkerClient(String workerId, String workerAuthToken, String host, int port, int timeoutSeconds,
            Downloader downloader) {
        this.workerId = workerId;
        this.workerAuthToken = workerAuthToken;
        this.host = host;
        this.port = port;
        this.timeoutSeconds = timeoutSeconds;
        this.downloader = downloader;
    }

    @Override
    public void run() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try (Socket socket = new Socket()) {
                activeSocket = socket;
                socket.connect(new InetSocketAddress(host, port), 5_000);
                DataInputStream input = new DataInputStream(socket.getInputStream());
                DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                byte[] challenge = WorkerProtocol.readAuthChallenge(input);
                WorkerProtocol.writeAuthResponse(output,
                        WorkerAuthenticator.createResponse(workerAuthToken, challenge));
                LOGGER.info("Worker {} connected to coordinator {}:{}", workerId, host, port);
                while (running && !Thread.currentThread().isInterrupted()) {
                    DownloadJob job = WorkerProtocol.readJob(input);
                    socket.setSoTimeout(socketTimeoutMillis());
                    process(job, input, output);
                    socket.setSoTimeout(0);
                }
            } catch (IOException e) {
                if (running) {
                    LOGGER.warn("Worker {} lost coordinator connection: {}", workerId, e.getClass().getSimpleName());
                }
            } finally {
                activeSocket = null;
            }
            if (running && !Thread.currentThread().isInterrupted()) {
                try {
                    TimeUnit.SECONDS.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void process(DownloadJob job, DataInputStream input, DataOutputStream output) throws IOException {
        Downloader.DownloadedFile result;
        try {
            result = downloader.download(job);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Worker interrupted", e);
        } catch (IOException e) {
            LOGGER.warn("Download job {} failed: {}", job.id(), e.getClass().getSimpleName());
            WorkerProtocol.writeFailure(output, "Unduhan gagal. Periksa tautan dan coba lagi.");
            return;
        }

        Path path = result.path();
        try {
            WorkerProtocol.writeResultHeader(output,
                    new DownloadResultHeader(path.getFileName().toString(), result.size(), result.caption()));
            try (InputStream file = Files.newInputStream(path)) {
                WorkerProtocol.copyFile(file, output, result.size(), ProtocolConstants.MAX_RESULT_BYTES);
            }
            WorkerProtocol.writeFileEnd(output);
            LOGGER.info("Download job {} transferred ({} bytes)", job.id(), result.size());
        } finally {
            Files.deleteIfExists(path);
        }
    }

    private int socketTimeoutMillis() {
        return (int) Math.min(600_000L, (timeoutSeconds + 60L) * 1_000L);
    }

    @Override
    public void close() {
        running = false;
        Socket socket = activeSocket;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Closing the active socket interrupts a blocked protocol read during shutdown.
            }
        }
    }
}
