package com.github.cchgui.provider.hermes;

import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import java.io.IOException;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Iterator over ACP session_update events emitted by the agent
 * in response to a prompt. Reads one ACP frame at a time.
 */
public class AcpEventStream implements Iterator<JsonObject>, AutoCloseable {

    private static final Logger LOG = Logger.getInstance(AcpEventStream.class);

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
