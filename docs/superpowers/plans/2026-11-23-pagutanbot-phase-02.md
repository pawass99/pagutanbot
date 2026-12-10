# PagutanBot Phase 02 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax to track progress.

**Goal:** Make PagutanBot accept video links in private chats and groups, download through a worker, and return files to Telegram.

**Architecture:** Coordinator long-polls Telegram, validates requests, and places jobs in a bounded queue. Workers connect to the coordinator over Java TCP sockets; each configured worker thread handles one job at a time, launches `yt-dlp`, and streams the resulting file back in bounded chunks. Coordinator uploads the file to Telegram and removes temporary files.

**Tech Stack:** Java 21, existing Maven modules, TelegramBots Java library 10.3.0 (long polling/client), Java `ServerSocket`/`Socket`, `ExecutorService`, Java streams, and external `yt-dlp` via `ProcessBuilder`.

**Spec:** `docs/superpowers/specs/2026-11-23-pagutanbot-phase-02-design.md`

## Global Constraints

- Keep `maven.compiler.release` at 21.
- Java owns bot handling, URL validation, queueing, concurrency, TCP protocol, file streaming, and Telegram upload.
- Use `yt-dlp` only for platform extraction and media download; never invoke it through a shell string.
- Private chats accept a plain HTTP(S) URL; groups require `/download@PagutanBot <URL>`.
- Preserve Telegram Group Privacy mode.
- Keep a 48 MiB application output limit, below Telegram's current 50 MB Bot API upload limit.
- Keep job queue and worker connections bounded; do not read whole videos into memory.
- Never log or expose the Telegram token. Keep the ignored `config/coordinator.properties` as the source for the local token.
- Authenticate worker sockets with a separate shared secret using HMAC-SHA256; never send the bot token to workers.
- Read `worker.auth.token`/`WORKER_AUTH_TOKEN` from both coordinator and worker config and require at least 32 characters at startup.
- Do not install Maven or `yt-dlp` during this implementation. Report checks blocked by their absence.
- Do not add unrelated features such as animation, database, Docker, or auto-transcoding.

## Review Focus

- Malformed or non-HTTP(S) URLs — reject before queueing; verify in `DownloadRequest`/handler logic.
- Group messages not explicitly addressed to PagutanBot — ignore without triggering a job; verify group command parsing.
- Worker disconnect or `yt-dlp` timeout/nonzero exit — fail the job, close streams, and delete partial files; verify failure handling.
- Control frame length or media size over the configured maximum — close/reject before allocating or uploading; verify protocol bounds.
- Concurrent jobs at capacity — reject politely without unbounded thread/queue growth; verify fixed executor and bounded queue behavior.

---

### Task 1: Shared job and socket protocol

**Files:**
- Create: `ibot-common/src/main/java/com/ibot/common/model/DownloadJob.java`
- Create: `ibot-common/src/main/java/com/ibot/common/config/UrlValidator.java`
- Create: `ibot-common/src/main/java/com/ibot/common/protocol/DownloadResultHeader.java`
- Create: `ibot-common/src/main/java/com/ibot/common/protocol/WorkerProtocol.java`
- Create: `ibot-common/src/main/java/com/ibot/common/protocol/WorkerAuthenticator.java`
- Modify: `ibot-common/src/main/java/com/ibot/common/protocol/ProtocolConstants.java`

**Interfaces:**
- `DownloadJob(String id, long chatId, String sourceUrl)` carries one validated request from Telegram to a worker.
- `UrlValidator.parseHttpUrl(String)` validates HTTP(S) syntax; `parsePublicHttpUrl(String)` also rejects local/private destinations on the worker.
- `WorkerProtocol.writeJob(DataOutputStream, DownloadJob)` and `readJob(DataInputStream)` exchange length-limited control frames.
- `WorkerProtocol.writeResultHeader(DataOutputStream, long fileSize, String fileName)` and `readResultHeader(DataInputStream)` describe a worker result.
- `WorkerProtocol.copyFile(InputStream, OutputStream, long expectedBytes, long maxBytes)` transfers exactly the declared size in 64 KiB chunks and rejects negative, oversized, short, or excess data.
- `WorkerAuthenticator.createResponse(String secret, byte[] challenge)` and `verifyResponse(String secret, byte[] challenge, byte[] response)` use HMAC-SHA256 and constant-time comparison.
- `ProtocolConstants` defines the control frame type, existing 64 KiB chunk size, and 48 MiB result limit.

- [x] Add protocol constants and the small immutable job record.
- [x] Implement length-prefixed UTF-8 control fields and exact-size chunk copying with `DataInputStream`/`DataOutputStream`; never buffer the complete file.
- [x] Check frame length before allocation and reject sizes outside the configured limits.
- [x] Inspect each new method's callers in coordinator and worker before changing the protocol again.
- [x] Add a fixed-size challenge/response frame and HMAC-SHA256 helper for worker authentication.

### Task 2: Worker downloads and outbound socket sessions

**Files:**
- Create: `ibot-worker/src/main/java/com/ibot/worker/WorkerClient.java`
- Create: `ibot-worker/src/main/java/com/ibot/worker/YtDlpDownloader.java`
- Modify: `ibot-worker/src/main/java/com/ibot/worker/WorkerMain.java`
- Modify: `ibot-worker/src/main/java/com/ibot/worker/WorkerConfig.java`
- Modify: `config/worker.properties.example`

**Interfaces:**
- `YtDlpDownloader(Path executable, Path tempDir, int timeoutSeconds, long maxBytes).download(DownloadJob)` returns a result containing the finished file path and byte size.
- `WorkerClient(String workerId, String workerAuthToken, String host, int port, int timeoutSeconds, YtDlpDownloader downloader).run()` authenticates to the coordinator, processes jobs, streams results using `WorkerProtocol`, then reconnects after disconnect.
- `WorkerMain` starts exactly `WorkerConfig.workerThreads()` worker client loops in a fixed `ExecutorService` and shuts them down when interrupted.
- Worker config reads `worker.auth.token`/`WORKER_AUTH_TOKEN`; startup rejects a missing or shorter than 32-character value.

- [x] Invoke yt-dlp with `ProcessBuilder` argument lists and a per-job output template in the worker temp directory.
- [x] Enforce timeout and 48 MiB maximum; delete partial or oversized outputs on failure.
- [x] Stream the result file over the socket; close file and network streams on all paths.
- [x] Start the configured fixed worker pool and add bounded reconnect delay without creating replacement threads indefinitely.
- [x] Verify source-level evidence that worker parallelism is backed by `ExecutorService` and file transfer uses streams.
- [x] Respond to the coordinator's random HMAC challenge before reading jobs.

### Task 3: Coordinator socket server and bounded dispatch

**Files:**
- Create: `ibot-coordinator/src/main/java/com/ibot/coordinator/CoordinatorServer.java`
- Create: `ibot-coordinator/src/main/java/com/ibot/coordinator/DownloadDispatcher.java`
- Create: `ibot-coordinator/src/main/java/com/ibot/coordinator/WorkerSession.java`
- Modify: `ibot-coordinator/src/main/java/com/ibot/coordinator/CoordinatorMain.java`
- Modify: `ibot-coordinator/src/main/java/com/ibot/coordinator/CoordinatorConfig.java`
- Modify: `config/coordinator.properties.example`

**Interfaces:**
- `DownloadDispatcher(int capacity)` exposes `boolean submit(DownloadJob)` and bounded worker-side `take()`.
- `CoordinatorServer(String bindHost, int port, String workerAuthToken, DownloadDispatcher dispatcher, Path tempDir, long maxBytes, WorkerSession.ResultListener listener).start()` accepts authenticated worker sockets and assigns queued work.
- `WorkerSession` exchanges one job/result at a time on a worker socket and writes received chunks to a coordinator temp file.
- `CoordinatorMain` starts the socket server and Telegram bot; it no longer exits after logging Phase 01 setup.

- [x] Add a fixed bounded pending queue and a fixed limit for active worker sessions; return a queue-full result when saturated.
- [x] Authenticate each accepted socket with a fresh random challenge before admitting it to the worker pool.
- [x] Accept worker connections with `ServerSocket`, dispatch queued jobs, and cap socket/read timeouts and control frame sizes.
- [x] Receive files into a temporary file using bounded stream copies; verify declared and observed byte counts before handing the file to Telegram.
- [x] Close sockets and delete coordinator temp files after success, Telegram upload failure, or disconnect.
- [x] Start service components from `CoordinatorMain` after configuration validation and safe startup logging.

### Task 4: Telegram bot commands, upload, and configuration

**Files:**
- Modify: `pom.xml`
- Modify: `ibot-coordinator/pom.xml`
- Create: `ibot-coordinator/src/main/java/com/ibot/coordinator/telegram/PagutanBot.java`
- Create: `ibot-coordinator/src/main/java/com/ibot/coordinator/telegram/DownloadRequestParser.java`
- Modify: `ibot-coordinator/src/main/resources/logback.xml`
- Modify: `config/coordinator.properties.example`

**Interfaces:**
- `DownloadRequestParser.parse(String text, boolean privateChat)` returns a recognized/ignored/invalid `ParseResult` with a normalized URL only when valid.
- In private chats, accept one plain HTTP(S) URL or `/download <URL>`; in groups, accept only `/download@PagutanBot <URL>` (case-insensitive bot mention).
- `PagutanBot` handles `/start`, `/help`, accepted download requests, and completion/failure replies through the bounded dispatcher and TelegramBots long polling.
- Telegram upload uses the finished coordinator temp file and sends it as a video; do not materialize file bytes in memory.

- [x] Add the TelegramBots BOM and only the long-polling/client modules at version 10.3.0, compatible with Java 21.
- [x] Implement parser behavior for the Review Focus input cases; reject unsupported schemes and malformed URLs before queueing.
- [x] Implement `/start`, `/help`, private bare-link handling, and group `/download@PagutanBot` handling; ignore unrelated group text.
- [x] Upload successful files with the Telegram client, keep user messages short, and keep diagnostic details in masked logs.
- [x] Register the command descriptions in code or a small setup note: `start`, `help`, `download`; do not add `/cancel` until cancellation exists.
- [x] Keep BotFather profile/privacy setup manual; do not claim this code can change BotFather settings.

### Task 5: Runtime instructions and available verification

**Files:**
- Create: `docs/pagutanbot-run.md`
- Verify: coordinator/worker POMs, Java sources, and config examples.

**Interfaces:**
- The run guide explains starting the coordinator and worker, installing `yt-dlp` separately, keeping the token local, adding the bot to a group, and using `/download@PagutanBot <URL>`.

- [x] Document required runtime binaries, local properties files, startup commands, and the private/group request flows.
- [x] Confirm no token value is present in tracked/example files or startup logs.
- [x] Run `mvn clean package` only if Maven is available; otherwise record the command as blocked without installing tools.
- [x] Confirm the worker uses `ExecutorService`, both apps use Java socket APIs, and the media path uses chunked streams by source inspection.
- [x] Do not claim Telegram or yt-dlp end-to-end execution if network access or the missing executable prevents it.
