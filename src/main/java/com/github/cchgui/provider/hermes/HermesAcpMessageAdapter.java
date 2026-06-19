package com.github.cchgui.provider.hermes;

import com.github.cchgui.provider.common.MessageCallback;
import com.github.cchgui.provider.common.SDKResult;
import com.google.gson.Gson;  // FIX #34 (БАГ #4)
import com.google.gson.JsonArray;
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
