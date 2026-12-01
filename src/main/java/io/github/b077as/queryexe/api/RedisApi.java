package io.github.b077as.queryexe.api;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import com.google.gson.JsonObject;
import io.github.b077as.jolt.Rpc;
import io.github.b077as.queryexe.app.Params;
import io.github.b077as.queryexe.connection.DatabaseConnection;
import io.github.b077as.queryexe.redis.RedisBrowser;
import io.github.b077as.queryexe.redis.RedisClient;
import io.github.b077as.queryexe.redis.RedisCommands;

/** The Redis part of the connection tree. */
class RedisApi {

    private static final int BATCH = 500;

    void register(Rpc rpc) {
        rpc.on("redis.databases", JsonObject.class, p -> {
            RedisClient client = client(p);
            return Map.of("databases", RedisBrowser.databases(client), "current", client.database());
        });
        rpc.on("redis.keys", JsonObject.class, p -> {
            String match = Params.optionalString(p, "match");
            return RedisBrowser.scan(client(p), Params.integer(p, "database"), Params.string(p, "cursor"), match.isEmpty() ? "*" : match, BATCH);
        });
        rpc.on("redis.expire", JsonObject.class, p -> {
            RedisBrowser.expire(client(p), Params.integer(p, "database"), key(p), Long.parseLong(Params.string(p, "seconds")));
            return Map.of("ok", true);
        });
        rpc.on("redis.rename", JsonObject.class, p -> {
            // the new name is the name as typed, not a quoted argument
            byte[] to = Params.string(p, "to").getBytes(StandardCharsets.UTF_8);
            RedisBrowser.rename(client(p), Params.integer(p, "database"), key(p), to);
            return Map.of("arg", RedisCommands.quote(to));
        });
        rpc.on("redis.delete", JsonObject.class, p -> {
            RedisBrowser.delete(client(p), Params.integer(p, "database"), key(p));
            return Map.of("ok", true);
        });
    }

    /** The key, sent as a command argument the way the tree and the grids name it. */
    private static byte[] key(JsonObject p) {
        return RedisCommands.arguments(Params.string(p, "key")).get(0);
    }

    private static RedisClient client(JsonObject p) {
        RedisClient client = DatabaseConnection.getInstance().redis(Params.string(p, "connectionId"));
        if (client == null) {
            throw new IllegalStateException("This connection is not open. Connect first.");
        }
        return client;
    }
}
