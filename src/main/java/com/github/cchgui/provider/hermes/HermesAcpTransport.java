package com.github.cchgui.provider.hermes;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;  // FIX #31 (БАГ #7)

/**
 * Reads/writes ACP JSON-RPC frames over child process stdio.
 * 
 * ACP frame format (one per message):
 *   Content-Length: <N>\r\n
 *   \r\n
 *   <JSON-RPC body of N bytes>
 */
public class HermesAcpTransport implements Closeable {

    private final BufferedReader reader;
    private final BufferedWriter writer;
    // FIX #31 (БАГ #7 из второго аудита): AtomicInteger вместо int.
    // Неатомарный nextRequestId++ при параллельных request() → одинаковый id
    // → ответ приписан не тому запросу. AtomicInteger.incrementAndGet() потокобезопасен.
    private final AtomicInteger nextRequestId = new AtomicInteger(1);

    public HermesAcpTransport(InputStream stdin, OutputStream stdout) {
        this.reader = new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8));
        this.writer = new BufferedWriter(new OutputStreamWriter(stdout, StandardCharsets.UTF_8));
    }

    /**
     * Send a JSON-RPC request and return the response.
     *
     * hermes acp uses newline-delimited JSON (one JSON object per line),
     * NOT Content-Length-prefixed framing. Each message is a single
     * line of JSON terminated by \n.
     */
    public JsonObject request(String method, JsonObject params) throws IOException {
        int id = nextRequestId.incrementAndGet();
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", id);
        req.addProperty("method", method);
        if (params != null && params.size() > 0) {
            req.add("params", params);
        }

        // hermes acp: newline-delimited JSON
        writer.write(req.toString());
        writer.write("\n");
        writer.flush();

        return readResponse();
    }

    /**
     * Send a JSON-RPC notification (no response expected).
     *
     * hermes acp: newline-delimited JSON — same as request().
     */
    public void notify(String method, JsonObject params) throws IOException {
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("method", method);
        if (params != null && params.size() > 0) {
            req.add("params", params);
        }

        writer.write(req.toString());
        writer.write("\n");
        writer.flush();
    }

    /**
     * Read the next JSON-RPC message (response or notification).
     * Returns null on EOF.
     *
     * hermes acp: newline-delimited JSON — one JSON object per line.
     * Read a line, try to parse as JSON. Skip empty/stderr lines.
     */
    public JsonObject readMessage() throws IOException {
        String line;
        while (true) {
            line = reader.readLine();
            if (line == null) return null; // EOF

            line = line.trim();
            if (line.isEmpty()) continue; // blank line
            if (!line.startsWith("{")) continue; // stderr / log line

            try {
                return JsonParser.parseString(line).getAsJsonObject();
            } catch (Exception e) {
                // Line looks like JSON but isn't — skip and try next
                continue;
            }
        }
    }

    /**
     * FIX #33 (БАГ #6 из второго аудита): Queue for notifications that arrive
     * between request() and its matching response. Without this, all session_update
     * notifications arriving during request/response are silently lost.
     */
    private final Queue<JsonObject> pendingNotifications = new ConcurrentLinkedQueue<>();

    /**
     * Drain and return all pending notifications received between request/response.
     * Called after request() returns to deliver accumulated notifications.
     */
    public List<JsonObject> drainPendingNotifications() {
        List<JsonObject> drained = new ArrayList<>();
        JsonObject n;
        while ((n = pendingNotifications.poll()) != null) {
            drained.add(n);
        }
        return drained;
    }

    /**
     * FIX #10: Read response with 30-second timeout and request-id matching.
     * If hermes acp hangs and only sends notifications (no result/error),
     * the old while-true loop would spin forever. Now we:
     *   (a) match by request id (not just result/error presence),
     *   (b) enforce a hard timeout,
     *   (c) FIX #33: buffer non-matching notifications in queue instead of discarding.
     */
    private JsonObject readResponse() throws IOException {
        long deadline = System.currentTimeMillis() + 30_000; // 30 sec timeout
        JsonObject msg;
        while ((msg = readMessage()) != null) {
            // Match by request id (nextRequestId already incremented, get() returns last assigned id)
            if (msg.has("id") && msg.get("id").getAsInt() == nextRequestId.get()) {
                if (msg.has("result") || msg.has("error")) {
                    return msg;
                }
            }
            // FIX #33: Not a matching response — buffer as pending notification
            // instead of discarding. session_update, agent_message_chunk etc.
            if (!msg.has("id") || msg.get("id").isJsonNull()) {
                pendingNotifications.add(msg);
            }

            if (System.currentTimeMillis() > deadline) {
                throw new IOException("ACP readResponse timed out after 30s");
            }
        }
        throw new EOFException("ACP connection closed before response");
    }

    @Override
    public void close() throws IOException {
        reader.close();
        writer.close();
    }
}
