package com.ibot.coordinator;

import com.ibot.common.Common.ConfigLoader;
import com.ibot.common.Common.DownloadJob;
import com.ibot.common.Common.DownloadResultHeader;
import com.ibot.common.Common.ProtocolConstants;
import com.ibot.common.Common.WorkerAuthenticator;
import com.ibot.common.Common.WorkerProtocol;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.telegram.telegrambots.longpolling.TelegramBotsLongPollingApplication;

public final class Coordinator {
    private static final Logger LOGGER = LoggerFactory.getLogger(Coordinator.class);

    private Coordinator() {
    }

    public static void main(String[] args) throws Exception {
        ConfigLoader configLoader = ConfigLoader.fromArgs(args, "coordinator");
        CoordinatorConfig config = CoordinatorConfig.load(configLoader);
        if (config.telegramBotToken() == null || config.telegramBotToken().isBlank()) {
            throw new IllegalArgumentException("telegram.bot.token must be configured");
        }
        config.requireWorkerAuthToken();
        Files.createDirectories(config.tempDir());
        DownloadDispatcher dispatcher = new DownloadDispatcher(32);
        TelegramBot bot = new TelegramBot(config.telegramBotToken(), dispatcher);
        long maxBytes = Math.min((long) config.maxFileSizeMb() * 1024 * 1024,
                ProtocolConstants.MAX_RESULT_BYTES);
        CoordinatorServer server = new CoordinatorServer(config.bindHost(), config.port(), config.workerAuthToken(),
                dispatcher, config.tempDir(), maxBytes, bot);
        TelegramBotsLongPollingApplication telegram = new TelegramBotsLongPollingApplication();
        Thread shutdown = new Thread(() -> {
            server.close();
            try {
                telegram.close();
            } catch (Exception e) {
                LOGGER.warn("Telegram polling shutdown failed: {}", e.getClass().getSimpleName());
            }
        }, "ibot-coordinator-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdown);
        try {
            server.start();
            telegram.registerBot(config.telegramBotToken(), bot);
            LOGGER.info("TelegramBot started: workerPort={} tempDir={} maxFileSizeMb={}",
                    config.port(), config.tempDir(), maxBytes / (1024 * 1024));
            new CountDownLatch(1).await();
        } finally {
            server.close();
            try {
                telegram.close();
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (IllegalStateException ignored) {
                    // JVM shutdown already started; the registered hook is closing the services.
                }
            }
        }
    }
}

record CoordinatorConfig(
        String telegramBotToken,
        String workerAuthToken,
        String bindHost,
        int port,
        Path tempDir,
        int maxFileSizeMb) {

    public CoordinatorConfig {
        Objects.requireNonNull(bindHost, "bindHost");
        Objects.requireNonNull(tempDir, "tempDir");
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("coordinator.port must be between 1 and 65535");
        }
        if (maxFileSizeMb < 1 || maxFileSizeMb > 48) {
            throw new IllegalArgumentException("telegram.max.file.size.mb must be between 1 and 48");
        }
    }

    public CoordinatorConfig(String telegramBotToken, String bindHost, int port, Path tempDir, int maxFileSizeMb) {
        this(telegramBotToken, "", bindHost, port, tempDir, maxFileSizeMb);
    }

    public void requireWorkerAuthToken() {
        if (workerAuthToken == null || workerAuthToken.length() < 32
                || !workerAuthToken.equals(workerAuthToken.trim()) || workerAuthToken.startsWith("REPLACE_")) {
            throw new IllegalArgumentException("worker.auth.token must be at least 32 characters");
        }
    }

    public static CoordinatorConfig load(ConfigLoader config) {
        return new CoordinatorConfig(
                config.getString("telegram.bot.token", "TELEGRAM_BOT_TOKEN", ""),
                config.getString("worker.auth.token", "WORKER_AUTH_TOKEN", ""),
                config.getString("coordinator.bind.host", "COORDINATOR_BIND_HOST", "0.0.0.0"),
                config.getInt("coordinator.port", "COORDINATOR_PORT", ProtocolConstants.DEFAULT_COORDINATOR_PORT),
                Path.of(config.getString("coordinator.temp.dir", "COORDINATOR_TEMP_DIR", "./tmp/coordinator")),
                config.getInt("telegram.max.file.size.mb", "TELEGRAM_MAX_FILE_SIZE_MB", 48));
    }
}

final class CoordinatorServer implements AutoCloseable {
    // shortcut: TCP is plaintext; keep workers on a trusted LAN and add TLS before using untrusted networks.
    private static final Logger LOGGER = LoggerFactory.getLogger(CoordinatorServer.class);
    private static final int MAX_WORKER_CONNECTIONS = 32;
    private static final int AUTH_TIMEOUT_MILLIS = 5_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String bindHost;
    private final int port;
    private final String workerAuthToken;
    private final DownloadDispatcher dispatcher;
    private final java.nio.file.Path tempDir;
    private final long maxBytes;
    private final WorkerSession.ResultListener listener;
    private final Semaphore connectionSlots = new Semaphore(MAX_WORKER_CONNECTIONS);
    private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();
    private final ExecutorService sessions = Executors.newFixedThreadPool(MAX_WORKER_CONNECTIONS);
    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptor;

    public CoordinatorServer(String bindHost, int port, String workerAuthToken, DownloadDispatcher dispatcher,
            java.nio.file.Path tempDir, long maxBytes, WorkerSession.ResultListener listener) {
        this.bindHost = bindHost;
        this.port = port;
        this.workerAuthToken = workerAuthToken;
        this.dispatcher = dispatcher;
        this.tempDir = tempDir;
        this.maxBytes = Math.min(maxBytes, ProtocolConstants.MAX_RESULT_BYTES);
        this.listener = listener;
    }

    public int localPort() {
        if (serverSocket == null) {
            throw new IllegalStateException("Coordinator server is not started");
        }
        return serverSocket.getLocalPort();
    }

    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(bindHost, port));
        running = true;
        acceptor = new Thread(this::acceptConnections, "ibot-coordinator-socket");
        acceptor.start();
        LOGGER.info("Coordinator worker socket listening on {}:{}", bindHost, port);
    }

    private void acceptConnections() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                handleConnection(socket);
            } catch (IOException e) {
                if (running) {
                    LOGGER.warn("Worker accept failed: {}", e.getClass().getSimpleName());
                }
            }
        }
    }

    private void handleConnection(Socket socket) throws IOException {
        if (!connectionSlots.tryAcquire()) {
            socket.close();
            return;
        }
        boolean handedToSession = false;
        try {
            if (!authenticate(socket)) {
                LOGGER.warn("Rejected unauthenticated worker connection");
                return;
            }
            socket.setSoTimeout(300_000);
            activeSockets.add(socket);
            sessions.submit(new WorkerSession(socket, dispatcher, tempDir, maxBytes, listener, () -> {
                activeSockets.remove(socket);
                connectionSlots.release();
            }));
            handedToSession = true;
        } finally {
            if (!handedToSession) {
                try {
                    socket.close();
                } finally {
                    connectionSlots.release();
                }
            }
        }
    }

    private boolean authenticate(Socket socket) throws IOException {
        socket.setSoTimeout(AUTH_TIMEOUT_MILLIS);
        byte[] challenge = new byte[ProtocolConstants.AUTH_CHALLENGE_BYTES];
        RANDOM.nextBytes(challenge);
        DataInputStream input = new DataInputStream(socket.getInputStream());
        DataOutputStream output = new DataOutputStream(socket.getOutputStream());
        WorkerProtocol.writeAuthChallenge(output, challenge);
        byte[] response = WorkerProtocol.readAuthResponse(input);
        return WorkerAuthenticator.verifyResponse(workerAuthToken, challenge, response);
    }

    @Override
    public synchronized void close() {
        running = false;
        dispatcher.close();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // Closing the server socket interrupts the accept loop.
            }
        }
        for (Socket socket : activeSockets) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Closing active sessions interrupts pending reads during shutdown.
            }
        }
        sessions.shutdownNow();
    }
}

final class DownloadDispatcher implements AutoCloseable {
    private final ArrayBlockingQueue<DownloadJob> jobs;
    private volatile boolean closed;

    public DownloadDispatcher(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be at least 1");
        }
        jobs = new ArrayBlockingQueue<>(capacity);
    }

    public boolean submit(DownloadJob job) {
        return !closed && jobs.offer(job);
    }

    public DownloadJob take() throws InterruptedException {
        while (!closed) {
            DownloadJob job = jobs.poll(500, TimeUnit.MILLISECONDS);
            if (job != null) {
                return job;
            }
        }
        throw new InterruptedException("Dispatcher is closed");
    }

    @Override
    public void close() {
        closed = true;
        jobs.clear();
    }
}

final class WorkerSession implements Runnable {
    private static final Logger LOGGER = LoggerFactory.getLogger(WorkerSession.class);
    private final Socket socket;
    private final DownloadDispatcher dispatcher;
    private final Path tempDir;
    private final long maxBytes;
    private final ResultListener listener;
    private final Runnable onClose;

    public WorkerSession(Socket socket, DownloadDispatcher dispatcher, Path tempDir, long maxBytes,
            ResultListener listener, Runnable onClose) {
        this.socket = socket;
        this.dispatcher = dispatcher;
        this.tempDir = tempDir;
        this.maxBytes = Math.min(maxBytes, ProtocolConstants.MAX_RESULT_BYTES);
        this.listener = listener;
        this.onClose = onClose;
    }

    @Override
    public void run() {
        DownloadJob activeJob = null;
        try (socket) {
            socket.setSoTimeout(300_000);
            DataInputStream input = new DataInputStream(socket.getInputStream());
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            while (!Thread.currentThread().isInterrupted()) {
                activeJob = dispatcher.take();
                WorkerProtocol.writeJob(output, activeJob);
                WorkerProtocol.WorkerReply reply = WorkerProtocol.readWorkerReply(input);
                if (!reply.succeeded()) {
                    listener.failed(activeJob, reply.failureMessage());
                    activeJob = null;
                    continue;
                }
                DownloadResultHeader header = reply.resultHeader();
                if (header.fileSize() < 1 || header.fileSize() > maxBytes) {
                    throw new IOException("Worker result exceeds the configured file-size limit");
                }
                Path received = Files.createTempFile(tempDir, activeJob.id() + "-", suffix(header.fileName()));
                try {
                    try (var file = Files.newOutputStream(received)) {
                        WorkerProtocol.copyFile(input, file, header.fileSize(), maxBytes);
                    }
                    WorkerProtocol.readFileEnd(input);
                    try {
                        listener.completed(activeJob, received, header);
                    } catch (Exception uploadEx) {
                        // ponytail: Telegram upload failure should not kill the worker session.
                        listener.failed(activeJob, "Gagal mengirim hasil ke Telegram.");
                    }
                } finally {
                    Files.deleteIfExists(received);
                }
                activeJob = null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (activeJob != null) {
                listener.failed(activeJob, "Worker terputus atau hasil unduhan tidak dapat diproses.");
            }
            LOGGER.warn("Worker session ended: {}", e.getClass().getSimpleName());
        } finally {
            onClose.run();
        }
    }

    private static String suffix(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return ".bin";
        }
        String extension = fileName.substring(dot).toLowerCase(Locale.ROOT);
        return extension.matches("\\.[a-z0-9]{1,10}") ? extension : ".bin";
    }

    public interface ResultListener {
        void completed(DownloadJob job, Path file, DownloadResultHeader header) throws Exception;

        void failed(DownloadJob job, String reason);
    }
}
