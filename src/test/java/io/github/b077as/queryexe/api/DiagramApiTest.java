package io.github.b077as.queryexe.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiagramApiTest {

    @TempDir
    private Path folder;

    private final List<String> suggested = new ArrayList<>();

    /** An api whose save dialog answers {@code chosen}; null is a cancelled dialog. */
    private DiagramApi api(Path chosen) {
        return new DiagramApi(new FileChooser() {
            @Override
            public Optional<Path> open(String title, String filterName, String... extensions) {
                return Optional.empty();
            }

            @Override
            public Optional<Path> save(String title, String suggestedName, String filterName, String... extensions) {
                suggested.add(suggestedName);
                return Optional.ofNullable(chosen);
            }
        });
    }

    private static JsonObject request(String format, String name, String content) {
        JsonObject p = new JsonObject();
        p.addProperty("format", format);
        p.addProperty("name", name);
        p.addProperty("content", content);
        return p;
    }

    @Test
    void writesSvgAsText() throws IOException {
        Path target = folder.resolve("shop.svg");
        Object result = api(target).save(request("svg", "shop", "<svg>é</svg>"));
        assertEquals(Map.of("path", target.toString()), result);
        assertEquals("<svg>é</svg>", Files.readString(target));
    }

    @Test
    void writesPngBytesAndAddsTheExtension() throws IOException {
        byte[] bytes = {(byte) 0x89, 'P', 'N', 'G'};
        api(folder.resolve("shop")).save(request("png", "shop", Base64.getEncoder().encodeToString(bytes)));
        assertArrayEquals(bytes, Files.readAllBytes(folder.resolve("shop.png")));
    }

    @Test
    void suggestsAUsableFileName() throws IOException {
        Object result = api(null).save(request("svg", "a/b:c?", "<svg/>"));
        assertEquals(Map.of("cancelled", true), result);
        assertEquals(List.of("a_b_c_.svg"), suggested);
    }

    @Test
    void refusesOtherFormats() {
        assertThrows(IllegalArgumentException.class, () -> api(null).save(request("exe", "shop", "x")));
    }
}
