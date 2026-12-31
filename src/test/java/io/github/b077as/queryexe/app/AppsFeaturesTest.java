package io.github.b077as.queryexe.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppsFeaturesTest {

    @TempDir
    Path folder;

    @Test
    void onlyACopyTheInstallerMadeCountsAsInstalled() throws IOException {
        Path runtime = Files.createDirectories(folder.resolve("runtime"));
        assertFalse(AppsFeatures.isInstalled(runtime), "a portable or freshly built copy");
        Files.createFile(folder.resolve("unins000.exe"));
        assertTrue(AppsFeatures.isInstalled(runtime));
    }
}
