package io.github.b077as.queryexe.terminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;

import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.SshConfig;
import org.junit.jupiter.api.Test;

class ClientCommandTest {

    private static final String SECRET = "s3cret pass\"word";

    private static ConnectionProfile profile(String type, String url) {
        ConnectionProfile profile = new ConnectionProfile();
        profile.setDbType(type);
        profile.setFullUrl(url);
        profile.setUsername("ana");
        profile.setPassword(SECRET);
        return profile;
    }

    private static ClientCommand command(String type, String url) {
        return ClientCommand.of(profile(type, url), url);
    }

    @Test
    void thePasswordIsNeverOnACommandLine() {
        for (ClientCommand command : List.of(
                command("PostgreSQL", "jdbc:postgresql://db:5432/shop"),
                command("MySQL", "jdbc:mysql://db:3306/shop"),
                command("MariaDB", "jdbc:mariadb://db:3306/shop"),
                command("SQLServer", "jdbc:sqlserver://db:1433;databaseName=shop;encrypt=false"),
                command("Redis", "redis://db:6379/0"))) {
            assertFalse(String.join(" ", command.getArguments()).contains("s3cret"), command.toString());
            assertFalse(command.toLine().contains("s3cret"), command.toLine());
            assertEquals(List.of(SECRET), command.getEnvironment().values().stream().filter(SECRET::equals).toList());
        }
    }

    @Test
    void postgresIsToldEverythingThroughTheEnvironment() {
        ClientCommand command = command("PostgreSQL", "jdbc:postgresql://127.0.0.1:61000/shop?sslmode=require&password=x");
        assertEquals(List.of(), command.getArguments());
        assertEquals(Map.of("PGHOST", "127.0.0.1", "PGPORT", "61000", "PGDATABASE", "shop", "PGUSER", "ana",
                "PGPASSWORD", SECRET, "PGSSLMODE", "require"), command.getEnvironment());
        assertEquals("psql -h 127.0.0.1 -p 61000 -U ana -d shop", command.toLine());
    }

    @Test
    void mysqlAndMariaDbGoOverTcp() {
        assertEquals("mysql --protocol=TCP --host=db --port=3306 --user=ana --database=shop",
                command("MySQL", "jdbc:mysql://db/shop?useSSL=false").toLine());
        assertEquals(List.of("mariadb", "mysql"), command("MariaDB", "jdbc:mariadb://db:3307/").getPrograms());
    }

    @Test
    void sqlServerUsesItsOwnWayOfNamingAServer() {
        assertEquals("sqlcmd -S tcp:db,1433 -U ana -d shop -C",
                command("SQLServer", "jdbc:sqlserver://db:1433;databaseName=shop;encrypt=false").toLine());
        ConnectionProfile windows = profile("SQLServer", "jdbc:sqlserver://host\\SQLEXPRESS;databaseName=shop");
        windows.setUsername("");
        assertEquals("sqlcmd -S host\\SQLEXPRESS -E -d shop -C", ClientCommand.of(windows, windows.getFullUrl()).toLine());
    }

    @Test
    void sqliteOpensItsFile() {
        assertEquals("sqlite3 \"C:/My Data/shop.db\"", command("SQLite", "jdbc:sqlite:C:/My Data/shop.db").toLine());
        assertThrows(IllegalArgumentException.class, () -> command("SQLite", "jdbc:sqlite::memory:"));
    }

    @Test
    void h2HasNoClient() {
        assertThrows(IllegalArgumentException.class, () -> command("H2", "jdbc:h2:mem:x"));
    }

    @Test
    void nothingOfAConnectionIsReadAsAnOption() {
        assertThrows(IllegalArgumentException.class, () -> command("SQLite", "jdbc:sqlite:-init"));
        assertThrows(IllegalArgumentException.class, () -> command("MySQL", "jdbc:mysql://--defaults-file=x/shop"));
        ConnectionProfile profile = profile("SQLServer", "jdbc:sqlserver://db:1433;databaseName=-i");
        assertThrows(IllegalArgumentException.class, () -> ClientCommand.of(profile, profile.getFullUrl()));
        assertThrows(IllegalArgumentException.class, () -> command("PostgreSQL", "jdbc:postgresql://a:1,b:2/shop"));
    }

    @Test
    void sshGetsPortKeyAndTarget() {
        SshConfig ssh = new SshConfig();
        ssh.setHost("jump.example.com");
        ssh.setPort(2222);
        ssh.setUser("deploy");
        ssh.setAuth(SshConfig.KEY);
        ssh.setKeyPath("C:/keys/id_ed25519");
        assertEquals(List.of("-p", "2222", "-i", "C:/keys/id_ed25519", "--", "deploy@jump.example.com"), ClientCommand.ssh(ssh).getArguments());
        ssh.setHost("-oProxyCommand=calc");
        assertThrows(IllegalArgumentException.class, () -> ClientCommand.ssh(ssh));
        ssh.setHost("jump example");
        assertThrows(IllegalArgumentException.class, () -> ClientCommand.ssh(ssh));
        assertThrows(IllegalArgumentException.class, () -> ClientCommand.ssh(null));
    }
}
