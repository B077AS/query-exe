package io.github.b077as.queryexe.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.mariadb.jdbc.Configuration;
import org.mariadb.jdbc.export.SslMode;


/** TLS stays opt-in for MariaDB, whose driver would otherwise require it. */
class ConnectionPropertiesTest {

    private static SslMode mariaDbMode(String url) throws Exception {
        return Configuration.parse(url, DatabaseConnection.properties(url, "root", "secret")).sslMode();
    }

    @Test
    void mariaDbConnectsWithoutTlsUnlessTheUrlAsksForIt() throws Exception {
        assertEquals(SslMode.DISABLE, mariaDbMode("jdbc:mariadb://localhost:3306/shop"));
        assertEquals(SslMode.VERIFY_FULL, mariaDbMode("jdbc:mariadb://localhost:3306/shop?sslMode=verify-full"));
        assertEquals(SslMode.TRUST, mariaDbMode("jdbc:mariadb://localhost:3306/shop?sslMode=trust"));
        assertEquals(SslMode.VERIFY_FULL, mariaDbMode("jdbc:mariadb://localhost:3306/shop?useSSL=true"));
    }

    @Test
    void otherEnginesGetOnlyTheCredentials() {
        assertNull(DatabaseConnection.properties("jdbc:mysql://localhost:3306/shop", "root", "secret").getProperty("sslMode"));
        assertNull(DatabaseConnection.properties("jdbc:sqlite:shop.db", null, null).getProperty("user"));
    }
}
