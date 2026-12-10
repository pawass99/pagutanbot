# PagutanBot Phase 02: Telegram Download Flow

## Intent

Make `@PagutanBot` accept video links and return the downloaded file to the person or group that sent the request. The project is for a student team and must demonstrate real Java streaming, multithreading, and sockets.

## Goals

- Handle `/start` and `/help` in private chats and groups.
- Accept a bare HTTP(S) link in a private chat and `/download@PagutanBot <URL>` in a group.
- Keep Telegram group privacy enabled so the bot does not need to read unrelated group messages.
- Use Java for Telegram update handling, validation, job scheduling, TCP coordination, file transfer, cleanup, and Telegram upload.
- Use a bounded Java `ExecutorService` for concurrent jobs.
- Use coordinator `ServerSocket` and worker `Socket` connections for the LAN architecture already scaffolded in Phase 01.
- Authenticate worker sockets with a separate shared secret using an HMAC challenge; never send the Telegram token to workers.
- Stream file data in bounded chunks with Java `InputStream`/`OutputStream`; never load a whole video into memory.
- Run `yt-dlp` from Java `ProcessBuilder` for site extraction and downloading, with a timeout, bounded output, and no shell interpolation.
- Send successful video files to Telegram, subject to a conservative 48 MB application limit.
- Keep the bot token in the existing ignored local coordinator config and never log it.
- Keep the worker shared secret in ignored local coordinator/worker configs and never log it.

## Non-goals

- Animated logo, inline mode, database, Docker, public hosting, user accounts, or a web interface.
- Disabling group privacy to watch all group messages.
- Reimplementing each video platform's extraction logic in Java.
- Transcoding every download; FFmpeg remains optional unless a supported download needs remuxing.

## Constraints

- Java 21 is the full JDK available in the workspace; the project already targets Java 21.
- The project already has coordinator and worker modules, TCP frame constants, config templates, logging, and temporary-directory settings, but no running network or download behavior.
- The local coordinator config exists and contains a configured token; its value was not read or printed.
- Maven and `yt-dlp` are currently unavailable. Do not spend time installing tools during implementation; use available Java and clearly report build or runtime checks that cannot be performed.
- Telegram's current official Bot API upload limit is 50 MB for videos and documents. Keep the app's 48 MB cap as a safety margin and recheck if the platform limit changes. [Telegram Bot API](https://core.telegram.org/bots/api)

## Approaches

1. **Java orchestration with `yt-dlp` (selected):** Java owns Telegram, validation, job scheduling, concurrency, sockets, streaming, and upload. It launches `yt-dlp` for URL extraction and download. This provides broad site coverage without writing brittle site-specific parsers.
2. **Pure Java direct downloads:** use Java HTTP APIs for direct file URLs only. This avoids an external downloader but does not meet the expectation of links from many video sites.
3. **Telegram-only command shell:** connect `/start` and `/help` without a working download flow. This would expose commands that do not complete the project's main task.

## Proposed architecture

- The coordinator long-polls Telegram updates and validates incoming chat type and URL. Private chats accept a plain URL; group chats accept only the explicit `/download@PagutanBot <URL>` command.
- The coordinator owns a bounded pending-job queue and a fixed thread pool. It reports queue-full, invalid-link, unsupported-source, timeout, and oversize errors in the originating chat.
- Worker instances connect to the coordinator over TCP. Each configured worker thread uses a socket session and processes one job at a time. This keeps the existing worker-to-coordinator configuration direction and bounds simultaneous downloads.
- Before job traffic, coordinator sends a random challenge and worker returns an HMAC-SHA256 response using a separate shared secret. The secret is never sent over the socket.
- The coordinator sends a length-limited job control frame. The worker invokes `yt-dlp` with argument-list `ProcessBuilder`, writes to its temporary directory, checks the result and file size, then streams the file over that socket in 64 KiB chunks.
- The coordinator writes received chunks to a temporary file, checks declared and observed size, uploads the file to Telegram, and removes temporary files on both success and failure.
- The Telegram integration should use a small maintained Java Bot API library if a compatible available version can be used without changing the project build. The custom worker protocol stays on Java socket and stream APIs; do not add a general-purpose networking framework.

## Security and failure handling

- Accept only `http` and `https` URLs; pass the URL as one process argument, never through a shell.
- Enforce job timeout, output size, frame length, and upload size before continuing work.
- Do not expose the token, full command environment, or local file paths in user-visible messages.
- Do not allow unauthenticated worker sessions to receive user URLs or return media.
- Close sockets, subprocess streams, and temporary files on every failure path; reply with a short actionable error.
- Preserve Telegram group privacy mode; users must address the command to `@PagutanBot` in groups.

## Definition of done

- The actual source includes Java `ServerSocket`/`Socket` communication, a bounded Java executor, and chunked Java stream transfer in the end-to-end download path.
- A private-chat URL and a group `/download@PagutanBot` URL traverse Telegram -> coordinator -> worker -> coordinator -> Telegram.
- Invalid, timed-out, failed, and oversized jobs produce a user-facing error and clean up temporary files.
- `/start` and `/help` describe only the implemented behavior.
- No credential is printed or committed.
- Any verification that depends on the unavailable Maven or `yt-dlp` is reported accurately; do not claim it passed.

## Builder decisions

- Choose a Telegram library version compatible with Java 21 and the project's existing SLF4J setup, preferring the smallest maintained option that supports long polling and file upload.
- Keep the existing 64 KiB chunk constant unless implementation inspection shows a correctness issue.
- Decide a short, user-friendly error text for each failure case while preserving useful details in logs without secrets.
