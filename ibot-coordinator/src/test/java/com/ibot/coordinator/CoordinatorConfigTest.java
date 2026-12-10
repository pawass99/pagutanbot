package com.ibot.coordinator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ibot.common.Common.ConfigLoader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CoordinatorConfigTest {
    @Test
    void loadsBuiltInDefaults() throws IOException {
        CoordinatorConfig config = CoordinatorConfig.load(
                new ConfigLoader(Path.of("config/missing-coordinator.properties"), Map.of()));

        assertEquals("0.0.0.0", config.bindHost());
        assertEquals(9090, config.port());
        assertEquals(Path.of("./tmp/coordinator"), config.tempDir());
        assertEquals(48, config.maxFileSizeMb());
    }

    @Test
    void rejectsPortOutsideValidRange() {
        assertThrows(IllegalArgumentException.class,
                () -> new CoordinatorConfig("", "0.0.0.0", 0, Path.of("tmp"), 48));
        assertThrows(IllegalArgumentException.class,
                () -> new CoordinatorConfig("", "0.0.0.0", 65536, Path.of("tmp"), 48));
    }

    @Test
    void rejectsFileSizeOutsideSafeRange() {
        assertThrows(IllegalArgumentException.class,
                () -> new CoordinatorConfig("", "0.0.0.0", 9090, Path.of("tmp"), 0));
        assertThrows(IllegalArgumentException.class,
                () -> new CoordinatorConfig("", "0.0.0.0", 9090, Path.of("tmp"), 51));
    }

    @Test
    void environmentCanOverrideLanSettings() throws IOException {
        CoordinatorConfig config = CoordinatorConfig.load(new ConfigLoader(
                Path.of("config/missing-coordinator.properties"),
                Map.of("COORDINATOR_BIND_HOST", "192.168.43.10", "COORDINATOR_PORT", "9191")));

        assertEquals("192.168.43.10", config.bindHost());
        assertEquals(9191, config.port());
    }
}
