package io.github.b077as.queryexe.agent;

import com.google.gson.JsonObject;
import io.github.b077as.jolt.mcp.McpCall;
import io.github.b077as.jolt.mcp.McpToolException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * What an agent's call needs from the window: the tabs live in the page, and only the person in front of it can allow a change.
 * A request waits here until the page takes it (it may still be loading), and the call waits until the page answers. Only
 * QueryExe's own page can answer: an agent has no way to reach it.
 */
final class AgentPage {

    private record Request(long id, String action, Map<String, Object> args, CompletableFuture<JsonObject> reply) {
    }

    private final Map<Long, Request> open = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Request> waiting = new ConcurrentLinkedQueue<>();
    private final AtomicLong ids = new AtomicLong();
    private volatile BiConsumer<String, Object> events = (name, data) -> {
    };

    void sendEventsTo(BiConsumer<String, Object> events) {
        this.events = events;
    }

    /**
     * @param silence what the agent is told when the page does not answer in time
     * @throws McpToolException with what the page said was wrong, or {@code silence}
     */
    JsonObject ask(McpCall call, String action, Map<String, Object> args, Duration wait, String silence) throws InterruptedException {
        long id = ids.incrementAndGet();
        CompletableFuture<JsonObject> reply = new CompletableFuture<>();
        Request request = new Request(id, action, args, reply);
        open.put(id, request);
        waiting.add(request);
        call.onCancel(() -> reply.cancel(false));
        events.accept("agents.request", Map.of());
        try {
            return reply.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new McpToolException(silence);
        } catch (CancellationException e) {
            throw new McpToolException("cancelled");
        } catch (ExecutionException e) {
            throw new McpToolException(e.getCause().getMessage());
        } finally {
            open.remove(id);
            waiting.remove(request);
            if (!reply.isDone() || reply.isCancelled()) {
                reply.cancel(false);
                events.accept("agents.cancel", Map.of("id", id)); // a question still on screen goes away
            }
        }
    }

    /** The requests the page has not seen yet; each is handed out once. */
    List<Map<String, Object>> take() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Request request = waiting.poll(); request != null; request = waiting.poll()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", request.id());
            entry.put("action", request.action());
            entry.put("args", request.args());
            out.add(entry);
        }
        return out;
    }

    /** @param error what went wrong, or null when {@code result} is the answer */
    void reply(long id, JsonObject result, String error) {
        Request request = open.get(id);
        if (request == null) {
            return; // the call gave up meanwhile
        }
        if (error != null) {
            request.reply().completeExceptionally(new IllegalStateException(error));
        } else {
            request.reply().complete(result);
        }
    }

    /** The page was replaced: what it was asked is lost with it. */
    void reset() {
        waiting.clear();
        for (Request request : open.values()) {
            request.reply().completeExceptionally(new IllegalStateException("QueryExe's window was reloaded. Try again."));
        }
    }
}
