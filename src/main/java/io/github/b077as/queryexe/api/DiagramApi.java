package io.github.b077as.queryexe.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import com.google.gson.JsonObject;
import io.github.b077as.queryexe.app.Params;
import io.github.b077as.jolt.Rpc;

/** Saving the ER diagram as a picture. The page draws it; Java asks where to put it and writes the file. */
class DiagramApi {

    private final FileChooser chooser;

    DiagramApi(FileChooser chooser) {
        this.chooser = chooser;
    }

    void register(Rpc rpc) {
        rpc.on("diagram.save", JsonObject.class, this::save);
    }

    /** {@code content} is the SVG text for "svg", and the file's bytes in base64 for "png". */
    Object save(JsonObject p) throws IOException {
        String format = Params.string(p, "format");
        if (!format.equals("png") && !format.equals("svg")) {
            throw new IllegalArgumentException("Unknown format: " + format);
        }
        String content = Params.string(p, "content");
        byte[] bytes = format.equals("png") ? Base64.getDecoder().decode(content) : content.getBytes(StandardCharsets.UTF_8);
        // a schema may be named with characters a file cannot have
        String name = Params.string(p, "name").replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        Optional<Path> chosen = chooser.save("Save diagram", name + "." + format, format.toUpperCase(Locale.ROOT) + " images", format);
        if (chosen.isEmpty()) {
            return Map.of("cancelled", true);
        }
        Path target = chosen.get();
        if (!target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith("." + format)) {
            target = target.resolveSibling(target.getFileName() + "." + format);
        }
        Files.write(target, bytes);
        return Map.of("path", target.toString());
    }
}
