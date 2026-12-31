package io.github.b077as.queryexe.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.DatabaseConnection;

/** The query tabs: what a manual-commit tab counts as waiting for a commit, and one script at a time per tab. */
class WorkspaceTest {

    private final String connectionId = "ws-" + UUID.randomUUID();
    private final BlockingQueue<Map<?, ?>> finished = new LinkedBlockingQueue<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean holdScripts;

    private final Workspace workspace = new Workspace((name, data) -> {
        if (name.equals("query.started") && holdScripts) {
            await(release);
        }
        if (name.equals("query.finished")) {
            finished.add((Map<?, ?>) data);
        }
    });

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @BeforeEach
    void connect() throws Exception {
        ConnectionProfile profile = ConnectionProfile.custom(connectionId, "w", "H2", "jdbc:h2:mem:" + connectionId + ";DB_CLOSE_DELAY=-1", "", "", null);
        DatabaseConnection.getInstance().initialize(profile);
        try (Statement s = DatabaseConnection.getInstance().sharedConnection(connectionId).createStatement()) {
            s.execute("CREATE TABLE t(id INT PRIMARY KEY)");
            s.execute("INSERT INTO t VALUES (1), (2)");
        }
    }

    @AfterEach
    void disconnect() throws Exception {
        release.countDown();
        workspace.closeAllTabs().get(10, TimeUnit.SECONDS);
        DatabaseConnection.getInstance().close(connectionId);
    }

    /** Runs one statement in the tab and returns how many statements then wait for a commit. */
    private int pendingAfter(String tab, String sql) throws Exception {
        workspace.run(tab, connectionId, "run", List.of(new Workspace.StatementRange(sql, 0, sql.length())));
        Map<?, ?> done = finished.poll(10, TimeUnit.SECONDS);
        assertNotNull(done, "the script did not finish");
        assertEquals(true, done.get("ok"), sql);
        return (Integer) done.get("pending");
    }

    private void manual(String tab) throws Exception {
        workspace.setTransactionMode(tab, connectionId, true, "");
    }

    @Test
    void aChangeThatReportsNoRowsCanStillBeCommitted() throws Exception {
        manual("a");

        // neither reports a row, and neither starts with CREATE, DROP or ALTER (PostgreSQL's TRUNCATE is like this too)
        assertEquals(1, pendingAfter("a", "COMMENT ON TABLE t IS 'x'"));
        assertEquals(2, pendingAfter("a", "GRANT SELECT ON t TO PUBLIC"));
    }

    @Test
    void aStatementThatMayWriteWhileAnsweringRowsIsCounted() throws Exception {
        manual("a");

        assertEquals(1, pendingAfter("a", "CALL ABS(-1)"));
    }

    @Test
    void whatChangesNothingIsNotCounted() throws Exception {
        manual("a");

        assertEquals(0, pendingAfter("a", "SELECT * FROM t"));
        assertEquals(0, pendingAfter("a", "UPDATE t SET id = id WHERE id = 99"));
        assertEquals(0, pendingAfter("a", "DELETE FROM t WHERE id = 99"));
        assertEquals(0, pendingAfter("a", "SET @x = 1"));
    }

    @Test
    void changedRowsAreCountedOncePerStatementAndCommitForgetsThem() throws Exception {
        manual("a");

        assertEquals(1, pendingAfter("a", "INSERT INTO t VALUES (3), (4)"));
        assertEquals(2, pendingAfter("a", "DELETE FROM t WHERE id = 3"));
        assertEquals(0, pendingAfter("a", "COMMIT"));
    }

    @Test
    void onlyOneOfManySimultaneousRunsGetsTheTab() throws Exception {
        holdScripts = true;
        List<Workspace.StatementRange> statements = List.of(new Workspace.StatementRange("SELECT 1", 0, 8));
        for (int round = 0; round < 30; round++) {
            String tab = "tab" + round;
            AtomicInteger accepted = new AtomicInteger();
            CountDownLatch go = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                threads.add(Thread.ofPlatform().start(() -> {
                    await(go);
                    try {
                        workspace.run(tab, connectionId, "run", statements);
                        accepted.incrementAndGet();
                    } catch (IllegalStateException busy) {
                        // what all but one must get
                    }
                }));
            }
            go.countDown();
            for (Thread thread : threads) {
                thread.join();
            }
            assertEquals(1, accepted.get(), "round " + round);
        }
    }
}
