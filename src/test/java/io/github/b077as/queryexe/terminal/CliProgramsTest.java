package io.github.b077as.queryexe.terminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliProgramsTest {

    @TempDir
    Path root;

    private static Path program(Path folder, String name) throws IOException {
        Files.createDirectories(folder);
        return Files.createFile(folder.resolve(name));
    }

    private CliPrograms windows(String path) {
        return new CliPrograms(Map.of("Path", path, "ProgramFiles", root.resolve("files").toString()), true, (key, value) -> "");
    }

    @Test
    void anInstallationElsewhereIsFoundThroughTheRegistry() throws IOException {
        program(root.resolve("old/bin"), "psql.exe");
        Path newest = program(root.resolve("My Programs/bin"), "psql.exe");
        String entry = "HKEY_LOCAL_MACHINE\\SOFTWARE\\PostgreSQL\\Installations\\%s\r\n    Base Directory    REG_SZ    %s\r\n\r\n";
        String printed = entry.formatted("postgresql-x64-9.6", root.resolve("old")) + entry.formatted("postgresql-x64-18", root.resolve("My Programs"));
        CliPrograms programs = new CliPrograms(Map.of(), true, (key, value) -> printed);
        assertEquals(newest, programs.find("psql").orElseThrow());
    }

    @Test
    void onlyAbsoluteFoldersOfThePathAreSearchedAndOnlyExecutables() throws IOException {
        program(root.resolve("bin"), "psql.cmd");
        assertTrue(windows(root.resolve("bin") + ";.;").find("psql").isEmpty());
        Path exe = program(root.resolve("bin"), "psql.exe");
        assertEquals(exe, windows("relative;" + root.resolve("bin")).find("psql").orElseThrow());
    }

    @Test
    void theNewestInstalledClientIsFoundWithoutThePath() throws IOException {
        program(root.resolve("files/PostgreSQL/9.6/bin"), "psql.exe");
        Path newest = program(root.resolve("files/PostgreSQL/17/bin"), "psql.exe");
        program(root.resolve("files/PostgreSQL/16/bin"), "psql.exe");
        assertEquals(newest, windows("").find("psql").orElseThrow());
        Path mariadb = program(root.resolve("files/MariaDB 11.4/bin"), "mariadb.exe");
        assertEquals(mariadb, windows("").find("mariadb").orElseThrow());
        assertTrue(windows(File.pathSeparator).find("mysql").isEmpty());
    }
}
