package com.ibot.common;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class Common {
    private Common() {}

    public static final class ConfigLoader {
        private final Properties properties = new Properties();
        private final Map<String, String> environment;

        public ConfigLoader(Path configPath, Map<String, String> environment) throws IOException {
            this.environment = Map.copyOf(Objects.requireNonNull(environment, "environment"));
            Objects.requireNonNull(configPath, "configPath");
            if (!Files.notExists(configPath, LinkOption.NOFOLLOW_LINKS)) {
                try (InputStream input = Files.newInputStream(configPath)) {
                    properties.load(input);
                }
            }
        }

        public static ConfigLoader fromArgs(String[] args, String role) throws IOException {
            String file = "config/" + role + ".properties";
            if (args.length > 0) {
                String prefix = "--config=";
                if (args.length != 1 || !args[0].startsWith(prefix) || args[0].length() == prefix.length()) {
                    throw new IllegalArgumentException("Expected --config=<path>");
                }
                file = args[0].substring(prefix.length());
            }
            return new ConfigLoader(Path.of(file), System.getenv());
        }

        public String getString(String key, String envKey, String defaultValue) {
            String fromEnvironment = environment.get(envKey);
            if (fromEnvironment != null) {
                return fromEnvironment;
            }
            return properties.getProperty(key, defaultValue);
        }

        public int getInt(String key, String envKey, int defaultValue) {
            String value = getString(key, envKey, Integer.toString(defaultValue));
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Configuration '" + key + "' must be an integer", e);
            }
        }

        public static String maskSecret(String value) {
            if (value == null || value.isBlank()) {
                return "NOT_SET";
            }
            if (value.length() <= 8) {
                return "****";
            }
            return value.substring(0, 4) + "***" + value.substring(value.length() - 4);
        }
    }

    public static final class UrlValidator {
        private UrlValidator() {
        }

        public static URI parsePublicHttpUrl(String value) throws IOException {
            URI uri = parseHttpUrl(value);
            String host = uri.getHost();
            // shortcut: yt-dlp resolves the hostname again; use network egress rules if workers serve untrusted networks.
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (isLocalAddress(address)) {
                    throw new IOException("Local network URLs are not accepted");
                }
            }
            return uri;
        }

        public static URI parseHttpUrl(String value) throws IOException {
            final URI uri;
            try {
                uri = new URI(value);
            } catch (URISyntaxException | NullPointerException e) {
                throw new IOException("Invalid URL", e);
            }
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    || host == null || host.isBlank() || uri.getUserInfo() != null) {
                throw new IOException("Only public HTTP(S) URLs are accepted");
            }
            if (host.toLowerCase(Locale.ROOT).equals("localhost") || host.toLowerCase(Locale.ROOT).endsWith(".localhost")) {
                throw new IOException("Local network URLs are not accepted");
            }
            return uri;
        }

        private static boolean isLocalAddress(InetAddress address) {
            if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress() || address.isMulticastAddress()) {
                return true;
            }
            byte[] bytes = address.getAddress();
            if (address instanceof Inet6Address) {
                return (bytes[0] & 0xfe) == 0xfc;
            }
            int first = Byte.toUnsignedInt(bytes[0]);
            int second = Byte.toUnsignedInt(bytes[1]);
            return first == 100 && (second & 0xc0) == 0x40;
        }
    }

    public static record DownloadJob(String id, long chatId, String sourceUrl) {
        public DownloadJob {
            if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("id must contain only letters, digits, '_' or '-' (max 64)");
            }
            Objects.requireNonNull(sourceUrl, "sourceUrl");
            if (sourceUrl.isBlank()) {
                throw new IllegalArgumentException("sourceUrl must not be blank");
            }
        }
    }

    public static record DownloadResultHeader(String fileName, long fileSize, String caption) {
        public DownloadResultHeader {
            if (fileName == null || fileName.isBlank()
                    || fileName.contains("/") || fileName.contains("\\")) {
                throw new IllegalArgumentException("fileName must be a plain file name");
            }
            if (caption == null || caption.isBlank()) {
                caption = "Unduhan selesai.";
            }
            if (caption.length() > 1024) {
                int end = Character.isHighSurrogate(caption.charAt(1023)) ? 1023 : 1024;
                caption = caption.substring(0, end);
            }
            if (fileSize < 0 || fileSize > ProtocolConstants.MAX_RESULT_BYTES) {
                throw new IllegalArgumentException("fileSize exceeds the allowed limit");
            }
        }
    }

    public static final class ProtocolConstants {
        public static final byte FRAME_TYPE_FILE_END = 0x03;
        public static final int FILE_CHUNK_SIZE_BYTES = 65_536;
        public static final int MAX_CONTROL_FRAME_BYTES = 1_048_576;
        public static final long MAX_RESULT_BYTES = 48L * 1024 * 1024;
        public static final byte FRAME_TYPE_JOB = 0x10;
        public static final byte FRAME_TYPE_RESULT = 0x11;
        public static final byte FRAME_TYPE_FAILURE = 0x12;
        public static final byte FRAME_TYPE_AUTH_CHALLENGE = 0x14;
        public static final byte FRAME_TYPE_AUTH_RESPONSE = 0x15;
        public static final int AUTH_CHALLENGE_BYTES = 32;
        public static final int DEFAULT_COORDINATOR_PORT = 9090;

        private ProtocolConstants() {
        }
    }

    public static final class WorkerAuthenticator {
        private WorkerAuthenticator() {
        }

        public static byte[] createResponse(String secret, byte[] challenge) {
            if (secret == null || secret.length() < 32) {
                throw new IllegalArgumentException("Worker auth token must be at least 32 characters");
            }
            if (challenge == null || challenge.length != ProtocolConstants.AUTH_CHALLENGE_BYTES) {
                throw new IllegalArgumentException("Challenge must be 32 bytes");
            }
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                return mac.doFinal(challenge);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("HMAC-SHA256 is unavailable", e);
            }
        }

        public static boolean verifyResponse(String secret, byte[] challenge, byte[] response) {
            return response != null
                    && MessageDigest.isEqual(createResponse(secret, challenge), response);
        }
    }

    public static final class WorkerProtocol {
        private WorkerProtocol() {
        }

        public static void writeJob(DataOutputStream output, DownloadJob job) throws IOException {
            byte[] id = job.id().getBytes(StandardCharsets.UTF_8);
            byte[] url = job.sourceUrl().getBytes(StandardCharsets.UTF_8);
            int payloadLength = Integer.BYTES + id.length + Long.BYTES + Integer.BYTES + url.length;
            if (payloadLength > ProtocolConstants.MAX_CONTROL_FRAME_BYTES) {
                throw new IOException("Job control frame exceeds the allowed limit");
            }
            output.writeByte(ProtocolConstants.FRAME_TYPE_JOB);
            output.writeInt(payloadLength);
            output.writeInt(id.length);
            output.write(id);
            output.writeLong(job.chatId());
            output.writeInt(url.length);
            output.write(url);
            output.flush();
        }

        public static DownloadJob readJob(DataInputStream input) throws IOException {
            DataInputStream frame = readFrame(input, ProtocolConstants.FRAME_TYPE_JOB);
            String id = readString(frame);
            long chatId = frame.readLong();
            String url = readString(frame);
            requireConsumed(frame);
            try {
                return new DownloadJob(id, chatId, url);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid job control frame", e);
            }
        }

        public static void writeResultHeader(DataOutputStream output, DownloadResultHeader header) throws IOException {
            byte[] name = header.fileName().getBytes(StandardCharsets.UTF_8);
            byte[] caption = header.caption().getBytes(StandardCharsets.UTF_8);
            int payloadLength = Integer.BYTES + name.length + Long.BYTES + caption.length;
            if (payloadLength > ProtocolConstants.MAX_CONTROL_FRAME_BYTES) {
                throw new IOException("Result control frame exceeds the allowed limit");
            }
            output.writeByte(ProtocolConstants.FRAME_TYPE_RESULT);
            output.writeInt(payloadLength);
            output.writeInt(name.length);
            output.write(name);
            output.writeLong(header.fileSize());
            output.write(caption);
            output.flush();
        }

        public static WorkerReply readWorkerReply(DataInputStream input) throws IOException {
            byte type = input.readByte();
            if (type != ProtocolConstants.FRAME_TYPE_FAILURE && type != ProtocolConstants.FRAME_TYPE_RESULT) {
                throw new IOException("Unexpected worker response frame");
            }
            DataInputStream frame = readFramePayload(input);
            if (type == ProtocolConstants.FRAME_TYPE_FAILURE) {
                return new WorkerReply(null, new String(frame.readAllBytes(), StandardCharsets.UTF_8));
            }
            return new WorkerReply(parseResultHeader(frame), null);
        }

        private static DownloadResultHeader parseResultHeader(DataInputStream frame) throws IOException {
            String name = readString(frame);
            long size = frame.readLong();
            String caption = new String(frame.readAllBytes(), StandardCharsets.UTF_8);
            try {
                return new DownloadResultHeader(name, size, caption);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid result control frame", e);
            }
        }

        public static void writeFailure(DataOutputStream output, String message) throws IOException {
            writeFrame(output, ProtocolConstants.FRAME_TYPE_FAILURE, message.getBytes(StandardCharsets.UTF_8));
        }

        public static void writeAuthChallenge(DataOutputStream output, byte[] challenge) throws IOException {
            if (challenge == null || challenge.length != ProtocolConstants.AUTH_CHALLENGE_BYTES) {
                throw new IOException("Invalid authentication challenge size");
            }
            writeFrame(output, ProtocolConstants.FRAME_TYPE_AUTH_CHALLENGE, challenge);
        }

        public static byte[] readAuthChallenge(DataInputStream input) throws IOException {
            byte[] challenge = readFrame(input, ProtocolConstants.FRAME_TYPE_AUTH_CHALLENGE).readAllBytes();
            if (challenge.length != ProtocolConstants.AUTH_CHALLENGE_BYTES) {
                throw new IOException("Invalid authentication challenge size");
            }
            return challenge;
        }

        public static void writeAuthResponse(DataOutputStream output, byte[] response) throws IOException {
            if (response == null || response.length != ProtocolConstants.AUTH_CHALLENGE_BYTES) {
                throw new IOException("Invalid authentication response size");
            }
            writeFrame(output, ProtocolConstants.FRAME_TYPE_AUTH_RESPONSE, response);
        }

        public static byte[] readAuthResponse(DataInputStream input) throws IOException {
            byte[] response = readFrame(input, ProtocolConstants.FRAME_TYPE_AUTH_RESPONSE).readAllBytes();
            if (response.length != ProtocolConstants.AUTH_CHALLENGE_BYTES) {
                throw new IOException("Invalid authentication response size");
            }
            return response;
        }

        public static void copyFile(InputStream input, OutputStream output, long expectedBytes, long maxBytes)
                throws IOException {
            if (expectedBytes < 0 || expectedBytes > maxBytes) {
                throw new IOException("File size exceeds the allowed limit");
            }
            byte[] buffer = new byte[ProtocolConstants.FILE_CHUNK_SIZE_BYTES];
            long remaining = expectedBytes;
            while (remaining > 0) {
                int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (count < 0) {
                    throw new EOFException("File stream ended before the declared size");
                }
                output.write(buffer, 0, count);
                remaining -= count;
            }
            output.flush();
        }

        public static void writeFileEnd(DataOutputStream output) throws IOException {
            output.writeByte(ProtocolConstants.FRAME_TYPE_FILE_END);
            output.flush();
        }

        public static void readFileEnd(DataInputStream input) throws IOException {
            if (input.readByte() != ProtocolConstants.FRAME_TYPE_FILE_END) {
                throw new IOException("Missing end-of-file frame");
            }
        }

        private static void writeFrame(DataOutputStream output, byte type, byte[] payload) throws IOException {
            if (payload.length > ProtocolConstants.MAX_CONTROL_FRAME_BYTES) {
                throw new IOException("Control frame exceeds the allowed limit");
            }
            output.writeByte(type);
            output.writeInt(payload.length);
            output.write(payload);
            output.flush();
        }

        private static DataInputStream readFrame(DataInputStream input, byte expectedType) throws IOException {
            if (input.readByte() != expectedType) {
                throw new IOException("Unexpected protocol frame type");
            }
            return readFramePayload(input);
        }

        private static DataInputStream readFramePayload(DataInputStream input) throws IOException {
            int size = input.readInt();
            if (size < 0 || size > ProtocolConstants.MAX_CONTROL_FRAME_BYTES) {
                throw new IOException("Control frame exceeds the allowed limit");
            }
            byte[] payload = input.readNBytes(size);
            if (payload.length != size) {
                throw new EOFException("Incomplete control frame");
            }
            return new DataInputStream(new java.io.ByteArrayInputStream(payload));
        }

        private static String readString(DataInputStream input) throws IOException {
            int size = input.readInt();
            if (size < 0 || size > ProtocolConstants.MAX_CONTROL_FRAME_BYTES) {
                throw new IOException("String field exceeds the allowed limit");
            }
            byte[] bytes = input.readNBytes(size);
            if (bytes.length != size) {
                throw new EOFException("Incomplete string field");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }

        private static void requireConsumed(DataInputStream frame) throws IOException {
            if (frame.available() != 0) {
                throw new IOException("Unexpected bytes in control frame");
            }
        }

        public record WorkerReply(DownloadResultHeader resultHeader, String failureMessage) {
            public boolean succeeded() {
                return resultHeader != null;
            }
        }
    }
}
