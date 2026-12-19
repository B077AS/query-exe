package io.github.b077as.queryexe.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class ReleaseNotesTest {

    @Test
    void keepsPublishedReleasesAndStripsTheV() {
        String json = """
                [{"tag_name":"v1.5.0","published_at":"2026-12-18T10:00:00Z","body":"## Added\\n- one","html_url":"https://x/1.5.0","draft":false,"prerelease":false},
                 {"tag_name":"v1.5.1-rc1","published_at":"2026-12-19T10:00:00Z","body":"","html_url":"u","draft":false,"prerelease":true},
                 {"tag_name":"v1.6.0","published_at":null,"body":null,"html_url":"u","draft":true,"prerelease":false},
                 {"tag_name":"1.4.2","published_at":"2026-12-02T10:00:00Z","body":null,"html_url":"https://x/1.4.2"}]
                """;
        List<Map<String, String>> releases = ReleaseNotes.parse(json);
        assertEquals(2, releases.size());
        assertEquals("1.5.0", releases.get(0).get("version"));
        assertEquals("## Added\n- one", releases.get(0).get("body"));
        assertEquals("1.4.2", releases.get(1).get("version"));
        assertEquals("", releases.get(1).get("body"));
    }
}
