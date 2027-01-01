package io.github.b077as.queryexe.terminal;

import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.ConnectionTypes;
import io.github.b077as.queryexe.connection.SshConfig;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How to start the command-line client of a connection. Pure: it neither looks for the program nor starts it.
 * <p>
 * <b>A password goes into the environment, never onto the command line</b>, where every program of the computer could read it. A
 * connection may come from an imported file, so nothing of it is placed where a client would read it as an option.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ClientCommand {

    /** The programs that will do, the preferred one first. */
    private List<String> programs;
    private List<String> arguments;
    private Map<String, String> environment;

    private static final Pattern AUTHORITY = Pattern.compile("//([^/?;]*)(?:/([^?;]*))?");

    /** The programs an engine's connections are opened with, or empty when QueryExe starts none for it. */
    public static List<String> programsFor(ConnectionTypes type) {
        return switch (type) {
            case PostgreSQL -> List.of("psql");
            case MySQL -> List.of("mysql");
            case MariaDB -> List.of("mariadb", "mysql");
            case SQLServer -> List.of("sqlcmd");
            case SQLite -> List.of("sqlite3");
            case Redis -> List.of("redis-cli");
            case H2 -> List.of(); // its shell takes the password on the command line only
        };
    }

    /**
     * @param url where the database is reached from this computer: the profile's URL, through its SSH tunnel when it has one
     */
    public static ClientCommand of(ConnectionProfile profile, String url) {
        ConnectionTypes type = profile.type();
        List<String> programs = programsFor(type);
        if (programs.isEmpty()) {
            throw new IllegalArgumentException("QueryExe has no command-line client for " + profile.getDbType() + " connections.");
        }
        List<String> arguments = new ArrayList<>();
        Map<String, String> environment = new LinkedHashMap<>();
        String user = text(profile.getUsername());
        String password = text(profile.getPassword());
        if (type == ConnectionTypes.SQLite) {
            arguments.add(file(url));
            return new ClientCommand(programs, arguments, environment);
        }
        Target target = target(url, type);
        switch (type) {
            case PostgreSQL -> {
                // everything through the environment: a database name given to -d may be a whole connection string
                put(environment, "PGHOST", target.host);
                put(environment, "PGPORT", target.port);
                put(environment, "PGDATABASE", target.database);
                put(environment, "PGUSER", user);
                put(environment, "PGPASSWORD", password);
                put(environment, "PGSSLMODE", parameter(url, "sslmode"));
            }
            case MySQL, MariaDB -> {
                arguments.add("--protocol=TCP");
                arguments.add("--host=" + target.host);
                arguments.add("--port=" + target.port);
                if (!user.isEmpty()) {
                    arguments.add("--user=" + user);
                }
                if (!target.database.isEmpty()) {
                    arguments.add("--database=" + target.database);
                }
                put(environment, "MYSQL_PWD", password);
            }
            case SQLServer -> {
                String server = target.host.contains("\\") && !target.portGiven
                        ? target.host // a named instance, found through the browser service
                        : "tcp:" + target.host + "," + target.port;
                arguments.add("-S");
                arguments.add(server);
                if (user.isEmpty()) {
                    arguments.add("-E"); // the Windows account
                } else {
                    arguments.add("-U");
                    arguments.add(plain(user, "user name"));
                }
                if (!target.database.isEmpty()) {
                    arguments.add("-d");
                    arguments.add(plain(target.database, "database name"));
                }
                arguments.add("-C"); // as the connection itself: the server's certificate is not checked
                put(environment, "SQLCMDPASSWORD", password);
            }
            case Redis -> {
                arguments.add("-h");
                arguments.add(target.host);
                arguments.add("-p");
                arguments.add(target.port);
                if (!target.database.isEmpty()) {
                    arguments.add("-n");
                    arguments.add(plain(target.database, "database number"));
                }
                if (!user.isEmpty()) {
                    arguments.add("--user");
                    arguments.add(plain(user, "user name"));
                }
                if (url.startsWith("rediss:")) {
                    arguments.add("--tls");
                }
                put(environment, "REDISCLI_AUTH", password);
            }
            default -> throw new IllegalStateException("No client for " + type);
        }
        return new ClientCommand(programs, arguments, environment);
    }

    /** {@code ssh} to the server a connection goes through. A password or passphrase is asked for by ssh: see {@link SshLogin}. */
    public static ClientCommand ssh(SshConfig ssh) {
        if (ssh == null) {
            throw new IllegalArgumentException("This connection has no SSH server.");
        }
        String host = plain(text(ssh.getHost()), "SSH host");
        String user = plain(text(ssh.getUser()), "SSH user");
        if (host.isEmpty() || user.isEmpty() || (host + user).chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("The SSH host and user of this connection are not usable.");
        }
        List<String> arguments = new ArrayList<>(List.of("-p", Integer.toString(ssh.getPort() > 0 ? ssh.getPort() : 22)));
        if (SshConfig.KEY.equals(ssh.getAuth()) && !text(ssh.getKeyPath()).isEmpty()) {
            arguments.add("-i");
            arguments.add(plain(ssh.getKeyPath(), "key file"));
        }
        arguments.add("--");
        arguments.add(user + "@" + host);
        return new ClientCommand(List.of("ssh"), arguments, new LinkedHashMap<>());
    }

    /**
     * The command as a person would type it, without the password. The settings that go through the environment for PostgreSQL are
     * written as options here.
     */
    public String toLine() {
        StringBuilder line = new StringBuilder(programs.getFirst());
        if (programs.getFirst().equals("psql")) {
            option(line, "-h", environment.get("PGHOST"));
            option(line, "-p", environment.get("PGPORT"));
            option(line, "-U", environment.get("PGUSER"));
            option(line, "-d", environment.get("PGDATABASE"));
        }
        arguments.forEach(argument -> line.append(' ').append(quoted(argument)));
        return line.toString();
    }

    private static void option(StringBuilder line, String option, String value) {
        if (value != null) {
            line.append(' ').append(option).append(' ').append(quoted(value));
        }
    }

    private static String quoted(String argument) {
        return argument.matches("[A-Za-z0-9_@%+=:,./\\\\-]+") ? argument : '"' + argument.replace("\"", "\\\"") + '"';
    }

    // ------------------------------------------------------------------------------------ reading a URL

    private static class Target {
        private String host;
        private String port;
        private boolean portGiven;
        private String database;
    }

    private static Target target(String url, ConnectionTypes type) {
        Matcher m = url == null ? null : AUTHORITY.matcher(url);
        if (m == null || !m.find()) {
            throw new IllegalArgumentException("The connection's URL names no server (//host:port).");
        }
        String authority = m.group(1).substring(m.group(1).lastIndexOf('@') + 1);
        if (authority.contains(",")) {
            throw new IllegalArgumentException("A URL with several servers cannot be opened in a terminal.");
        }
        Target target = new Target();
        int colon = authority.lastIndexOf(':');
        if (colon > authority.lastIndexOf(']')) { // an IPv6 address stands in brackets
            target.host = authority.substring(0, colon);
            target.port = authority.substring(colon + 1);
            target.portGiven = true;
        } else {
            target.host = authority;
            target.port = type.getDefaultPort();
        }
        target.host = plain(target.host.replace("[", "").replace("]", ""), "host");
        if (target.host.isEmpty()) {
            target.host = "localhost";
        }
        if (!target.port.matches("\\d{1,5}")) {
            throw new IllegalArgumentException("The port in the connection's URL is not a number.");
        }
        if (type == ConnectionTypes.SQLServer) {
            String database = parameter(url, "databaseName");
            target.database = text(database.isEmpty() ? parameter(url, "database") : database);
        } else {
            target.database = text(m.group(2));
        }
        return target;
    }

    /** A parameter of a JDBC URL, after {@code ?}, {@code &} or {@code ;}; empty when it has none. */
    private static String parameter(String url, String name) {
        Matcher m = Pattern.compile("[?&;]" + Pattern.quote(name) + "=([^&;]*)", Pattern.CASE_INSENSITIVE).matcher(url);
        return m.find() ? m.group(1) : "";
    }

    private static String file(String url) {
        String path = url.substring(url.indexOf(':', "jdbc:".length()) + 1);
        int query = path.indexOf('?');
        if (query >= 0 && !path.toLowerCase(Locale.ROOT).startsWith("file:")) {
            path = path.substring(0, query);
        }
        if (path.isBlank() || path.equals(":memory:") || path.startsWith("file::memory:") || path.startsWith(":resource:")) {
            throw new IllegalArgumentException("This database is not a file, so no other program can open it.");
        }
        return plain(path, "file name");
    }

    /** A value that stands alone on a command line must not look like an option. */
    private static String plain(String value, String what) {
        if (value.startsWith("-")) {
            throw new IllegalArgumentException("The " + what + " of this connection starts with '-', which a program would read as an option.");
        }
        return value;
    }

    private static void put(Map<String, String> environment, String name, String value) {
        if (value != null && !value.isEmpty()) {
            environment.put(name, value);
        }
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }
}
