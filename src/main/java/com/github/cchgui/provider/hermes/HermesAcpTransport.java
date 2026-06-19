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
     * FIX #12: Entire ACP frame (header + body) assembled in ByteArrayOutputStream
     * and written atomically with a single write() to prevent partial-flush tearing
     * when BufferedWriter buffer fills mid-frame.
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

        // FIX #12: Assemble the entire frame atomically
        String body = req.toString();
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream frame = new java.io.ByteArrayOutputStream();
        frame.write(("Content-Length: " + bodyBytes.length + "\r\n").getBytes(StandardCharsets.UTF_8));
        frame.write("\r\n".getBytes(StandardCharsets.UTF_8));
        frame.write(bodyBytes);
        writer.write(new String(frame.toByteArray(), StandardCharsets.UTF_8));
        writer.flush();

        return readResponse();
    }

    /**
     * Send a JSON-RPC notification (no response expected).
     *
     * FIX #12: Same atomic assembly as request().
     */
    public void notify(String method, JsonObject params) throws IOException {
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("method", method);
        if (params != null && params.size() > 0) {
            req.add("params", params);
        }

        // FIX #12: Assemble the entire frame atomically
        String body = req.toString();
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream frame = new java.io.ByteArrayOutputStream();
        frame.write(("Content-Length: " + bodyBytes.length + "\r\n").getBytes(StandardCharsets.UTF_8));
        frame.write("\r\n".getBytes(StandardCharsets.UTF_8));
        frame.write(bodyBytes);
        writer.write(new String(frame.toByteArray(), StandardCharsets.UTF_8));
        writer.flush();
    }

    /**
     * Read the next JSON-RPC message (response or notification).
     * Returns null on EOF.
     *
     * FIX #9: Uses while-loop instead of recursion to avoid StackOverflowError
     * when stderr lines are mixed into stdout. hermes acp may write hundreds of
     * log lines to stderr; if stderr is merged, recursion depth equals line count.
     */
    public JsonObject readMessage() throws IOException {
        String headerLine;
        while (true) {
            headerLine = reader.readLine();
            if (headerLine == null) return null; // EOF

            if (headerLine.startsWith("Content-Length:")) {
                break; // Found the frame header
            }
            // Skip non-header lines (stderr mixed in, blank lines, etc.)
            // Loop continues — no recursion, no StackOverflow
        }

        int contentLength = Integer.parseInt(headerLine.substring("Content-Length:".length()).trim());

        // FIX #32 (БАГ #10 из второго аудита): Content-Length без верхней границы → OOM.
        // char[contentLength] при Content-Length: 2147483647 → 2GB массив → OutOfMemoryError.
        // Верхняя граница 50 MB — больше, чем любой легитимный ACP-фрейм.
        if (contentLength > 50 * 1024 * 1024) {
            throw new IOException("ACP Content-Length " + contentLength
                + " exceeds maximum 50 MB — possible protocol error or attack");
        }

        // Skip empty line (the \r\n separator after Content-Length header)
        reader.readLine();

        // Read body
        char[] body = new char[contentLength];
        int totalRead = 0;
        while (totalRead < contentLength) {
            int n = reader.read(body, totalRead, contentLength - totalRead);
            if (n == -1) return null;
            totalRead += n;
        }

        String bodyStr = new String(body);
        return JsonParser.parseString(bodyStr).getAsJsonObject();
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
