package com.github.cchgui.handler.provider;

import com.github.cchgui.handler.core.HandlerContext;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.Credentials;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Handles Hermes provider CRUD operations and switching.
 * LevelDB-backed storage with apiKey in IntelliJ PasswordSafe.
 */
public class HermesProviderOperations {
    private static final Logger LOG = Logger.getInstance(HermesProviderOperations.class);
    private static final Gson GSON = new Gson();

    /** LevelDB key for the hermes providers array. */
    private static final String LEVELDB_KEY = "hermes-providers";

    private final HandlerContext context;

    public HermesProviderOperations(HandlerContext context) {
        this.context = context;
    }

    // ------------------------------------------------------------------
    //  Public API
    // ------------------------------------------------------------------

    /** Returns all hermes providers as a JSON array via JavaScript callback. */
    public void handleGetHermesProviders() {
        try {
            List<JsonObject> providers = readProvidersFromLevelDB();
            String json = GSON.toJson(providers);

            ApplicationManager.getApplication().invokeLater(() ->
                context.callJavaScript("window.updateHermesProviders", context.escapeJs(json)));
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to get providers: " + e.getMessage(), e);
        }
    }

    /** Returns the current Hermes configuration (baseUrl + model). */
    public void handleGetCurrentHermesConfig() {
        try {
            String baseUrl = context.getSettingsService().getHermesBaseUrl();
            JsonObject config = new JsonObject();
            config.addProperty("baseUrl", baseUrl != null ? baseUrl : "http://127.0.0.1:8080");
            if (context.getSession() != null) {
                config.addProperty("model", context.getSession().getHermesModel());
            } else {
                config.addProperty("model", "deepseek-v4-pro");
            }

            String json = GSON.toJson(config);
            ApplicationManager.getApplication().invokeLater(() ->
                context.callJavaScript("window.updateCurrentHermesConfig", context.escapeJs(json)));
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to get current config: " + e.getMessage(), e);
        }
    }

    /** Parses a provider JSON, stores it in LevelDB, apiKey goes to PasswordSafe. */
    public void handleAddHermesProvider(String content) {
        try {
            JsonObject provider = GSON.fromJson(content, JsonObject.class);

            if (!provider.has("id") || provider.get("id").isJsonNull()) {
                provider.addProperty("id", UUID.randomUUID().toString());
            }
            if (!provider.has("createdAt") || provider.get("createdAt").isJsonNull()) {
                provider.addProperty("createdAt", System.currentTimeMillis());
            }
            // Default isActive – first provider added becomes active
            List<JsonObject> existing = readProvidersFromLevelDB();
            if (!provider.has("isActive") || provider.get("isActive").isJsonNull()) {
                provider.addProperty("isActive", existing.isEmpty());
            }
            // If this one is active, deactivate others
            if (provider.get("isActive").getAsBoolean()) {
                for (JsonObject p : existing) {
                    p.addProperty("isActive", false);
                }
            }

            // Extract apiKey and store in PasswordSafe
            String apiKey = null;
            if (provider.has("apiKey") && !provider.get("apiKey").isJsonNull()) {
                apiKey = provider.get("apiKey").getAsString();
                provider.remove("apiKey");
            }

            existing.add(provider);
            saveProvidersToLevelDB(existing);

            if (apiKey != null && !apiKey.isEmpty()) {
                storeApiKeyInPasswordSafe(provider.get("id").getAsString(), apiKey);
            }

            ApplicationManager.getApplication().invokeLater(this::handleGetHermesProviders);
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to add provider: " + e.getMessage(), e);
            ApplicationManager.getApplication().invokeLater(() ->
                context.callJavaScript("window.showError", context.escapeJs("Failed to add Hermes provider: " + e.getMessage())));
        }
    }

    /** Updates an existing hermes provider. */
    public void handleUpdateHermesProvider(String content) {
        try {
            JsonObject data = GSON.fromJson(content, JsonObject.class);
            String id = data.get("id").getAsString();
            JsonObject updates = data.getAsJsonObject("updates");

            List<JsonObject> providers = readProvidersFromLevelDB();
            for (JsonObject p : providers) {
                if (id.equals(p.get("id").getAsString())) {
                    for (String key : updates.keySet()) {
                        if ("apiKey".equals(key)) {
                            // Store apiKey in PasswordSafe, not in LevelDB
                            String apiKey = updates.get(key).isJsonNull() ? null : updates.get(key).getAsString();
                            if (apiKey != null && !apiKey.isEmpty()) {
                                storeApiKeyInPasswordSafe(id, apiKey);
                            }
                            // Do NOT write apiKey into the LevelDB object
                        } else {
                            p.add(key, updates.get(key));
                        }
                    }
                    break;
                }
            }
            saveProvidersToLevelDB(providers);

            boolean syncedActive = false;
            JsonObject active = getActiveProvider(providers);
            if (active != null && id.equals(active.get("id").getAsString())) {
                syncedActive = true;
            }

            final boolean finalSynced = syncedActive;
            ApplicationManager.getApplication().invokeLater(() -> {
                handleGetHermesProviders();
                if (finalSynced) {
                    handleGetActiveHermesProvider();
                }
            });
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to update provider: " + e.getMessage(), e);
            ApplicationManager.getApplication().invokeLater(() ->
                context.callJavaScript("window.showError", context.escapeJs("Failed to update Hermes provider: " + e.getMessage())));
        }
    }

    /** Deletes a hermes provider by id. */
    public void handleDeleteHermesProvider(String content) {
        try {
            JsonObject data = GSON.fromJson(content, JsonObject.class);
            if (!data.has("id")) {
                ApplicationManager.getApplication().invokeLater(() ->
                    context.callJavaScript("window.showError", context.escapeJs("Missing provider id")));
                return;
            }
            String id = data.get("id").getAsString();

            List<JsonObject> providers = readProvidersFromLevelDB();
            boolean removed = providers.removeIf(p -> id.equals(p.get("id").getAsString()));

            if (removed) {
                // Clear apiKey from PasswordSafe
                clearApiKeyFromPasswordSafe(id);

                // If the deleted provider was active, activate the first remaining
                boolean hadActive = false;
                for (JsonObject p : providers) {
                    if (p.has("isActive") && p.get("isActive").getAsBoolean()) {
                        hadActive = true;
                        break;
                    }
                }
                if (!hadActive && !providers.isEmpty()) {
                    providers.get(0).addProperty("isActive", true);
                }

                saveProvidersToLevelDB(providers);
                ApplicationManager.getApplication().invokeLater(this::handleGetHermesProviders);
            } else {
                ApplicationManager.getApplication().invokeLater(() ->
                    context.callJavaScript("window.showError", context.escapeJs("Provider not found")));
            }
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to delete provider: " + e.getMessage(), e);
            ApplicationManager.getApplication().invokeLater(() ->
                context.callJavaScript("window.showError", context.escapeJs("Failed to delete Hermes provider: " + e.getMessage())));
        }
    }

    /** Switches to a provider (sets it as active). */
    public void handleSwitchHermesProvider(String content) {
        try {
            JsonObject data = GSON.fromJson(content, JsonObject.class);
            String id = data.get("id").getAsString();

            List<JsonObject> providers = readProvidersFromLevelDB();
            boolean found = false;
            for (JsonObject p : providers) {
                if (id.equals(p.get("id").getAsString())) {
                    p.addProperty("isActive", true);
                    found = true;
                } else {
                    p.addProperty("isActive", false);
                }
            }

            if (!found) {
                ApplicationManager.getApplication().invokeLater(() ->
                    context.callJavaScript("window.showError", context.escapeJs("Provider not found: " + id)));
                return;
            }

            saveProvidersToLevelDB(providers);

            // Apply baseUrl from the active provider
            for (JsonObject p : providers) {
                if (p.get("isActive").getAsBoolean() && p.has("baseUrl")) {
                    String baseUrl = p.get("baseUrl").getAsString();
                    context.getSettingsService().setHermesBaseUrl(baseUrl);
                }
            }

            ApplicationManager.getApplication().invokeLater(() -> {
                context.callJavaScript("window.showSwitchSuccess", context.escapeJs("Switched Hermes provider"));
                handleGetHermesProviders();
                handleGetActiveHermesProvider();
            });
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to switch provider: " + e.getMessage(), e);
            ApplicationManager.getApplication().invokeLater(() ->
                context.callJavaScript("window.showError", context.escapeJs("Failed to switch Hermes provider: " + e.getMessage())));
        }
    }

    /** Returns the currently active hermes provider. */
    public void handleGetActiveHermesProvider() {
        try {
            List<JsonObject> providers = readProvidersFromLevelDB();
            JsonObject active = getActiveProvider(providers);
            if (active != null) {
                // Attach apiKey from PasswordSafe (always returned to frontend on demand)
                String apiKey = readApiKeyFromPasswordSafe(active.get("id").getAsString());
                if (apiKey != null) {
                    active.addProperty("apiKey", apiKey);
                }
            }
            String json = GSON.toJson(active);

            ApplicationManager.getApplication().invokeLater(() ->
                context.callJavaScript("window.updateActiveHermesProvider", context.escapeJs(json)));
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to get active provider: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    //  LevelDB helpers (delegated to CodemossSettingsService)
    // ------------------------------------------------------------------

    private List<JsonObject> readProvidersFromLevelDB() {
        try {
            return context.getSettingsService().getHermesProviders();
        } catch (Exception e) {
            LOG.warn("[HermesProviderOps] Failed to read providers, starting fresh", e);
            return new ArrayList<>();
        }
    }

    private void saveProvidersToLevelDB(List<JsonObject> providers) {
        try {
            context.getSettingsService().saveHermesProviders(providers);
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to save providers: " + e.getMessage(), e);
        }
    }

    private JsonObject getActiveProvider(List<JsonObject> providers) {
        for (JsonObject p : providers) {
            if (p.has("isActive") && p.get("isActive").getAsBoolean()) {
                return p;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    //  IntelliJ PasswordSafe helpers
    // ------------------------------------------------------------------

    private static CredentialAttributes attributesFor(String providerId) {
        return new CredentialAttributes("HermesProvider:" + providerId);
    }

    private static void storeApiKeyInPasswordSafe(String providerId, String apiKey) {
        try {
            CredentialAttributes attrs = attributesFor(providerId);
            PasswordSafe.getInstance().set(attrs, new Credentials(null, apiKey));
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to store apiKey in PasswordSafe: " + e.getMessage(), e);
        }
    }

    static String readApiKeyFromPasswordSafe(String providerId) {
        try {
            CredentialAttributes attrs = attributesFor(providerId);
            Credentials creds = PasswordSafe.getInstance().get(attrs);
            return creds != null ? creds.getPasswordAsString() : null;
        } catch (Exception e) {
            LOG.error("[HermesProviderOps] Failed to read apiKey from PasswordSafe: " + e.getMessage(), e);
            return null;
        }
    }

    private static void clearApiKeyFromPasswordSafe(String providerId) {
        try {
            CredentialAttributes attrs = attributesFor(providerId);
            PasswordSafe.getInstance().set(attrs, new Credentials(null, ""));
        } catch (Exception e) {
            LOG.warn("[HermesProviderOps] Failed to clear apiKey from PasswordSafe: " + e.getMessage());
        }
    }
}
