package com.ibot.worker;

import com.ibot.common.Common.DownloadJob;
import com.ibot.common.Common.ProtocolConstants;
import com.ibot.common.Common.UrlValidator;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public final class Downloader {
    private final String executable;
    private final Path tempDir;
    private final int timeoutSeconds;
    private final long maxBytes;

    public Downloader(String executable, Path tempDir, int timeoutSeconds, long maxBytes) {
        this.executable = executable;
        this.tempDir = tempDir;
        this.timeoutSeconds = timeoutSeconds;
        this.maxBytes = Math.min(maxBytes, ProtocolConstants.MAX_RESULT_BYTES);
    }

    public DownloadedFile download(DownloadJob job) throws IOException, InterruptedException {
        UrlValidator.parsePublicHttpUrl(job.sourceUrl());
        Files.createDirectories(tempDir);
        Path template = tempDir.resolve(job.id() + ".%(ext)s");
        // Limit the template fields before yt-dlp writes the caption (including for emoji).
        Path metadata = Files.createTempFile(tempDir, "caption-", ".txt");
        try {
            return download(job, template, metadata);
        } finally {
            Files.deleteIfExists(metadata);
        }
    }

    private DownloadedFile download(DownloadJob job, Path template, Path metadata)
            throws IOException, InterruptedException {
        var command = new java.util.ArrayList<String>();
        command.add(executable);
        String host = java.net.URI.create(job.sourceUrl()).getHost().toLowerCase(java.util.Locale.ROOT);
        if (host.equals("youtu.be") || host.equals("youtube.com") || host.endsWith(".youtube.com")) {
            command.addAll(java.util.List.of(
                    "--js-runtimes", "node",
                    "-f", "bv*[height<=720][vcodec^=avc1]+ba[ext=m4a]/bv*[height<=720]+ba/b[height<=720]/b",
                    "--merge-output-format", "mp4"));
        }
        command.addAll(java.util.List.of(
                "--no-playlist",
                "--ignore-config",
                "--no-progress",
                "--no-warnings",
                "--encoding", "utf-8",
                "--print", "after_move:%(uploader,channel|).100s\n%(description,title|).400s",
                "--no-simulate",
                "--max-filesize", maxBytes / (1024 * 1024) + "M",
                "--output", template.toString(),
                job.sourceUrl()));
        Process process = new ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(metadata.toFile())
                .start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                if (currentOutputBytes(job.id()) > maxBytes) {
                    throw new IOException("Download exceeds the allowed size");
                }
                if (System.nanoTime() >= deadline) {
                    throw new IOException("Download timed out");
                }
            }
            if (process.exitValue() != 0) {
                throw new IOException("yt-dlp failed with exit code " + process.exitValue());
            }
            Path result = findResult(job.id());
            long size = Files.size(result);
            if (size == 0 || size > maxBytes) {
                throw new IOException("Downloaded file is empty or exceeds the allowed size");
            }
            String caption;
            try (var input = Files.newInputStream(metadata)) {
                caption = new String(input.readNBytes(4096), java.nio.charset.StandardCharsets.UTF_8).strip();
            }
            return new DownloadedFile(result, size, caption);
        } catch (IOException | InterruptedException e) {
            terminate(process);
            deleteJobFiles(job.id());
            throw e;
        }
    }

    private long currentOutputBytes(String jobId) throws IOException {
        long total = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(tempDir, jobId + ".*")) {
            for (Path file : files) {
                if (Files.isRegularFile(file)) {
                    total += Files.size(file);
                    if (total > maxBytes) {
                        return total;
                    }
                }
            }
        }
        return total;
    }

    private static void terminate(Process process) throws InterruptedException {
        process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        process.waitFor();
    }

    private Path findResult(String jobId) throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(tempDir, jobId + ".*")) {
            Path result = null;
            for (Path file : files) {
                if (Files.isRegularFile(file)) {
                    if (result != null) {
                        throw new IOException("yt-dlp produced more than one output file");
                    }
                    result = file;
                }
            }
            if (result == null) {
                throw new IOException("yt-dlp did not produce an output file");
            }
            return result;
        }
    }

    private void deleteJobFiles(String jobId) {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(tempDir, jobId + ".*")) {
            for (Path file : files) {
                Files.deleteIfExists(file);
            }
        } catch (IOException ignored) {
            // Best effort cleanup; the original download failure is more useful to the caller.
        }
    }

    public record DownloadedFile(Path path, long size, String caption) {
    }
}
