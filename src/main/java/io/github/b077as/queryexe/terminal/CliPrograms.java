package io.github.b077as.queryexe.terminal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the command-line programs a terminal can start: in {@code PATH} and, on Windows, where the installers of the databases put
 * their clients without adding them to it (by default, or in the folder the registry names). Only real {@code .exe} files are taken on Windows: arguments given to a {@code .cmd}
 * starter go through {@code cmd.exe}, which acts on characters a connection's fields may hold.
 */
public class CliPrograms {

    private static final Pattern NUMBER = Pattern.compile("[1-9]\\d*(\\.(0|[1-9]\\d*))*(?![\\d.])");

    private Map<String, String> environment;
    private boolean windows;
    /** What {@code reg query <key> /s /v <value>} prints. */
    private BiFunction<String, String, String> registry;

    public CliPrograms() {
        this(System.getenv(), System.getProperty("os.name", "").toLowerCase().contains("win"), CliPrograms::query);
    }

    CliPrograms(Map<String, String> environment, boolean windows, BiFunction<String, String, String> registry) {
        this.environment = environment;
        this.windows = windows;
        this.registry = registry;
    }

    public Optional<Path> find(String name) {
        String file = windows ? name + ".exe" : name;
        Optional<Path> found = first(folders(name), file);
        if (found.isPresent() || !windows) {
            return found;
        }
        // installed somewhere else than the installer proposes
        return switch (name) {
            case "psql" -> first(registered("HKLM\\SOFTWARE\\PostgreSQL\\Installations", "Base Directory"), file);
            case "mysql" -> first(registered("HKLM\\SOFTWARE\\MySQL AB", "Location"), file);
            default -> found;
        };
    }

    private Optional<Path> first(List<Path> folders, String file) {
        for (Path folder : folders) {
            Path program = folder.resolve(file);
            if (Files.isRegularFile(program) && (windows || Files.isExecutable(program))) {
                return Optional.of(program);
            }
        }
        return Optional.empty();
    }

    /** The {@code bin} folders of the installations the registry lists under {@code key}, the newest first. */
    private List<Path> registered(String key, String value) {
        Pattern line = Pattern.compile("\\s+" + Pattern.quote(value) + "\\s+REG_(?:EXPAND_)?SZ\\s+(.+)");
        Map<Path, Runtime.Version> found = new HashMap<>();
        String installation = "";
        for (String text : registry.apply(key, value).lines().toList()) {
            Matcher entry = line.matcher(text);
            if (text.startsWith("HKEY")) {
                installation = text.substring(text.lastIndexOf('\\') + 1);
            } else if (entry.matches()) {
                try {
                    Path folder = Path.of(entry.group(1).strip());
                    if (folder.isAbsolute()) {
                        found.put(folder.resolve("bin"), version(installation));
                    }
                } catch (RuntimeException ignored) {
                    // not a path
                }
            }
        }
        return found.keySet().stream().sorted(Comparator.comparing((Path p) -> found.get(p)).reversed()).toList();
    }

    private static String query(String key, String value) {
        String reg = System.getenv("SystemRoot") + "\\System32\\reg.exe";
        try {
            Process process = new ProcessBuilder(reg, "query", key, "/s", "/v", value)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (InputStream out = process.getInputStream()) {
                String text = new String(out.readAllBytes(), Charset.forName(System.getProperty("native.encoding", "UTF-8")));
                return process.waitFor(5, TimeUnit.SECONDS) ? text : "";
            } finally {
                process.destroy();
            }
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    private List<Path> folders(String name) {
        List<Path> folders = new ArrayList<>();
        for (String entry : variable("PATH").split(windows ? ";" : ":")) {
            try {
                Path folder = Path.of(entry.replace("\"", ""));
                if (folder.isAbsolute()) { // never whatever folder QueryExe happens to run in
                    folders.add(folder);
                }
            } catch (RuntimeException ignored) {
                // an entry that is no path at all
            }
        }
        if (windows) {
            String programs = variable("ProgramFiles");
            if (!programs.isBlank()) {
                Path root = Path.of(programs);
                switch (name) {
                    case "psql" -> folders.addAll(versions(root.resolve("PostgreSQL"), "", "bin"));
                    case "mysql" -> folders.addAll(versions(root.resolve("MySQL"), "MySQL Server", "bin"));
                    case "mariadb" -> folders.addAll(versions(root, "MariaDB", "bin"));
                    case "sqlcmd" -> {
                        folders.add(root.resolve("sqlcmd"));
                        folders.addAll(versions(root.resolve("Microsoft SQL Server\\Client SDK\\ODBC"), "", "Tools\\Binn"));
                    }
                    default -> {
                        // only PATH
                    }
                }
            }
        }
        return folders;
    }

    /** {@code parent/<prefix...>/<below>} of every installed version, the newest first. */
    private static List<Path> versions(Path parent, String prefix, String below) {
        List<Path> found = new ArrayList<>();
        if (!Files.isDirectory(parent)) {
            return found;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(parent, child -> child.getFileName().toString().startsWith(prefix))) {
            children.forEach(found::add);
        } catch (IOException e) {
            return found;
        }
        found.sort(Comparator.comparing((Path p) -> version(p.getFileName().toString())).reversed()); // 17 before 9.6
        return found.stream().map(version -> version.resolve(below)).toList();
    }

    /** The last number in a name ("17", "MariaDB 11.4", "postgresql-x64-18"), 1 when it has none (then oldest). */
    private static Runtime.Version version(String name) {
        Matcher number = NUMBER.matcher(name);
        String last = "1";
        while (number.find()) {
            last = number.group();
        }
        return Runtime.Version.parse(last);
    }

    private String variable(String name) {
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            if (windows ? entry.getKey().equalsIgnoreCase(name) : entry.getKey().equals(name)) {
                return entry.getValue();
            }
        }
        return "";
    }
}
