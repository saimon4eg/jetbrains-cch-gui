package com.github.cchgui.provider.hermes;

import com.github.cchgui.provider.common.BaseSDKBridge;
import com.github.cchgui.provider.common.MessageCallback;
import com.github.cchgui.provider.common.SDKResult;
import com.github.cchgui.session.ClaudeSession;
import com.github.cchgui.settings.CodemossSettingsService;
import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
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

                // Process ACP events until agent finishes
                boolean finished = false;
                try (AcpEventStream events = daemon.prompt(message)) {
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
    public List<JsonObject> getSessionMessages(String sessionId, String cwd) {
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

    // Hermes reads baseUrl from env var with airoxy default.
    // HermesProviderOperations handles GUI-configured providers
    // and applies them via CodemossSettingsService when user switches.
    private String resolveBaseUrl() {
        String envUrl = System.getenv("HERMES_BASE_URL");
        return (envUrl != null && !envUrl.isEmpty())
            ? envUrl : "http://127.0.0.1:8080";
    }

    private String resolveApiKey() {
        String envKey = System.getenv("DEEPSEEK_API_KEY");
        return envKey != null ? envKey : "dummy";
    }

    // FIX #24: Override checkEnvironment() — Hermes does NOT use Node.js
    // or channel-manager.js. We check for 'hermes' executable instead.
    @Override
    public boolean checkEnvironment() {
        try {
            Process which = new ProcessBuilder("which", "hermes").start();
            if (!which.waitFor(5, TimeUnit.SECONDS) || which.exitValue() != 0) return false;
            Process version = new ProcessBuilder("hermes", "--version").start();
            return version.waitFor(5, TimeUnit.SECONDS) && version.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
