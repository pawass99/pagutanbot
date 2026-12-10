# iBot Phase 01: Project Setup Design

## Intent

Set up the foundation for a Java Telegram media-downloader project for a student group. The group is the first audience, while the structure and defaults should remain understandable for general use. This phase prepares coordinator and worker apps to run on laptops over a hotspot LAN, with localhost as the worker fallback.

## Goals

- Create the Maven multi-module project with `ibot-common`, `ibot-coordinator`, and `ibot-worker`.
- Add external configuration, shared protocol/domain constants, logging, startup entrypoints, and basic unit tests.
- Use Java 21, the locally available full JDK; the system's Java 25 runtime also runs the resulting bytecode.
- Keep real secrets out of the repository and mask the bot token in startup logs.
- Produce executable coordinator and worker JARs for later LAN demos.

## Non-goals and anti-goals

- No Telegram API connection or polling.
- No TCP sockets, codecs, queues, worker job execution, or concurrent download processing.
- No `yt-dlp` or FFmpeg process execution.
- No database, Docker, or heavyweight application framework.
- No animated logo or chat experience in this setup phase; those belong to the later user-facing bot phase.
- Do not commit a real bot token or local secret-bearing configuration.

## Constraints and current environment

- The repository is empty apart from environment metadata.
- A full Java 21 JDK and a Java 25 runtime are available; FFmpeg 7.1.5 is installed. Maven and `yt-dlp` are not installed.
- Do not install tools as part of this phase. Report Maven verification as blocked if it remains unavailable; report `yt-dlp` as a warning only.
- Keep the LAN defaults from the attached spec: coordinator binds `0.0.0.0:9090`; worker defaults to `127.0.0.1:9090`; temporary paths are local; maximum file size defaults to 48 MB.
- Use standard Java APIs for configuration and filesystem setup. No framework.

## Approaches

1. **Lean complete Phase 01 setup (selected):** implement the requested modules, config loader/templates, constants, entrypoint stubs, logging, tests, and executable packaging. Defer libraries and templates that have no code using them yet. This prepares the LAN foundation without making the first build carry unused code.
2. **Literal dependency setup from the attached spec:** also pin Jackson and Telegram Bot libraries and add `.env.example`. This follows the file list more literally, but the current phase neither reads JSON nor `.env` files nor connects to Telegram.
3. **Thin project skeleton:** create modules and placeholder entrypoints only. This is smaller, but it skips the configuration and setup behavior requested for Phase 01.

The user selected the complete Phase 01 setup. The recommended refinement is approach 1: keep its working setup and defer only unused pieces from approach 2.

## Design and implementation calls

- Keep the three requested modules and package names. The coordinator-worker split is central to the planned multi-laptop LAN demo.
- Set `maven.compiler.release` to 21 to match the available full JDK.
- Provide root and child POMs, Maven compiler and Surefire configuration, dependency management, and shade packaging for coordinator and worker.
- Use only dependencies needed now: SLF4J/Logback for app logging and JUnit 5 for tests. Do not add Jackson or Telegram Bot libraries until a later phase uses JSON or the Bot API.
- Omit `.env.example`: the app reads process environment variables, but standard Java does not load `.env` automatically. Keep `.env` ignored and provide runnable `config/*.properties.example` files as the single configuration templates.
- Implement `ConfigLoader` with precedence environment variables, external properties file, then defaults; accept `--config=<path>` and mask token values.
- Add `ProtocolConstants`, `PlatformType`, and `JobStatus` as specified.
- Add validated `CoordinatorConfig` and `WorkerConfig` records, plus `CoordinatorMain` and `WorkerMain` that load settings, create temporary directories, log safe startup details, and exit successfully.
- Include Logback patterns with timestamp, level, and thread name in both apps.
- Add JUnit 5 tests for config precedence, defaults, validation, LAN override, worker ID fallback, and secret masking.
- Keep the normal versioned shaded JAR names used by the attached smoke commands; avoid a custom duplicate artifact name.
- Do not add Maven Wrapper or install tools in this phase. If Maven remains unavailable, run checks possible without it and clearly report the missing Maven build/test/package/smoke verification.

## Definition of done

- The requested modules and essential setup files exist; no unused JSON, Telegram API, or `.env` loading infrastructure is added.
- Available preflight results are recorded: Java and FFmpeg versions, Maven and `yt-dlp` availability.
- When Maven is available: `mvn clean test`, `mvn package`, and both attached smoke runs succeed.
- No real secret is present in tracked files.
- The setup contains no Telegram API, transport, or downloader behavior.

## Left to the builder

- Select compatible stable versions of SLF4J, Logback, JUnit, and build plugins, and confirm their availability during implementation.
- Keep validation and error handling appropriate for invalid configuration and filesystem failures.
- Verify current Telegram upload limits before implementing real uploads in a later phase; this phase retains the specified conservative 48 MB default.
