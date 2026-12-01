package io.github.b077as.queryexe.connection;

import io.github.b077as.queryexe.monitor.ServerMonitor;

import lombok.Getter;
import io.github.b077as.queryexe.engine.Dialect;
import io.github.b077as.queryexe.engine.SchemaReader;
import io.github.b077as.queryexe.engine.h2.*;
import io.github.b077as.queryexe.engine.mariadb.*;
import io.github.b077as.queryexe.engine.mysql.*;
import io.github.b077as.queryexe.engine.postgres.*;
import io.github.b077as.queryexe.engine.sqlite.*;
import io.github.b077as.queryexe.engine.sqlserver.*;
import io.github.b077as.queryexe.connection.driver.DriverInfo;

import java.sql.Connection;
import java.util.function.BiFunction;
import java.util.function.Supplier;

@Getter
public enum ConnectionTypes {

    MariaDB(
            new MariaDbDialect(), MariaDbReader::new, () -> new MySqlMonitor(true),
            "jdbc:mariadb://%s:%s/%s",
            "3306",
            DatabaseStructure.SERVER,
            new DriverInfo(
                    "MariaDB",
                    "4.0.0",
                    "org.mariadb.jdbc.Driver",
                    "https://repo1.maven.org/maven2/org/mariadb/jdbc/mariadb-java-client/4.0.0/mariadb-java-client-4.0.0.jar",
                    "mariadb-java-client-4.0.0.jar"
            ),
            "org.mariadb.jdbc",
            "mariadb-java-client",
            "jdbc:mariadb:"
    ),
    MySQL(
            new MySqlDialect(), MySqlReader::new, () -> new MySqlMonitor(false),
            "jdbc:mysql://%s:%s/%s",
            "3306",
            DatabaseStructure.SERVER,
            new DriverInfo(
                    "MySQL",
                    "26.10.0",
                    "com.mysql.cj.jdbc.Driver",
                    "https://repo1.maven.org/maven2/com/mysql/mysql-connector-j/26.10.0/mysql-connector-j-26.10.0.jar",
                    "mysql-connector-j-26.10.0.jar"
            ),
            "com.mysql",
            "mysql-connector-j",
            "jdbc:mysql:"
    ),
    PostgreSQL(
            new PostgresDialect(), PostgresReader::new, PostgresMonitor::new,
            "jdbc:postgresql://%s:%s/%s",
            "5432",
            DatabaseStructure.SERVER,
            new DriverInfo(
                    "PostgreSQL",
                    "42.7.15",
                    "org.postgresql.Driver",
                    "https://repo1.maven.org/maven2/org/postgresql/postgresql/42.7.15/postgresql-42.7.15.jar",
                    "postgresql-42.7.15.jar"
            ),
            "org.postgresql",
            "postgresql",
            "jdbc:postgresql:"
    ),
    SQLServer(
            new SqlServerDialect(), SqlServerReader::new, SqlServerMonitor::new,
            "jdbc:sqlserver://%s:%s;databaseName=%s;encrypt=false;SelectMethod=cursor",
            "1433",
            DatabaseStructure.SERVER,
            new DriverInfo(
                    "SQLServer",
                    "13.6.3.jre11",
                    "com.microsoft.sqlserver.jdbc.SQLServerDriver",
                    "https://repo1.maven.org/maven2/com/microsoft/sqlserver/mssql-jdbc/13.6.3.jre11/mssql-jdbc-13.6.3.jre11.jar",
                    "mssql-jdbc-13.6.3.jre11.jar"
            ),
            "com.microsoft.sqlserver",
            "mssql-jdbc",
            "jdbc:sqlserver:"
    ),
    H2(
            new H2Dialect(), H2Reader::new, H2Monitor::new,
            null,
            null,
            DatabaseStructure.FILE,
            new DriverInfo(
                    "H2",
                    "2.5.252",
                    "org.h2.Driver",
                    "https://repo1.maven.org/maven2/com/h2database/h2/2.5.252/h2-2.5.252.jar",
                    "h2-2.5.252.jar"
            ),
            "com.h2database",
            "h2",
            "jdbc:h2:"
    ),
    SQLite(
            new SqliteDialect(), SqliteReader::new, () -> null,
            null,
            null,
            DatabaseStructure.FILE,
            new DriverInfo(
                    "SQLite",
                    "3.54.1.0",
                    "org.sqlite.JDBC",
                    "https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.54.1.0/sqlite-jdbc-3.54.1.0.jar",
                    "sqlite-jdbc-3.54.1.0.jar"
            ),
            "org.xerial",
            "sqlite-jdbc",
            "jdbc:sqlite:"
    ),
    /** Not a SQL database: no dialect, schema reader or JDBC driver. See the {@code redis} package. */
    Redis(
            null, null, () -> null,
            "redis://%s:%s/%s",
            "6379",
            DatabaseStructure.KEY_VALUE,
            null,
            null,
            null,
            "redis://"
    );

    private Dialect dialect;
    private BiFunction<Connection, ConnectionProfile, SchemaReader> readerFactory;
    private Supplier<ServerMonitor> monitorFactory;
    private String baseUrl;
    private String defaultPort;
    private DatabaseStructure mode;
    private DriverInfo defaultDriverInfo;
    private String mavenGroupId;
    private String mavenArtifactId;
    private String jdbcPrefix;

    ConnectionTypes(Dialect dialect, BiFunction<Connection, ConnectionProfile, SchemaReader> readerFactory,
                    Supplier<ServerMonitor> monitorFactory, String baseUrl, String defaultPort,
                    DatabaseStructure mode, DriverInfo defaultDriverInfo,
                    String mavenGroupId, String mavenArtifactId, String jdbcPrefix) {
        this.dialect = dialect;
        this.readerFactory = readerFactory;
        this.monitorFactory = monitorFactory;
        this.baseUrl = baseUrl;
        this.defaultPort = defaultPort;
        this.mode = mode;
        this.defaultDriverInfo = defaultDriverInfo;
        this.mavenGroupId = mavenGroupId;
        this.mavenArtifactId = mavenArtifactId;
        this.jdbcPrefix = jdbcPrefix;
    }

    /** The reader for this engine on a JDBC connection that belongs to {@code profile}. */
    public SchemaReader reader(Connection connection, ConnectionProfile profile) {
        return readerFactory.apply(connection, profile);
    }

    /** What the server monitor reads for this engine, or null when there is nothing to monitor (SQLite is a file, not a server). */
    public ServerMonitor createMonitor() {
        return monitorFactory.get();
    }

    public boolean isFileBased() {
        return mode == DatabaseStructure.FILE;
    }

    /** Whether this engine is reached through JDBC and speaks SQL. */
    public boolean isJdbc() {
        return mode != DatabaseStructure.KEY_VALUE;
    }

    public enum DatabaseStructure {
        SERVER,
        FILE,
        KEY_VALUE
    }
}
