package com.ibot.common.config;

import com.ibot.common.Common.ConfigLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigLoaderTest {
    @TempDir
    Path tempDir;

    @Test
    void environmentOverridesPropertiesThenDefault() throws IOException {
        Path file = tempDir.resolve("config.properties");
        Files.writeString(file, "app.value=file\napp.file=file-fallback\napp.number=7\n");
        ConfigLoader config = new ConfigLoader(file, Map.of("APP_VALUE", "environment"));

        assertEquals("environment", config.getString("app.value", "APP_VALUE", "default"));
        assertEquals("file-fallback", config.getString("app.file", "APP_FILE", "default"));
        assertEquals("default", config.getString("app.missing", "APP_MISSING", "default"));
        assertEquals(7, config.getInt("app.number", "APP_NUMBER", 3));
    }

    @Test
    void missingPropertiesFileUsesDefaults() throws IOException {
        ConfigLoader config = new ConfigLoader(tempDir.resolve("missing.properties"), Map.of());

        assertEquals("fallback", config.getString("app.value", "APP_VALUE", "fallback"));
    }

    @Test
    void invalidIntegerReportsConfigurationError() throws IOException {
        Path file = tempDir.resolve("config.properties");
        Files.writeString(file, "app.number=not-a-number\n");
        ConfigLoader config = new ConfigLoader(file, Map.of());

        assertThrows(IllegalArgumentException.class, () -> config.getInt("app.number", "APP_NUMBER", 4));
    }

    @Test
    void unreadablePropertiesPathReportsIoError() {
        assertThrows(IOException.class, () -> new ConfigLoader(tempDir, Map.of()));
    }

    @Test
    void brokenPropertiesSymlinkReportsIoError() throws IOException {
        Path link = tempDir.resolve("broken.properties");
        Files.createSymbolicLink(link, tempDir.resolve("missing.properties"));

        assertThrows(IOException.class, () -> new ConfigLoader(link, Map.of()));
    }

    @Test
    void masksUnsetShortAndLongSecrets() {
        assertEquals("NOT_SET", ConfigLoader.maskSecret(null));
        assertEquals("NOT_SET", ConfigLoader.maskSecret("  "));
        assertEquals("****", ConfigLoader.maskSecret("short"));
        assertEquals("1234***abcd", ConfigLoader.maskSecret("12345678abcd"));
    }
}
