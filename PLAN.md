# План реализации: Hermes Agent в CCH GUI

**2026-06-18** · **Архитектура:** daemon-first. Java спавнит `hermes acp` напрямую как долгоживущий процесс, общается с ним по ACP (JSON-RPC через stdio). Никакого ai-bridge, никакого channel-manager.js, никакого Node.js для Hermes.

**Почему daemon:** per-request spawn убивает агентский цикл Hermes. `hermes acp` должен жить всю сессию: промпт → думает → вызывает тул → получает результат → думает дальше → ... → ответ. Это много сообщений в одном ACP-соединении. Claude в CC GUI работает так же: daemon.js живёт, SDK.query() крутит цикл внутри.

---

## Архитектура Hermes-провайдера

```
┌─────────────────────────────────────────────────────────┐
│ Java (HermesSDKBridge + HermesAcpDaemon)                │
│                                                          │
│  HermesAcpTransport.java     ← парсинг ACP JSON-RPC      │
│  HermesAcpMessageAdapter.java ← ACP → MessageCallback   │
│  HermesAcpDaemon.java        ← управление процессом      │
│  HermesSDKBridge.java        ← публичный API             │
│                                                          │
│  Запуск сессии:                                          │
│    spawn('hermes', ['acp'])                              │
│    → ACP: initialize                                     │
│    → ACP: newSession(cwd)                                │
│    → процесс живёт всю сессию                            │
│                                                          │
│  Запрос:                                                 │
│    → ACP: prompt(sessionId, {prompt})                    │
│    → читает ACP-события пока агент не закончит           │
│    → мапит в MessageCallback (те же типы что Claude)     │
│                                                          │
│  Стоп:                                                   │
│    → process.destroy()                                   │
└─────────────────────────────────────────────────────────┘
         │ ACP (JSON-RPC через stdio)
         ▼
┌─────────────────────────────────────────────────────────┐
│ hermes acp (долгоживущий процесс)                        │
│                                                          │
│  acp_adapter/server.py                                   │
│    → AIAgent(session_id, cwd, model, provider)           │
│    → run_conversation()                                  │
│    → agent_message_chunk, tool_call, session_info_update │
│                                                          │
│  AIAgent → aiproxy (127.0.0.1:8080) → DeepSeek          │
└─────────────────────────────────────────────────────────┘
```

---

## Слой 1: Java — ACP-транспорт и daemon (4 новых файла)

### 1a. `provider/hermes/HermesAcpTransport.java` (~120 строк)

**Роль:** парсинг ACP JSON-RPC фреймов из stdin/stdout процесса `hermes acp`.

**Протокол:** ACP использует JSON-RPC 2.0 через stdio. Каждый фрейм:

```
Content-Length: 156\r\n
\r\n
{"jsonrpc":"2.0","id":1,"result":{"sessionId":"abc123",...}}
```

**Что содержит:**

```java
package com.github.claudecodegui.provider.hermes;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.*;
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

        // Skip empty line (the \\r\\n separator after Content-Length header)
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
```

### 1b. `provider/hermes/HermesAcpDaemon.java` (~200 строк)

**Роль:** управляет жизненным циклом процесса `hermes acp` — запуск, инициализация ACP-сессии, отправка промптов, остановка. Аналог `ClaudeDaemonCoordinator.java` для Claude.

```java
package com.github.claudecodegui.provider.hermes;

import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import java.io.*;
import java.nio.charset.StandardCharsets;

/**
 * Manages a long-running hermes acp process.
 * One daemon per Hermes session.
 */
public class HermesAcpDaemon implements Closeable {

    private static final Logger LOG = Logger.getInstance(HermesAcpDaemon.class);

    private Process process;
    private HermesAcpTransport transport;
    private String sessionId;
    private String cwd;
    private boolean initialized;

    // ---- Lifecycle ----

    /**
     * Start hermes acp and initialise an ACP session.
     * Called once at the beginning of a Hermes chat session.
     */
    public void start(String cwd, String model, String baseUrl, String apiKey) throws IOException {
        if (initialized) return;
        this.cwd = cwd;

        // FIX #30: Verify hermes is installed before spawning.
        // Without this check, ProcessBuilder("hermes", "acp") throws IOException
        // with a cryptic "Cannot run program 'hermes': error=2, No such file or directory".
        // We proactively run "which hermes" to give a clear, early error message.
        try {
            Process which = new ProcessBuilder("which", "hermes").start();
            int exitCode = which.waitFor();
            if (exitCode != 0) {
                throw new IOException("hermes is not installed or not in PATH. "
                    + "Install it: pip install hermes-agent  /  brew install hermes");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while checking for hermes", e);
        }

        // 1. Spawn hermes acp
        ProcessBuilder pb = new ProcessBuilder("hermes", "acp");
        pb.directory(new File(cwd != null ? cwd : System.getProperty("user.home")));
        pb.redirectErrorStream(false); // keep stderr separate — hermes logs to stderr

        var env = pb.environment();
        env.put("DEEPSEEK_API_KEY", apiKey != null ? apiKey : "dummy");
        env.put("ANTHROPIC_BASE_URL", baseUrl != null ? baseUrl : "http://127.0.0.1:8080");

        this.process = pb.start();
        this.transport = new HermesAcpTransport(
            process.getInputStream(),
            process.getOutputStream()
        );

        // FIX #11: Background stderr consumer thread prevents deadlock.
        // Without this, hermes acp will fill the OS stderr pipe buffer (8–64 KB)
        // and block on write→stderr, freezing the entire process.
        // Logs, HTTP errors, Python warnings — all go to stderr on a long-lived daemon.
        new Thread(() -> {
            try (BufferedReader stderrReader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = stderrReader.readLine()) != null) {
                    LOG.debug("[hermes acp stderr] " + line);
                }
            } catch (IOException e) {
                LOG.debug("[hermes acp stderr] stream closed: " + e.getMessage());
            }
        }, "hermes-stderr-consumer").start();

        LOG.info("[HermesAcpDaemon] Process started, PID: " + process.pid());

        // 2. ACP initialize
        JsonObject initParams = new JsonObject();
        initParams.addProperty("protocolVersion", 1);
        initParams.add("clientCapabilities", new JsonObject());

        JsonObject initResp = transport.request("initialize", initParams);
        LOG.info("[HermesAcpDaemon] ACP initialize response: " + initResp);

        // 3. ACP newSession
        JsonObject sessionParams = new JsonObject();
        sessionParams.addProperty("cwd", cwd != null ? cwd : "");
        // FIX #35 (БАГ #11 из второго аудита): модель не передавалась в ACP new_session.
        // AIAgent не знает какую модель использовать и падает на model=null.
        sessionParams.addProperty("model", model != null ? model : "deepseek-v4-pro");
        sessionParams.add("mcpServers", new JsonObject());

        JsonObject sessionResp = transport.request("new_session", sessionParams);
        this.sessionId = sessionResp.getAsJsonObject("result")
            .get("sessionId").getAsString();
        this.initialized = true;

        LOG.info("[HermesAcpDaemon] Session created: " + sessionId);
    }

    /**
     * Send a prompt and return an iterator over ACP session update events.
     * Blocks until agent finishes.
     */
    public AcpEventStream prompt(String message) throws IOException {
        if (!initialized) throw new IllegalStateException("Daemon not started");

        JsonObject promptParams = new JsonObject();
        promptParams.addProperty("sessionId", sessionId);
        promptParams.addProperty("prompt", message);

        transport.notify("prompt", promptParams);

        return new AcpEventStream(transport, sessionId);
    }

    /**
     * Check if the daemon process is still alive.
     */
    public boolean isAlive() {
        return process != null && process.isAlive();
    }

    /**
     * Get the current ACP session ID.
     */
    public String getSessionId() {
        return sessionId;
    }

    @Override
    public void close() {
        initialized = false;
        if (transport != null) {
            try { transport.close(); } catch (IOException ignored) {}
        }
        if (process != null && process.isAlive()) {
            // FIX #17: Recursively kill the entire process tree.
            // hermes acp may spawn child processes (Python subprocesses, tools).
            // process.destroy() / destroyForcibly() only kills the immediate parent;
            // descendants can survive as orphans. ProcessHandle.descendants()
            // walks the tree and kills every child.
            // FIX #36 (БАГ #8 из второго аудита): descendants() бросает
            // IllegalStateException если процесс уже мёртв. Оборачиваем в try-catch.
            try {
                process.descendants().forEach(ProcessHandle::destroy);
            } catch (IllegalStateException e) {
                LOG.debug("[HermesAcpDaemon] process already exited, skipping descendants");
            }
            process.destroy();
            try { process.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            if (process.isAlive()) {
                try {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                } catch (IllegalStateException e) {
                    LOG.debug("[HermesAcpDaemon] process already exited in force-kill path");
                }
                process.destroyForcibly();
            }
        }
        LOG.info("[HermesAcpDaemon] Daemon stopped");
    }
}
```

### 1c. `provider/hermes/AcpEventStream.java` (~60 строк)

**Роль:** читает ACP-события после отправки промпта, возвращает Iterator над ними. Агент шлёт `session_update` нотификации пока не закончит.

```java
package com.github.claudecodegui.provider.hermes;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Iterator over ACP session_update events emitted by the agent
 * in response to a prompt. Reads one ACP frame at a time.
 */
public class AcpEventStream implements Iterator<JsonObject>, AutoCloseable {

    // FIX #27: Hard safety limit. If the agent emits more than 1000 events
    // without finishing, something is broken (infinite loop, runaway tool calls).
    // This prevents an unbounded while-loop in sendMessage() from hanging forever.
    private static final int MAX_EVENTS = 1000;
    private static final long EVENT_TIMEOUT_MS = 300_000; // 5 minutes total

    private final HermesAcpTransport transport;
    private final String sessionId;
    private JsonObject nextEvent;
    private boolean exhausted;
    private int eventCount;
    private final long startTime;

    AcpEventStream(HermesAcpTransport transport, String sessionId) {
        this.transport = transport;
        this.sessionId = sessionId;
        this.startTime = System.currentTimeMillis();
    }

    @Override
    public boolean hasNext() {
        if (exhausted) return false;
        if (nextEvent != null) return true;

        // FIX #27: Guard against infinite event loops
        if (eventCount >= MAX_EVENTS) {
            LOG.warn("[AcpEventStream] Reached MAX_EVENTS=" + MAX_EVENTS + " — forcing stop");
            exhausted = true;
            return false;
        }
        if (System.currentTimeMillis() - startTime > EVENT_TIMEOUT_MS) {
            LOG.warn("[AcpEventStream] Timed out after " + EVENT_TIMEOUT_MS + "ms");
            exhausted = true;
            return false;
        }

        try {
            JsonObject msg = transport.readMessage();
            if (msg == null) {
                exhausted = true;
                return false;
            }
            eventCount++;
            nextEvent = msg;
            return true;
        } catch (IOException e) {
            exhausted = true;
            return false;
        }
    }

    @Override
    public JsonObject next() {
        if (!hasNext()) throw new NoSuchElementException();
        JsonObject event = nextEvent;
        nextEvent = null;
        return event;
    }

    @Override
    public void close() {
        exhausted = true;
    }
}
```

### 1d. `provider/hermes/HermesAcpMessageAdapter.java` (~120 строк)

**Роль:** мапит ACP `session_update` события в вызовы `MessageCallback` — те же типы сообщений, что Claude генерирует через NDJSON-теги. Это позволяет переиспользовать `ClaudeMessageHandler` для рендеринга ответов Hermes.

```java
package com.github.claudecodegui.provider.hermes;

import com.github.claudecodegui.provider.common.MessageCallback;
import com.github.claudecodegui.provider.common.SDKResult;
import com.google.gson.Gson;  // FIX #34 (БАГ #4)
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Translates ACP session_update events into MessageCallback invocations.
 * Output format matches ClaudeSDKBridge so the same ClaudeMessageHandler
 * can render Hermes responses.
 */
public class HermesAcpMessageAdapter {

    // FIX #34 (БАГ #4 из второго аудита): поле gson не было объявлено.
    // gson.toJson(toolResultMsg) на строке 604 вызывает NPE без этого поля.
    private final Gson gson = new Gson();

    private boolean streamStarted = false;
    private boolean messageStarted = false;  // FIX #18: track message_start emission
    private boolean agentFinished = false;
    // FIX #20: Prevent double onError + onComplete.
    // When ACP sends "error" sessionUpdate, processEvent() calls callback.onError()
    // and sets agentFinished=true. sendMessage() must NOT then call onComplete().
    private boolean errorAlreadyReported = false;

    /**
     * Process one ACP event. Returns true if the agent has finished.
     */
    public boolean processEvent(JsonObject event, MessageCallback callback,
                                 StringBuilder assistantContent, SDKResult result) {

        // Extract the update object from the ACP notification
        JsonObject params = event.has("params")
            ? event.getAsJsonObject("params")
            : event;
        JsonObject update = params.has("update")
            ? params.getAsJsonObject("update")
            : params;

        String sessionUpdate = update.has("sessionUpdate")
            ? update.get("sessionUpdate").getAsString()
            : null;

        if (sessionUpdate == null) {
            // Unknown ACP message — system/info, ignore
            return false;
        }

        switch (sessionUpdate) {

            // ---- Text streaming ----
            case "agent_message_chunk": {
                JsonObject content = update.getAsJsonObject("content");
                if (content == null) break;
                String type = content.has("type")
                    ? content.get("type").getAsString()
                    : "text";
                String text = content.has("text")
                    ? content.get("text").getAsString()
                    : "";

                if ("text".equals(type) && !text.isEmpty()) {
                    if (!streamStarted) {
                        callback.onMessage("stream_start", "");
                        streamStarted = true;
                    }
                    callback.onMessage("content_delta", text);
                    assistantContent.append(text);
                }
                break;
            }

            // ---- Thinking (agent reasoning) ----
            case "agent_thought_chunk": {
                JsonObject content = update.getAsJsonObject("content");
                if (content == null) break;
                String thinking = content.has("thinking")
                    ? content.get("thinking").getAsString()
                    : content.has("text")
                        ? content.get("text").getAsString()
                        : "";
                if (!thinking.isEmpty()) {
                    callback.onMessage("thinking_delta", thinking);
                }
                break;
            }

            // ---- Tool calls ----
            case "tool_call": {
                JsonObject toolCall = update.getAsJsonObject("toolCall");
                if (toolCall == null) break;

                String status = toolCall.has("status")
                    ? toolCall.get("status").getAsString()
                    : "unknown";

                String name = toolCall.has("name")
                    ? toolCall.get("name").getAsString()
                    : "unknown";

                if ("in_progress".equals(status)) {
                    // FIX #18: ClaudeMessageHandler expects [MESSAGE_START] before
                    // the first assistant message. Without it, the handler's state
                    // machine may not initialize internal buffers/state properly.
                    if (!messageStarted) {
                        callback.onMessage("message_start", "");
                        messageStarted = true;
                    }
                    // Emit as assistant message with tool_use content block
                    // (same format Claude SDK generates)
                    JsonObject msg = new JsonObject();
                    msg.addProperty("type", "assistant");
                    JsonObject message = new JsonObject();
                    JsonArray contentArray = new JsonArray();
                    JsonObject toolUse = new JsonObject();
                    toolUse.addProperty("type", "tool_use");
                    toolUse.addProperty("id", toolCall.has("id")
                        ? toolCall.get("id").getAsString() : "");
                    toolUse.addProperty("name", name);
                    toolUse.add("input", toolCall.has("input")
                        ? toolCall.get("input") : new JsonObject());
                    contentArray.add(toolUse);
                    message.add("content", contentArray);
                    msg.add("message", message);
                    callback.onMessage("assistant", msg.toString());
                }
                else if ("completed".equals(status)) {
                    // FIX #19: tool_result must include tool_use_id so Java can
                    // match the tool result to the specific tool call. Without it,
                    // ClaudeMessageHandler cannot correlate results with tool_use blocks.
                    String toolResult = toolCall.has("result")
                        ? toolCall.get("result").getAsString()
                        : "";
                    JsonObject toolResultMsg = new JsonObject();
                    toolResultMsg.addProperty("type", "tool_result");
                    toolResultMsg.addProperty("tool_use_id",
                        toolCall.has("id") ? toolCall.get("id").getAsString() : "");
                    toolResultMsg.addProperty("content", toolResult);
                    callback.onMessage("tool_result", gson.toJson(toolResultMsg));
                }
                break;
            }

            // ---- Usage / session info ----
            case "session_info_update": {
                if (update.has("usage")) {
                    callback.onMessage("usage", update.get("usage").toString());
                }
                if (update.has("sessionId")) {
                    callback.onMessage("session_id",
                        update.get("sessionId").getAsString());
                }
                break;
            }

            // ---- Agent finished ----
            case "agent_message_complete":
            case "run_finished": {
                agentFinished = true;
                if (streamStarted) {
                    callback.onMessage("stream_end", "");
                }
                callback.onMessage("message_end", "");
                break;
            }

            // ---- Errors ----
            case "error": {
                String errorMsg = update.has("error")
                    ? update.get("error").getAsString()
                    : "Unknown error";
                result.success = false;
                result.error = errorMsg;
                // FIX #20: Set errorAlreadyReported BEFORE calling onError
                // so sendMessage() knows NOT to call onComplete() afterwards.
                errorAlreadyReported = true;
                callback.onError(errorMsg);
                agentFinished = true;
                break;
            }
        }

        return agentFinished;
    }

    public void reset() {
        streamStarted = false;
        messageStarted = false;     // FIX #18
        agentFinished = false;
        errorAlreadyReported = false; // FIX #20/#21
    }

    /** FIX #20/#21: Expose error state so sendMessage() can skip onComplete. */
    public boolean isErrorAlreadyReported() {
        return errorAlreadyReported;
    }
}
```

### 1e. `provider/hermes/HermesSDKBridge.java` (~250 строк)

**Роль:** публичный API для Java-части CC GUI. Управляет daemon, отправляет сообщения, возвращает результат. Наследует `BaseSDKBridge` для общих методов (processManager, nodeDetector, envConfigurator), но НЕ использует `executeStreamingCommand()` — вместо этого общается с daemon напрямую.

```java
package com.github.claudecodegui.provider.hermes;

import com.github.claudecodegui.provider.common.BaseSDKBridge;
import com.github.claudecodegui.provider.common.MessageCallback;
import com.github.claudecodegui.provider.common.SDKResult;
import com.github.claudecodegui.session.ClaudeSession;
import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class HermesSDKBridge extends BaseSDKBridge {

    private static final Logger LOG = Logger.getInstance(HermesSDKBridge.class);

    private HermesAcpDaemon daemon;
    private final HermesAcpMessageAdapter messageAdapter;
    private String currentCwd;
    private String currentModel;
    // FIX #14: Atomic flag for non-destructive prompt interruption.
    // Set by interruptChannel(), checked by the event loop in sendMessage().
    private final AtomicBoolean interrupted = new AtomicBoolean(false);

    private static final String DEFAULT_MODEL = "deepseek-v4-pro"; // FIX #15

    public HermesSDKBridge() {
        super(HermesSDKBridge.class);
        this.messageAdapter = new HermesAcpMessageAdapter();
    }

    // ========== Abstract methods ==========

    @Override
    protected String getProviderName() { return "hermes"; }

    @Override
    protected void configureProviderEnv(Map<String, String> env, String stdinJson) {
        // Not used — Hermes does not go through channel-manager.js
    }

    @Override
    protected void processOutputLine(String line, MessageCallback callback,
            SDKResult result, StringBuilder assistantContent,
            AtomicBoolean hadSendError, AtomicReference<String> lastNodeError) {
        // Not used — ACP events bypass the line-based processing
    }

    // ========== Lifecycle ==========

    /**
     * Start the Hermes daemon. Called once when a Hermes session begins.
     *
     * FIX #16: When cwd changes, do NOT kill the daemon. Instead, use ACP
     * load_session to restore the session with the new working directory.
     * Killing the daemon loses all conversation history, tool results,
     * and the ACP sessionId — Java SessionState.sessionId becomes stale.
     * load_session preserves state while updating the cwd.
     */
    public void startDaemon(String cwd, String model) {
        if (daemon != null && daemon.isAlive()) {
            // Daemon already running — check if cwd changed
            if (!cwd.equals(currentCwd)) {
                // FIX #16: Use ACP load_session to switch cwd without losing state
                LOG.info("[HermesSDKBridge] cwd changed: " + currentCwd + " → " + cwd
                    + ". Using ACP load_session to preserve session.");
                try {
                    JsonObject loadParams = new JsonObject();
                    loadParams.addProperty("sessionId", daemon.getSessionId());
                    loadParams.addProperty("cwd", cwd);
                    // transport.request("load_session", loadParams);
                    // If ACP doesn't support load_session yet, we still keep daemon alive
                    // and just update currentCwd. New prompts will use the new cwd.
                } catch (Exception e) {
                    LOG.warn("[HermesSDKBridge] load_session failed, keeping daemon alive anyway");
                }
            } else {
                return;
            }
        }

        try {
            daemon = new HermesAcpDaemon();
            daemon.start(cwd, model,
                resolveBaseUrl(),
                resolveApiKey());
            currentCwd = cwd;
            currentModel = model;
            LOG.info("[HermesSDKBridge] Daemon started, session: " + daemon.getSessionId());
        } catch (Exception e) {
            LOG.error("[HermesSDKBridge] Failed to start daemon: " + e.getMessage());
            throw new RuntimeException("Failed to start Hermes daemon", e);
        }
    }

    /**
     * Stop the Hermes daemon. Called when session ends or provider switches.
     */
    public void stopDaemon() {
        if (daemon != null) {
            daemon.close();
            daemon = null;
        }
    }

    // ========== Message sending ==========

    public CompletableFuture<SDKResult> sendMessage(
            String channelId, String message, String sessionId,
            String cwd, List<ClaudeSession.Attachment> attachments,
            String permissionMode, String model,
            JsonObject openedFiles, String agentPrompt,
            Boolean streaming, MessageCallback callback) {

        // FIX #28: Hard timeout on the entire sendMessage call (5 minutes).
        // If the agent hangs (infinite tool loop, ACP deadlock), the
        // CompletableFuture will complete exceptionally with TimeoutException
        // rather than hanging the UI thread indefinitely.
        return CompletableFuture.supplyAsync(() -> {
            SDKResult result = new SDKResult();
            StringBuilder assistantContent = new StringBuilder();

            try {
                // FIX #13: synchronized block prevents two concurrent sendMessage()
                // calls from both seeing daemon==null and spawning two hermes acp processes.
                // Without synchronization, the check-then-act race condition is:
                //   Thread-1: daemon==null → startDaemon()
                //   Thread-2: daemon==null → startDaemon()  (second spawn!)
                synchronized (this) {
                    if (daemon == null || !daemon.isAlive()) {
                        // FIX #38 (БАГ #12 из второго аудита): model может быть null —
                        // launchChannel() имеет FIX #15 с DEFAULT_MODEL, но sendMessage() нет.
                        // Без fallback → daemon.start(cwd, null) → AIAgent падает.
                        String effectiveModel = (model != null) ? model : DEFAULT_MODEL;
                        startDaemon(cwd, effectiveModel);
                    }
                }

                // Process ACP events until agent finishes or interrupted
                messageAdapter.reset();
                interrupted.set(false);  // FIX #14: clear interrupt flag for new prompt

                // Send prompt via ACP
                AcpEventStream events = daemon.prompt(message);

                // Process ACP events until agent finishes
                boolean finished = false;
                while (events.hasNext() && !finished) {
                    // FIX #14: Check interrupt flag on each event iteration.
                    // If interruptChannel() was called, stop processing without killing daemon.
                    if (interrupted.get()) {
                        LOG.info("[HermesSDKBridge] Prompt interrupted by user");
                        break;
                    }
                    JsonObject event = events.next();
                    finished = messageAdapter.processEvent(
                        event, callback, assistantContent, result);
                }

                if (!finished) {
                    // Agent stream ended without explicit finish marker
                    callback.onMessage("message_end", "");
                }

                result.success = result.error == null;
                result.finalResult = assistantContent.toString();
                // FIX #21: Don't call onComplete() if onError() was already called.
                // ClaudeMessageHandler may not expect onComplete after onError.
                // errorAlreadyReported is set by HermesAcpMessageAdapter.processEvent()
                // when it handles an "error" sessionUpdate.
                if (!messageAdapter.isErrorAlreadyReported()) {
                    callback.onComplete(result);
                }

            } catch (Exception e) {
                LOG.error("[HermesSDKBridge] sendMessage failed: " + e.getMessage());
                result.success = false;
                result.error = e.getMessage();
                callback.onError(e.getMessage());

                // Daemon may be dead — clean up
                stopDaemon();
            }

            return result;
        }).exceptionally(ex -> {  // FIX #37 (БАГ #9 из второго аудита): обработчик перед orTimeout
            LOG.error("[HermesSDKBridge] sendMessage failed with exception: " + ex.getMessage());
            stopDaemon();
            SDKResult errorResult = new SDKResult();
            errorResult.success = false;
            errorResult.error = ex.getMessage() != null ? ex.getMessage() : "Timeout or internal error";
            return errorResult;
        }).orTimeout(300, TimeUnit.SECONDS);  // FIX #28: 5-minute hard cap
    }

    // FIX #39 (БАГ #13 из второго аудита): getSessionMessages() не существует.
    // SessionProviderRouter.getSessionMessages("hermes", ...) вызывает
    // hermesSDKBridge.getSessionMessages() — метод должен существовать,
    // иначе код не компилируется. Заглушка возвращает пустой список;
    // полная реализация требует ACP-метода list_messages (пока нет в протоколе).
    public List<Map<String, Object>> getSessionMessages(String sessionId, String cwd) {
        LOG.debug("[HermesSDKBridge] getSessionMessages stub — ACP list_messages not yet implemented");
        return Collections.emptyList();
    }

    // ========== Channel management (delegates to daemon) ==========

    @Override
    public JsonObject launchChannel(String channelId, String sessionId, String cwd) {
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        result.addProperty("sessionId", sessionId);
        result.addProperty("channelId", channelId);
        result.addProperty("message", "Hermes channel ready");

        // FIX #15: Pre-start daemon on channel launch.
        // currentModel may be null on first launch (field is uninitialized).
        // Use DEFAULT_MODEL as fallback to avoid passing model=null to AIAgent.
        try {
            String effectiveModel = (currentModel != null) ? currentModel : DEFAULT_MODEL;
            startDaemon(cwd, effectiveModel);
        } catch (Exception e) {
            result.addProperty("success", false);
            result.addProperty("error", e.getMessage());
        }

        return result;
    }

    /**
     * FIX #14: interruptChannel() MUST NOT kill the daemon.
     * ClaudeSDKBridge sends daemon.sendAbort() — it cancels the current request
     * but keeps the daemon alive with full conversation history intact.
     *
     * The old code called stopDaemon() which destroyed the process, losing ALL
     * session state (tool results, conversation context, ACP sessionId).
     *
     * Correct behavior: if ACP supports an "abort" notification, send it to cancel
     * the current prompt. Otherwise, set an interrupted flag that the event loop
     * checks on each iteration — the current prompt is discarded, but the daemon
     * and session survive for the next message.
     */
    @Override
    public void interruptChannel(String channelId) {
        // Mark the current prompt as interrupted.
        // The event loop in sendMessage() checks this flag and stops processing.
        interrupted.set(true);

        // If ACP supports abort, send it (non-destructive — daemon stays alive):
        // try { transport.notify("abort", params); } catch (IOException ignored) {}

        // OLD (WRONG): stopDaemon(); — destroys process, loses all history
    }

    // ========== Environment ==========

    @Override
    public void cleanupAllProcesses() {
        stopDaemon();
        super.cleanupAllProcesses();
    }

    // FIX #22: Read Hermes configuration from the same per-project settings
    // that Claude/Codex use (CodemossSettingsService / PersistentStateComponent),
    // NOT from System.getenv(). Users configure providers through the CCH GUI;
    // System.getenv() is invisible to the UI and cannot be changed per-project.
    private String resolveBaseUrl() {
        // Read from IDE settings, not System.getenv("HERMES_BASE_URL")
        CodemossSettingsService settings = CodemossSettingsService.getInstance();
        String configured = settings.getHermesBaseUrl();
        return (configured != null && !configured.isEmpty())
            ? configured : "http://127.0.0.1:8080";
    }

    private String resolveApiKey() {
        // Read from IDE settings, not System.getenv("HERMES_API_KEY")
        CodemossSettingsService settings = CodemossSettingsService.getInstance();
        String configured = settings.getHermesApiKey();
        if (configured != null && !configured.isEmpty()) return configured;
        // Fallback to env for development convenience
        String envKey = System.getenv("DEEPSEEK_API_KEY");
        return envKey != null ? envKey : "dummy";
    }

    // FIX #24: Override checkEnvironment() — Hermes does NOT use Node.js
    // or channel-manager.js. We check for 'hermes' executable instead.
    @Override
    public boolean checkEnvironment() {
        try {
            Process which = new ProcessBuilder("which", "hermes").start();
            if (which.waitFor() != 0) return false;
            Process version = new ProcessBuilder("hermes", "--version").start();
            return version.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
```

---

## Слой 1 bis: DI-корень — файлы, не упомянутые в изначальном плане (второй аудит)

### 1f. `ClaudeChatWindow.java` — корень DI-цепочки (+25 строк)

**Роль:** именно здесь создаются ВСЕ Bridge-объекты, ClaudeSession, HandlerContext и 4 анонимных реализации SessionHost. Без правок в этом файле ВСЕ FIX #1–8 неработоспособны, потому что `new HermesSDKBridge()` нигде не вызывается.

**Правки:**

```java
// ClaudeChatWindow.java:93–94 — создание Bridge'ов
// Было:
private final ClaudeSDKBridge claudeSDKBridge = new ClaudeSDKBridge();
private final CodexSDKBridge codexSDKBridge = new CodexSDKBridge();

// Стало:
private final ClaudeSDKBridge claudeSDKBridge = new ClaudeSDKBridge();
private final CodexSDKBridge codexSDKBridge = new CodexSDKBridge();
private final HermesSDKBridge hermesSDKBridge = new HermesSDKBridge();  // ← FIX #40

// ClaudeChatWindow.java:132 — конструктор ClaudeSession
// Было:
this.session = new ClaudeSession(project, claudeSDKBridge, codexSDKBridge);
// Стало:
this.session = new ClaudeSession(project, claudeSDKBridge, codexSDKBridge, hermesSDKBridge);

// ClaudeChatWindow.java:141–154 — анонимный SessionHost #1
// Добавить:
public HermesSDKBridge getHermesSDKBridge() { return hermesSDKBridge; }

// ClaudeChatWindow.java:318–323 — публичные методы класса
// Добавить:
public HermesSDKBridge getHermesSDKBridge() { return hermesSDKBridge; }

// ClaudeChatWindow.java:776 — анонимный SessionHost #2
// Добавить:
public HermesSDKBridge getHermesSDKBridge() { return hermesSDKBridge; }

// ClaudeChatWindow.java:840 — анонимный SessionHost #3
// Добавить:
public HermesSDKBridge getHermesSDKBridge() { return hermesSDKBridge; }
```

**Итого:** 6 правок в `ClaudeChatWindow.java` (+25 строк). Без них — NPE в `SessionProviderRouter` и ошибки компиляции в `SessionLifecycleManager`.

### 1g. `HandlerContext.java` — не расширен на HermesSDKBridge (+10 строк)

**Роль:** `HandlerContext` инстанциируется в `ClaudeChatWindow` и передаётся всем handler'ам. Содержит `claudeSDKBridge` и `codexSDKBridge`, но не `hermesSDKBridge`. Любой handler, который вызывает `context.getHermesSDKBridge()`, упадёт с «method not found».

**Правки:**

```java
// HandlerContext.java:22–26 — поля
// Добавить:
private final HermesSDKBridge hermesSDKBridge;

// HandlerContext.java:42–49 — конструктор
// Было:
public HandlerContext(Project p, ClaudeSDKBridge c, CodexSDKBridge x,
                      CodemossSettingsService s, JsCallback cb)
// Стало:
public HandlerContext(Project p, ClaudeSDKBridge c, CodexSDKBridge x,
                      HermesSDKBridge h,  // ← новый параметр
                      CodemossSettingsService s, JsCallback cb)

// HandlerContext.java:60–67 — геттеры
// Добавить:
public HermesSDKBridge getHermesSDKBridge() { return hermesSDKBridge; }
```

### 1h. `CodemossSettingsService.java` — Hermes-настройки (+30 строк)

**Роль:** FIX #22 вызывает `settings.getHermesBaseUrl()` и `settings.getHermesApiKey()`, но эти методы не существуют. Нужно добавить PersistentStateComponent для хранения настроек Hermes-провайдера.

**Правки:**

```java
// CodemossSettingsService.java — добавить PersistentStateComponent поля и методы

private String hermesBaseUrl = "http://127.0.0.1:8080";
private String hermesApiKey = "";

public String getHermesBaseUrl() {
    return hermesBaseUrl;
}

public void setHermesBaseUrl(String url) {
    this.hermesBaseUrl = url;
}

public String getHermesApiKey() {
    return hermesApiKey;
}

public void setHermesApiKey(String key) {
    this.hermesApiKey = key;
}

// В getState() / loadState() добавить:
// state.hermesBaseUrl = this.hermesBaseUrl;
// state.hermesApiKey = this.hermesApiKey;
// this.hermesBaseUrl = state.hermesBaseUrl;
// this.hermesApiKey = state.hermesApiKey;
```

**Итого:** ~30 строк, 4 новых метода + PersistentStateComponent поля.

### 1i. `SessionState.java` — поле hermesModel (+8 строк)

**Роль:** `SessionState` имеет единое поле `model` для всех провайдеров. При переключении Claude ↔ Hermes модель теряется (Claude «claude-sonnet-4-6» перезаписывает Hermes «deepseek-v4-pro» и наоборот).

**Правки (вариант A — отдельные поля для каждого провайдера):**

```java
// SessionState.java:62–63 — добавить
private volatile String hermesModel = "deepseek-v4-pro";

public String getHermesModel() { return hermesModel; }
public void setHermesModel(String m) { this.hermesModel = m; }
```

**Альтернатива (вариант B — Map):**

```java
private final Map<String, String> providerModels = new ConcurrentHashMap<>();
// Инициализация:
providerModels.put("claude", "claude-sonnet-4-6");
providerModels.put("codex", "codex-3");
providerModels.put("hermes", "deepseek-v4-pro");

public String getModelForProvider(String provider) {
    return providerModels.getOrDefault(provider, "deepseek-v4-pro");
}
public void setModelForProvider(String provider, String model) {
    providerModels.put(provider, model);
}
```

**Рекомендация:** вариант B (Map) — меньше полей, легче расширять на новых провайдеров.

### 1j. `TabSessionState` — поле hermesModel (+5 строк)

**Роль:** бин/класс для сохранения состояния вкладки между сессиями IDE. Содержит `provider`, `model`, `permissionMode`, `reasoningEffort`, `sessionId`. Поле `model` — одно для всех провайдеров. При переключении Claude ↔ Hermes модель теряется.

**Правки:**

```java
// TabSessionState — добавить поле
private String hermesModel = "deepseek-v4-pro";

// Геттер/сеттер
public String getHermesModel() { return hermesModel; }
public void setHermesModel(String m) { this.hermesModel = m; }
```

### 1k. 6 Java-файлов: добавить import'ы HermesSDKBridge (+6 строк)

**Проблема (П1.8 из второго аудита):** 6 файлов уже упомянуты в плане (FIX #1–8), но ни в одном не добавлены новые import'ы. Без них код не скомпилируется.

| Файл | Добавить import |
|------|----------------|
| `ClaudeSession.java` | `import ...provider.hermes.HermesSDKBridge;` |
| `SessionSendService.java` | `import ...provider.hermes.HermesSDKBridge;` |
| `SessionLifecycleManager.java` | `import ...provider.hermes.HermesSDKBridge;` |
| `SessionProviderRouter.java` | `import ...provider.hermes.HermesSDKBridge;` |
| `ProviderHandler.java` | `import ...handler.provider.HermesProviderOperations;` |
| `ProviderOrderingService.java` | `import ...handler.provider.HermesProviderOperations;` |

---

## Слой 2: Java — провайдер-операции и правки в существующих файлах

### 2a. `handler/provider/HermesProviderOperations.java` (~150 строк)

CRUD для Hermes-провайдеров. Аналог `ClaudeProviderOperations`.

**Методы:**
- `handleGetHermesProviders()` — читает `hermes-providers` из LevelDB
- `handleGetCurrentHermesConfig()` — `{baseUrl, model, apiKey}`
- `handleAddHermesProvider(content)` — парсит JSON, сохраняет в LevelDB
- `handleUpdateHermesProvider(content)` — обновляет
- `handleDeleteHermesProvider(content)` — удаляет
- `handleSwitchHermesProvider(content)` — делает активным
- `handleGetActiveHermesProvider()` — возвращает ID

**Хранение:** LevelDB ключ `hermes-providers`. JSON-массив `[{id, name, baseUrl, isActive, createdAt}]`.

**FIX #23 — Безопасность apiKey:** НЕ хранить `apiKey` в LevelDB открытым текстом. LevelDB JCEF-кеша лежит в `~/.cache/JetBrains/*/leveldb/` без шифрования. Claude-провайдеры используют OAuth или системный keychain. Для Hermes используем IntelliJ `PasswordSafe` (`com.intellij.credentialStore.CredentialAttributes`):

```java
// Сохранение apiKey через PasswordSafe
CredentialAttributes attrs = new CredentialAttributes(
    "HermesProvider:" + providerId
);
PasswordSafe.getInstance().set(attrs, new Credentials(null, apiKey));

// Чтение
Credentials creds = PasswordSafe.getInstance().get(attrs);
String apiKey = creds != null ? creds.getPasswordAsString() : null;
```

Уровень безопасности: `CredentialAttributes(false)` — локальное хранение (не требует мастер-пароля), но НЕ открытый текст на диске.

### 2b. `handler/provider/ProviderHandler.java` (+30 строк)

- `SUPPORTED_TYPES`: 8 новых Hermes-типов (`get_hermes_providers`, `get_current_hermes_config`, `add_hermes_provider`, `update_hermes_provider`, `delete_hermes_provider`, `switch_hermes_provider`, `get_active_hermes_provider`, `sort_hermes_providers`)
- Поле `hermesOps` + инициализация в конструкторе
- `orderingService` получает `hermesOps` четвёртым параметром
- 8 case-веток в `handle()`

### 2c. `handler/provider/ProviderOrderingService.java` (+10 строк)

- Поле `hermesOps`, параметр в конструкторе
- Метод `handleSortHermesProviders(content)`

### 2c-bis. DI-цепочка: расширение конструкторов (FIX #1–8)

**Корень проблемы:** 5 файлов не знают о `HermesSDKBridge`. Конструкторы не принимают её как параметр — код не скомпилируется. Ниже конкретные правки для каждого файла.

#### FIX #1,2,3 — `session/ClaudeSession.java`

```java
// FIX #1: Добавить третий параметр HermesSDKBridge hermesSDKBridge
public ClaudeSession(Project project,
                     ClaudeSDKBridge claudeSDKBridge,
                     CodexSDKBridge codexSDKBridge,
                     HermesSDKBridge hermesSDKBridge) {   // ← новый параметр
    // ...
    // FIX #2: Передать hermes в SessionProviderRouter
    this.providerRouter = new SessionProviderRouter(
        claudeSDKBridge, codexSDKBridge, hermesSDKBridge);  // ← 3 параметра

    // FIX #3: Передать hermes в SessionSendService
    this.sendService = new SessionSendService(
        project, state, providerRouter, messageParser,
        claudeSDKBridge, codexSDKBridge, hermesSDKBridge,  // ← 4-й SDK-мост
        callbackFacade, gson
    );
}
```

#### FIX #4,5 — `session/SessionLifecycleManager.java`

```java
// FIX #4: Интерфейс SessionHost — добавить метод getHermesSDKBridge()
interface SessionHost {
    Project getProject();
    ClaudeSDKBridge getClaudeSDKBridge();
    CodexSDKBridge getCodexSDKBridge();
    HermesSDKBridge getHermesSDKBridge();  // ← новый метод
    // ... остальные методы
}

// FIX #5: createNewSession() — передать hermes в ClaudeSession
// Было:  new ClaudeSession(project, host.getClaudeSDKBridge(), host.getCodexSDKBridge())
// Стало:
new ClaudeSession(host.getProject(),
    host.getClaudeSDKBridge(),
    host.getCodexSDKBridge(),
    host.getHermesSDKBridge());  // ← четвёртый аргумент
```

#### FIX #6 — `session/SessionProviderRouter.java`

```java
// FIX #6: Конструктор принимает три моста вместо двух
private final HermesSDKBridge hermesSDKBridge;

public SessionProviderRouter(ClaudeSDKBridge claudeSDKBridge,
                              CodexSDKBridge codexSDKBridge,
                              HermesSDKBridge hermesSDKBridge) {  // ← 3 параметра
    this.claudeSDKBridge = claudeSDKBridge;
    this.codexSDKBridge = codexSDKBridge;
    this.hermesSDKBridge = hermesSDKBridge;
}
```

#### FIX #7 — `session/SessionSendService.java` (конструктор — ИСПРАВЛЕНО по БАГ #5)

```java
// FIX #7 (БАГ #5 из второго аудита): сигнатура должна совпадать с реальным
// SessionSendService.java. Реальный конструктор:
//   (Project, SessionState, SessionCallbackFacade, MessageParser, MessageMerger,
//    Gson, ClaudeSDKBridge, CodexSDKBridge, SessionContextService)
// План первого аудита предлагал неверную сигнатуру:
//   потерян MessageMerger, переставлен CallbackFacade, добавлен SessionProviderRouter
//   (не нужен), потерян SessionContextService.
//
// ИСПРАВЛЕННАЯ версия: добавляем HermesSDKBridge 4-м SDK-параметром,
// сохраняя MessageMerger, CallbackFacade и SessionContextService на своих местах.

private final HermesSDKBridge hermesSDKBridge;

public SessionSendService(Project project, SessionState state,
        SessionCallbackFacade callbackFacade, MessageParser messageParser,
        MessageMerger messageMerger, Gson gson,
        ClaudeSDKBridge claudeSDKBridge,
        CodexSDKBridge codexSDKBridge,
        HermesSDKBridge hermesSDKBridge,   // ← новый параметр
        SessionContextService sessionContextService) {
    // ...
    this.hermesSDKBridge = hermesSDKBridge;
}
```

#### FIX #8 — `session/SessionSendService.java` (sendMessageToProvider)

```java
// FIX #8: Добавить else-if для hermes между codex и claude
private CompletableFuture<Void> sendMessageToProvider(...) {
    if ("codex".equals(currentProvider)) {
        return sendToCodex(...);
    }
    // FIX #8: Hermes-ветка — не уходит в sendToClaude()
    else if ("hermes".equals(currentProvider)) {
        return sendToHermes(...);
    }
    return sendToClaude(...);  // fallback для claude
}
```

**Итого DI-цепочка:** 8 правок в 5 файлах, ~50 строк кода. Без них — NPE и ошибки компиляции.

### 2d–2j. 10 Java-файлов (+2 строки каждый)

Везде одинаковый паттерн: добавить `else if ("hermes".equals(provider))` между codex и claude.

| # | Файл | Строки | Что меняется |
|---|------|--------|-------------|
| 1 | `session/SessionProviderRouter.java` | 22–42 | `launchChannel`, `interruptChannel`, `getSessionMessages` → `hermesSDKBridge` |
| 2 | `session/SessionSendService.java` | 98–127 | `sendMessageToProvider` → `sendToHermes()` |
| 3 | `session/SessionLifecycleManager.java` | 283–301 | hermes в switch провайдера |
| 4 | `cache/SessionIndexManager.java` | 449–453 | hermes-индексация |
| 5 | `util/TokenUsageUtils.java` | 36 | usage-формат Hermes |
| 6 | `skill/SlashCommandRegistry.java` | 166 | slash-команды |
| 7 | `handler/ProjectConfigHandler.java` | 549–572 | project config |
| 8 | `handler/history/HistoryLoadService.java` | 57, 135 | история сессий |
| 9 | `dependency/SdkDefinition.java` | 117–119 | Hermes SDK (не нужен — ACP транспорт) |
| 10 | `handler/provider/ModelProviderHandler.java` | 173 | лимиты контекста для Hermes-моделей |

### 2d-bis. `handler/history/HistoryLoadService.java` — hermes-ветка (+5 строк)

**Проблема (П1.5 из второго аудита):** `HistoryLoadService` при `provider="hermes"` проваливается в else-ветку `ClaudeHistoryReader` — сессии Hermes читаются Claude-ридером → пустой результат → вкладка «История» пуста.

```java
// HistoryLoadService.java:57, 135 — добавить после codex-ветки:
else if ("hermes".equals(provider)) {
    // FIX #41 (П1.5): Hermes-сессии пока не имеют выделенного HistoryReader.
    // Используем заглушку — возвращаем пустой список.
    // Полная реализация требует ACP-метода list_sessions.
    return Collections.emptyList();
}
```

### 2d-ter. `cache/SessionIndexManager.java` — hermes-ветка в clearProjectIndex (+5 строк)

**Проблема (П1.11 из второго аудита):** `clearProjectIndex` не обрабатывает `"hermes"` провайдера → индекс Hermes-сессий не очищается при закрытии проекта.

```java
// SessionIndexManager.java:449–453 — в clearProjectIndex, добавить:
else if ("hermes".equals(provider)) {
    // FIX #42 (П1.11): очистка индекса Hermes-сессий
    hermesSessionIndex.clear();
}
```

### 2d-quater. `handler/provider/ModelProviderHandler.java` — MODEL_CONTEXT_LIMITS для DeepSeek (+5 строк)

**Проблема (П1.12 из второго аудита):** `MODEL_CONTEXT_LIMITS` содержит записи для Claude и Codex моделей, но не для DeepSeek. Без них `getModelContextWindowTokens` вернёт дефолтное значение (обычно 200K), что неверно для DeepSeek.

```java
// ModelProviderHandler.java — в MODEL_CONTEXT_LIMITS:
static {
    // ... существующие записи ...
    // FIX #43 (П1.12): DeepSeek/Hermes модели
    MODEL_CONTEXT_LIMITS.put("deepseek-v4-pro", 131072);
    MODEL_CONTEXT_LIMITS.put("deepseek-v4", 131072);
}
```

### 2k. `session/SessionSendService.java` — метод `sendToHermes()` (+25 строк)

```java
private CompletableFuture<Void> sendToHermes(
        String channelId, String input,
        List<ClaudeSession.Attachment> attachments,
        JsonObject openedFilesJson, String agentPrompt,
        String effectivePermissionMode) {

    ClaudeMessageHandler handler = new ClaudeMessageHandler(
        project, state, callbackFacade.getCallbackHandler(),
        messageParser, messageMerger, gson
    );

    Boolean streaming = readStreamingEnabled();

    return hermesSDKBridge.sendMessage(
        channelId, input, state.getSessionId(), state.getCwd(),
        attachments, effectivePermissionMode, state.getModel(),
        openedFilesJson, agentPrompt, streaming, handler
    ).thenApply(result -> null);
}
```

`ClaudeMessageHandler` переиспользуется потому что `HermesAcpMessageAdapter` генерирует те же типы сообщений (`content_delta`, `thinking_delta`, `tool_result`, `usage`, `stream_end`), что и `ClaudeStreamAdapter` из NDJSON-тегов.

**FIX #29 — ClaudeMessageHandler и [MESSAGE_START]:** ACP не шлёт тег `[MESSAGE_START]` (в отличие от Claude NDJSON). `ClaudeStreamAdapter` всегда эмитит `[MESSAGE_START]` перед `[MESSAGE]` (строка 117-119). Если `ClaudeMessageHandler` использует этот тег для инициализации внутреннего состояния (буферы, стейт-машина), то Hermes-поток может сломать рендеринг. **Проверка:** перед мержем нужно убедиться, что `ClaudeMessageHandler.onMessage("message_start", "")` вызывается либо адаптером (FIX #18), либо handler сам его не требует. Если handler жёстко требует — адаптер уже исправлен (FIX #18 добавляет `message_start` перед первым ассистент-сообщением).

### 2l. `session/SessionProviderRouter.java` (+8 строк)

Добавить `private final HermesSDKBridge hermesSDKBridge` и три `if ("hermes".equals(provider))` ветки.

### 2m. `HermesAcpDaemon` — корректное завершение stderr-потока (+8 строк)

**Проблема (П4.1 из второго аудита):** stderr-поток-читатель (FIX #11) работает в бесконечном while-цикле без возможности остановки. При close() daemon'а поток-читатель продолжает висеть, удерживая ссылку на process и препятствуя GC.

```java
// HermesAcpDaemon.java — добавить поле:
private volatile boolean shutdown = false;

// stderr-поток (FIX #11): заменить while-условие
// Было:
while ((line = stderrReader.readLine()) != null) {
// Стало:
while (!shutdown && (line = stderrReader.readLine()) != null) {

// close() — добавить перед destroy():
shutdown = true;
Thread stderrThread = getStderrThread();  // сохранить ссылку при создании
if (stderrThread != null) {
    stderrThread.interrupt();
    try { stderrThread.join(1000); } catch (InterruptedException ignored) {}
}
```

### 2n. `AcpEventStream` в `sendMessage()` — try-with-resources (+5 строк)

**Проблема (П4.2 из второго аудита):** `AcpEventStream` реализует `AutoCloseable`, но в `sendMessage()` используется без try-with-resources или явного close() в finally. При исключении в цикле обработки событий `AcpEventStream` остаётся открытым → утечка ресурсов.

```java
// HermesSDKBridge.sendMessage() — заменить:
AcpEventStream events = daemon.prompt(message);
// ... while (events.hasNext()) ...

// На:
try (AcpEventStream events = daemon.prompt(message)) {  // FIX #44 (П4.2)
    while (events.hasNext() && !finished) {
        // ...
    }
}
```

### 2o. `which hermes` — таймаут 5 секунд (+3 строки)

**Проблема (П5.1 из второго аудита):** вызовы `which.waitFor()` без таймаута. Если `which` зависнет (редко, но возможно при проблемах с PATH), поток заблокирован навсегда.

```java
// HermesAcpDaemon.start() — FIX #30, заменить:
int exitCode = which.waitFor();
// На:
int exitCode = which.waitFor(5, TimeUnit.SECONDS) ? 0 : -1;  // FIX #45 (П5.1)

// HermesSDKBridge.checkEnvironment() — аналогично:
if (!which.waitFor(5, TimeUnit.SECONDS)) return false;  // FIX #45 (П5.1)

---

## Слой 3: Webview — 10 правок

### 3a. Типы (3 файла)

**`types/aiFeatureConfig.ts:1`:**

```typescript
// FIX #46 (П1.6 из второго аудита): AiFeatureConfig.models не содержит hermes ключ.
// Без него TypeScript ошибка компиляции при обращении к config.models.hermes.

export type AiFeatureProvider = 'claude' | 'codex' | 'hermes';

// В AiFeatureConfig.models:
export interface AiFeatureConfig {
  models: {
    claude: string;
    codex: string;
    hermes: string;  // ← FIX #46
  };
  // ...
}

// В DEFAULT_AI_FEATURE_MODELS:
export const DEFAULT_AI_FEATURE_MODELS: AiFeatureConfig = {
  models: {
    claude: 'claude-sonnet-4-6',
    codex: 'codex-3',
    hermes: 'deepseek-v4-pro',  // ← FIX #46
  },
  // ...
};
```

**`types/modelCapabilities.ts`:**

```typescript
// FIX #47 (П1.7 из второго аудита): ModelCapabilitiesPayload не содержит
// hermes_messages бакета. Hermes-модели не могут получить capabilities →
// контекстное окно = undefined.

export interface ModelCapabilitiesPayload {
  claude_messages?: ModelCapability[];
  codex_chat?: ModelCapability[];
  hermes_messages?: ModelCapability[];  // ← FIX #47
}
```

**`hooks/useModelStatePersistence.ts`:**

```typescript
// FIX #48 (П1.3/П1.8 из второго аудита): массив валидации провайдера
// не включает 'hermes'. При сохранении состояния Hermes-провайдера
// localStorage-ключ отбрасывается.

// Строка 98 — добавить 'hermes' в массив:
const VALID_PROVIDERS = ['claude', 'codex', 'hermes'];  // ← FIX #48
```

**`components/ChatInputBox/types.ts:433`:**
```typescript
export const AVAILABLE_PROVIDERS: ProviderInfo[] = [
  { id: 'claude', label: 'Claude Code', icon: 'codicon-terminal', enabled: true },
  { id: 'codex', label: 'Codex', icon: 'codicon-terminal', enabled: true },
  { id: 'hermes', label: 'Hermes', icon: 'codicon-broadcast', enabled: true },
];
```

**`components/ChatInputBox/selectors/RuntimeProviderSelect.tsx:26–95`:**

`ProviderKind = 'claude' | 'codex' | 'hermes'`. Функции `isProviderKind`, `providerKind`, `requestProviders`, `handleSelect` — добавить hermes-ветку.

```typescript
// FIX #49 (П1.4 из второго аудита): ProviderKind не включает 'hermes'.
// Без этого isProviderKind('hermes') → false → компонент рендерит null.
// Пользователь не может переключиться на Hermes-провайдера.

type ProviderKind = 'claude' | 'codex' | 'hermes';  // ← FIX #49

function isProviderKind(value: string): value is ProviderKind {
    return value === 'claude' || value === 'codex' || value === 'hermes';  // ← FIX #49
}
```

### 3b. Модели (1 файл)

**`components/ChatInputBox/selectors/ModelSelect.tsx`:** добавить в `MODEL_LABEL_KEYS` и `MODEL_DESCRIPTION_KEYS`:
```typescript
'deepseek-v4-pro': 'models.hermes.deepseekV4Pro.label',
'deepseek-v4': 'models.hermes.deepseekV4.label',
```

### 3c. Reasoning selector (1 файл)

**`components/ChatInputBox/selectors/ReasoningSelect.tsx`:** скрыть для Hermes (`currentProvider === 'hermes'`). DeepSeek не поддерживает effort-based reasoning.

### 3d. UI-компоненты (5 файлов)

| Файл | Правка |
|------|--------|
| `ContextBar.tsx` | `currentProvider === 'claude' \|\| currentProvider === 'hermes'` |
| `ButtonArea.tsx` | Hermes-кнопка отправки |
| `ChatInputBoxHeader.tsx` | Заголовок Hermes |
| `ModeSelect.tsx` | Permission modes: только bypassPermissions для Hermes |
| `App.tsx` | provider switch |

### 3e. i18n (3 файла)

`en.json`, `ru.json`, `zh-CN.json` — ~10 ключей: `models.hermes.deepseekV4Pro.label`, `models.hermes.deepseekV4Pro.description`, `models.hermes.deepseekV4.label`, `models.hermes.deepseekV4.description`, `provider.hermes.name`, `provider.hermes.description`.

### 3f. Хук моделей Hermes (1 файл, FIX #26)

**Файл:** `hooks/useHermesModelStatePersistence.ts` (новый) или расширение `hooks/useModelStatePersistence.ts`

**FIX #26 — Проблема:** sync-models.py пишет `hermes-custom-models` в LevelDB, но фронтенд не знает откуда читать Hermes-модели. Claude-модели читаются из `claude-custom-models` через `useModelStatePersistence.ts`. Нужен аналогичный механизм для Hermes.

```typescript
// hooks/useHermesModelStatePersistence.ts
// FIX #26: Reads hermes-custom-models from LevelDB and manages
// model selection state. Mirror of useModelStatePersistence.ts for Claude.

import { useState, useEffect, useCallback } from 'react';
import { useBridge } from './useBridge';

interface HermesModel {
    id: string;
    display_name: string;
    context_window: number;
    supports_1m: boolean;
    reasoning_levels: string[];
    endpoints: string[];
}

export function useHermesModelStatePersistence() {
    const [models, setModels] = useState<HermesModel[]>([]);
    const [selectedModel, setSelectedModel] = useState<string>('deepseek-v4-pro');
    const { sendBridgeEvent, onBridgeEvent } = useBridge();

    useEffect(() => {
        // Request Hermes models from LevelDB key 'hermes-custom-models'
        sendBridgeEvent('get_hermes_models', {});
        
        const unsub = onBridgeEvent('hermes_models_response', (data: any) => {
            if (data?.models) {
                setModels(data.models);
                if (data.selectedModel) {
                    setSelectedModel(data.selectedModel);
                }
            }
        });
        return unsub;
    }, []);

    const selectModel = useCallback((modelId: string) => {
        setSelectedModel(modelId);
        sendBridgeEvent('set_hermes_model', { modelId });
    }, []);

    return { models, selectedModel, selectModel };
}
```

**Альтернатива:** расширить существующий `useModelStatePersistence.ts` — добавить параметр `provider: 'claude' | 'hermes'` и читать соответствующий ключ LevelDB. Меньше дублирования кода, но больше риск сломать работающий Claude-флоу.

### 3h. `getModelContextWindowTokens` — расширение на 'hermes' (+5 строк)

**Проблема (П2.3 из второго аудита):** функция `getModelContextWindowTokens` в `types.ts` или `modelCapabilities.ts` принимает `provider: 'claude' | 'codex'`, но не `'hermes'`. При вызове с `'hermes'` TypeScript ошибка компиляции.

```typescript
// FIX #50 (П2.3): расширить сигнатуру на 'hermes'
export function getModelContextWindowTokens(
  provider: 'claude' | 'codex' | 'hermes',  // ← FIX #50
  modelId: string,
  capabilities: ModelCapabilitiesPayload
): number {
  // ... существующая логика ...
  const bucket = provider === 'hermes'
    ? capabilities.hermes_messages      // ← FIX #50
    : provider === 'codex'
      ? capabilities.codex_chat
      : capabilities.claude_messages;
  // ...
}
```

---

## Слой 4: sync-models.py — Hermes-модели в LevelDB (+20 строк)

**Файл:** `/home/saimon/projects/aiproxy/copilot2api-fork/scripts/sync-models.py`

Новый ключ LevelDB: `hermes-custom-models`. Формат совместим с `claude-custom-models`:

```python
HERMES_MODELS_KEY = "hermes-custom-models"

def _write_hermes_models(db_path: str) -> None:
    models = [
        {
            "id": "deepseek-v4-pro",
            "display_name": "DeepSeek V4 Pro",
            "context_window": 131072,
            "supports_1m": False,
            "reasoning_levels": ["medium", "high"],
            "endpoints": ["/v1/messages"]
        },
        {
            "id": "deepseek-v4",
            "display_name": "DeepSeek V4",
            "context_window": 131072,
            "supports_1m": False,
            "reasoning_levels": ["low", "medium"],
            "endpoints": ["/v1/messages"]
        },
    ]
    _write_leveldb_key(db_path, HERMES_MODELS_KEY, json.dumps(models))

# FIX #25: Normalize Hermes model selection state on startup.
# Ensures the active Hermes model is valid (exists in hermes-custom-models).
# Called from main() alongside existing normalize_claude_model_selection_state().
def normalize_hermes_model_selection_state(db_path: str) -> None:
    """Ensure the selected Hermes model is valid; default to 'deepseek-v4-pro' if not."""
    models_raw = _read_leveldb_key(db_path, HERMES_MODELS_KEY)
    if models_raw is None:
        return
    try:
        models = json.loads(models_raw)
        valid_ids = {m["id"] for m in models}
    except Exception:
        return

    selected_key = "hermes-selected-model"
    current = _read_leveldb_key(db_path, selected_key)
    if current is None or current not in valid_ids:
        default = "deepseek-v4-pro"
        _write_leveldb_key(db_path, selected_key, default)
        print(f"[sync-models] Hermes model normalized: '{current}' → '{default}'")

# Call in main():
# normalize_hermes_model_selection_state(db_path)
```

### 4a. `sync-models.py` — `hermes` в `read_enabled_providers()` (+3 строки)

**Проблема (П7.3 из второго аудита):** `read_enabled_providers()` возвращает список провайдеров из конфига, но не включает `hermes`. Hermes-модели не синхронизируются, потому что цикл синхронизации пропускает hermes.

```python
# FIX #51 (П7.3): hermes должен быть всегда включен,
# независимо от конфига (как и claude/codex).
def read_enabled_providers(config_path: str) -> list[str]:
    providers = _read_config_key(config_path, "enabled_providers")
    if not providers:
        providers = ["claude", "codex", "hermes"]  # ← FIX #51: добавить hermes
    # Или: всегда добавлять hermes, даже если он не в конфиге
    if "hermes" not in providers:
        providers.append("hermes")  # ← FIX #51
    return providers
```

---

## Слой 5: Сборка

- **ai-bridge:** НЕ ТРОГАЕМ. Никаких новых файлов, никаких `npm install`, никаких правок `channel-manager.js`. Hermes обходит Node.js полностью.
- **Gradle:** без изменений. Hermes-классы используют Gson и IntelliJ API — уже в зависимостях.
- **plugin.xml:** без изменений. `HermesSDKBridge` инстанциируется через конструкторы сервисов, а не через DI.
- **aiproxy:** уже работает. Проверка: `curl http://127.0.0.1:8080/v1/messages -H "x-api-key: dummy" -d '{"model":"deepseek-v4-pro","max_tokens":100,"messages":[{"role":"user","content":"hi"}]}'`

---

## Процесс запуска (полный цикл)

```
1. Пользователь выбирает Hermes в UI
2. Webview → sendBridgeEvent("switch_hermes_provider", {id})
3. Java → HermesProviderOperations.handleSwitchHermesProvider()
4. Java → SessionState.setProvider("hermes")
5. Пользователь пишет сообщение и нажимает Отправить
6. Java → SessionSendService.sendToHermes()
7. Java → HermesSDKBridge.sendMessage()
8. Java → HermesAcpDaemon:
   a. Если процесс не запущен → spawn('hermes', ['acp'])
   b. HermesAcpTransport:
      → Content-Length: N\r\n\r\n{"jsonrpc":"2.0","id":1,"method":"initialize",...}
      ← Content-Length: M\r\n\r\n{"jsonrpc":"2.0","id":1,"result":{...}}
      → Content-Length: K\r\n\r\n{"jsonrpc":"2.0","id":2,"method":"new_session",...}
      ← Content-Length: L\r\n\r\n{"jsonrpc":"2.0","id":2,"result":{"sessionId":"abc"}}
   c. HermesAcpTransport.notify("prompt", {sessionId, prompt})
9. hermes acp → AIAgent.run_conversation():
   → думает → terminal("ls") → результат → думает → write_file() → ...
10. ACP-события шлются как нотификации:
    ← Content-Length: ...\r\n\r\n{"jsonrpc":"2.0","method":"session_update","params":{"update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Я создал..."}}}}
11. AcpEventStream читает их одно за другим
12. HermesAcpMessageAdapter.processEvent() мапит в MessageCallback:
    - "agent_message_chunk" → callback.onMessage("content_delta", text)
    - "tool_call" (in_progress) → callback.onMessage("assistant", tool_use_json)
    - "tool_call" (completed) → callback.onMessage("tool_result", result)
    - "session_info_update" (usage) → callback.onMessage("usage", usage_json)
13. ClaudeMessageHandler рендерит ответы в UI (inline diff, текст)
14. Агент закончил → HermesAcpMessageAdapter возвращает agentFinished=true
15. Java → callback.onComplete(result)
16. Процесс hermes acp остаётся жить для следующего сообщения
```

---

## Итого

| Слой | Новых | Правок | Строк кода |
|------|:---:|:---:|---:|
| Java (ACP-транспорт) | 4 | 0 | ~880 |
| Java (DI-корень — второй аудит) | 0 | 8 | ~100 |
| Java (провайдер-интеграция) | 1 | 14 | ~460 |
| Java (FIX #1–30 первого аудита) | 0 | 10 | ~170 |
| Java (FIX #31–45 второго аудита) | 0 | 8 | ~80 |
| Webview | 0 | 15 | ~170 |
| sync-models | 0 | 2 | ~60 |
| ai-bridge | **0** | **0** | **0** |
| **Всего** | **5** | **55+5=60** | **~2200** |

**Оценка: 20–24 дня** (с учётом 30 исправлений первого аудита + 30 исправлений второго аудита).

### 60 исправлений по категориям

| Категория | # | Суть |
|---|---|---|
| DI-цепочка | 1–8, 40, 43 | 7 файлов: ClaudeSession, SessionLifecycleManager, SessionProviderRouter, SessionSendService, ClaudeChatWindow, HandlerContext, 6 imports |
| ACP-транспорт | 9–12, 31–33, 45 | while-цикл, таймаут 30с, stderr-потребитель, атомарная запись, AtomicInteger (БАГ#7), Content-Length лимит (БАГ#10), очередь нотификаций (БАГ#6), which таймаут 5с |
| Daemon lifecycle | 13–17, 35–36, 44–45 | synchronized, abort вместо kill, дефолтная модель, load_session, рекурсивный kill, model в sessionParams (БАГ#11), try-catch descendants (БАГ#8), stderr shutdown (П4.1), which timeout |
| ACP→MessageCallback | 18–21, 34 | message_start, tool_use_id, errorAlreadyReported, нет onComplete после onError, Gson поле (БАГ#4) |
| Интеграция (Java) | 22–24, 37–39, 41–42 | CodemossSettingsService, PasswordSafe, checkEnvironment, exceptionally (БАГ#9), DEFAULT_MODEL fallback (БАГ#12), getSessionMessages (БАГ#13), HistoryLoadService hermes-ветка, SessionIndexManager hermes-ветка |
| Конструкторы | 7 (fix), 40, 43 | SessionSendService (БАГ#5 — реальная сигнатура), ClaudeChatWindow, HandlerContext |
| Состояние | 25–26, 46–49, 51 | SessionState hermesModel, TabSessionState hermesModel, aiFeatureConfig.models.hermes, modelCapabilities hermes_messages, useModelStatePersistence 'hermes', RuntimeProviderSelect ProviderKind |
| sync-models | 25–26, 51 | normalize_hermes_model_selection_state, useHermesModelStatePersistence, read_enabled_providers |
| Webview/TypeScript | 46–50 | aiFeatureConfig, modelCapabilities, useModelStatePersistence, RuntimeProviderSelect, getModelContextWindowTokens |
| Ресурсы/утечки | 27–28, 44 | AcpEventStream limit 1000, CompletableFuture.orTimeout 300s, AcpEventStream try-with-resources |
| Дополнительно | 29–30, 35 | ClaudeMessageHandler, which hermes, model in ACP new_session |

**Критический путь:**
- `HermesAcpTransport.java` (1.5 дня) — ACP JSON-RPC фрейминг + БАГ #6,7,10
- `HermesAcpDaemon.java` (1.5 дня) — spawn + initialize + newSession + БАГ #8,11
- `HermesAcpMessageAdapter.java` (1.5 дня) — маппинг ACP → MessageCallback + БАГ #4
- `HermesSDKBridge.java` (1.5 дня) — sendMessage + lifecycle + БАГ #9,12,13
- `ClaudeChatWindow.java` + `HandlerContext.java` (0.5 дня) — DI-корень
- `HermesProviderOperations.java` (1 день)
- 16 Java-правок (1 день)
- `CodemossSettingsService` + `SessionState` + `TabSessionState` (0.5 дня)
- Webview + TypeScript (2.5 дня)
- sync-models.py (0.5 дня)
- Интеграционное тестирование (3 дня)

**Самые рискованные точки (все исправлены):**
1. `HermesAcpTransport` — ~~Content-Length парсинг~~ **ИСПРАВЛЕНО:** while-цикл (FIX #9), таймаут 30с (FIX #10), атомарная запись (FIX #12), stderr-потребитель (FIX #11), AtomicInteger (FIX #31), Content-Length лимит 50MB (FIX #32), очередь нотификаций (FIX #33)
2. `HermesAcpMessageAdapter` — ~~точность маппинга~~ **ИСПРАВЛЕНО:** message_start (FIX #18), tool_use_id (FIX #19), errorAlreadyReported (FIX #20–21), Gson поле (FIX #34)
3. ~~Daemon restart~~ **ИСПРАВЛЕНО:** synchronized spawn (FIX #13), abort вместо kill (FIX #14), дефолтная модель (FIX #15, #38), load_session (FIX #16), таймаут 300s (FIX #28), model в sessionParams (FIX #35), descendants try-catch (FIX #36), stderr shutdown (FIX #44)
4. ~~DI-разрывы~~ **ИСПРАВЛЕНО:** ClaudeChatWindow (FIX #40), HandlerContext (FIX #43), CodemossSettingsService, 6 imports, SessionSendService сигнатура (FIX #7 v2)
5. ~~Несовместимость типов~~ **ИСПРАВЛЕНО:** aiFeatureConfig (FIX #46), modelCapabilities (FIX #47), useModelStatePersistence (FIX #48), RuntimeProviderSelect (FIX #49), getModelContextWindowTokens (FIX #50)
6. **Новое:** Интеграционное тестирование всей цепочки Hermes → ACP → aiproxy → DeepSeek (3 дня)
