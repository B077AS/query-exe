package io.github.b077as.queryexe.api;

import java.util.LinkedHashMap;
import java.util.Map;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.b077as.jolt.Rpc;
import io.github.b077as.queryexe.app.Params;
import io.github.b077as.queryexe.generate.GeneratorService;
import io.github.b077as.queryexe.generate.Rule;

/** Filling a table with generated rows. */
class GenerateApi {

    private GeneratorService generator;

    GenerateApi(GeneratorService generator) {
        this.generator = generator;
    }

    void register(Rpc rpc) {
        rpc.on("generate.describe", JsonObject.class, p -> generator.describe(target(p)));
        rpc.on("generate.preview", JsonObject.class, p -> generator.preview(target(p), settings(p)));
        rpc.on("generate.test", JsonObject.class, p -> Map.of("rows", generator.test(target(p), settings(p))));
        rpc.on("generate.run", JsonObject.class, p -> {
            generator.start(Params.string(p, "jobId"), target(p), settings(p));
            return Map.of("ok", true);
        });
        rpc.on("generate.cancel", JsonObject.class, p -> {
            generator.cancel(Params.string(p, "jobId"));
            return Map.of("ok", true);
        });
        rpc.on("generate.removeRows", JsonObject.class, p -> Map.of("deleted", generator.removeRows(Params.string(p, "jobId"))));
        rpc.on("generate.forget", JsonObject.class, p -> {
            generator.forget(Params.string(p, "jobId"));
            return Map.of("ok", true);
        });
    }

    private static GeneratorService.Target target(JsonObject p) {
        return new GeneratorService.Target(Params.string(p, "connectionId"), Params.string(p, "container"), Params.string(p, "table"));
    }

    private static GeneratorService.Settings settings(JsonObject p) {
        if (!p.has("rules") || !p.get("rules").isJsonObject()) {
            throw new IllegalArgumentException("rules is required");
        }
        Map<String, Rule> rules = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : p.getAsJsonObject("rules").entrySet()) {
            if (!entry.getValue().isJsonObject()) {
                throw new IllegalArgumentException("Every rule must be an object");
            }
            JsonObject rule = entry.getValue().getAsJsonObject();
            rules.put(entry.getKey(), new Rule(Params.string(rule, "kind"), Params.optionalStringMap(rule, "options"),
                    Params.integer(rule, "nullPercent")));
        }
        return new GeneratorService.Settings(wholeNumber(p, "rows"), Params.integer(p, "batch"), wholeNumber(p, "seed"), rules);
    }

    private static long wholeNumber(JsonObject p, String key) {
        JsonElement value = p.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(key + " is required and must be a number");
        }
        return value.getAsLong();
    }
}
