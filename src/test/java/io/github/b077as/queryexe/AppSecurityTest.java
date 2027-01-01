package io.github.b077as.queryexe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;

import io.github.b077as.jolt.SecurityPolicy;
import org.junit.jupiter.api.Test;

class AppSecurityTest {

    /**
     * The policy is Jolt's default, which has one source beyond the page itself: the binary channel the terminals run over. Fail
     * if the default ever lets more through.
     */
    @Test
    void thePageMayRunOnlyItsOwnScriptsAndReachNothingElse() {
        SecurityPolicy policy = App.security(false);
        String csp = policy.appContentSecurityPolicy();
        assertTrue(csp.contains("script-src 'self' 'wasm-unsafe-eval'"), csp);
        assertTrue(csp.contains("connect-src 'self' data: blob: ws://127.0.0.1:*;"), csp);
        assertEquals(1, csp.split("127\\.0\\.0\\.1", -1).length - 1, csp);
        assertTrue(policy.blockDownloads());
        assertEquals(Set.of(), policy.trustedOrigins());
    }

    @Test
    void onlyDevModeTrustsTheDevServer() {
        assertEquals(Set.of("http://127.0.0.1:5173"), App.security(true).trustedOrigins());
    }
}
