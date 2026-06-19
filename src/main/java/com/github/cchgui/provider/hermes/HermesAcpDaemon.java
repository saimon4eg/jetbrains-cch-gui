package com.github.cchgui.provider.hermes;

import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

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
    // FIX #44: volatile shutdown flag for clean stderr thread termination.
    private volatile boolean shutdown = false;
    private Thread stderrThread;

    // ---- Lifecycle ----

    /**
     * Start hermes acp and initialise an ACP session.
     * Called once at the beginning of a Hermes chat session.
     */
    public void start(String cwd, String model, String baseUrl, String apiKey) throws IOException {
        if (initialized) return;
        this.cwd = cwd;

        // FIX #30: Resolve full path to hermes.
        // IDE process may not have ~/.local/bin in PATH.
        // "which hermes" runs in IDE context → fails even if terminal has it.
        String hermesPath = resolveHermesPath();
        if (hermesPath == null) {
            throw new IOException("hermes is not installed or not in PATH. "
                + "Install it: pip install hermes-agent  /  brew install hermes");
        }

        // 1. Spawn hermes acp
        ProcessBuilder pb = new ProcessBuilder(hermesPath, "acp");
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
        this.stderrThread = new Thread(() -> {
            try (BufferedReader stderrReader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while (!shutdown && (line = stderrReader.readLine()) != null) {
                    LOG.debug("[hermes acp stderr] " + line);
                }
            } catch (IOException e) {
                LOG.debug("[hermes acp stderr] stream closed: " + e.getMessage());
            }
        }, "hermes-stderr-consumer");
        this.stderrThread.start();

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

    /**
     * Resolve the full path to the hermes binary.
     * Tries "which hermes" (IDE shell), then common paths.
     */
    private static String resolveHermesPath() {
        // Try "which hermes" first
        try {
            Process which = new ProcessBuilder("which", "hermes").start();
            if (which.waitFor(5, TimeUnit.SECONDS) && which.exitValue() == 0) {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(which.getInputStream(), StandardCharsets.UTF_8))) {
                    String path = r.readLine();
                    if (path != null && !path.isEmpty()) return path.trim();
                }
            }
        } catch (Exception ignored) {}
        // Fallback: common paths
        String[] commonPaths = {
            System.getProperty("user.home") + "/.local/bin/hermes",
            "/usr/local/bin/hermes",
            "/opt/homebrew/bin/hermes"
        };
        for (String p : commonPaths) {
            if (new File(p).canExecute()) return p;
        }
        return null;
    }

    @Override
    public void close() {
        initialized = false;
        // FIX #44: Signal stderr thread to stop, then interrupt and wait
        // for it to finish BEFORE closing transport/process. This prevents
        // the stderr thread from holding a reference to a closed process.
        shutdown = true;
        if (stderrThread != null) {
            stderrThread.interrupt();
            try { stderrThread.join(1000); } catch (InterruptedException ignored) {}
        }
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
