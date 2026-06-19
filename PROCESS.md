# PROCESS — прогресс выполнения плана CCH GUI

**Старт:** 2026-06-18 · **План:** PLAN.md (1854 строки, 104 FIX) · **Статус:** ✅ ВЫПОЛНЕН

---

## Сводка

| Слой | Состояние | Файлов |
|------|-----------|:------:|
| Слой 1: Java ACP-транспорт (4 новых) | ✅ Выполнен | 4 |
| Слой 1 bis: DI-корень (новые правки) | ✅ Выполнен | 6 |
| Слой 2: Java провайдер-интеграция | ✅ Выполнен | ~20 |
| Слой 3: Webview | ✅ Выполнен | 8 |
| Слой 4: sync-models.py | ✅ Выполнен | 1 |

---

## Детальный прогресс

### Слой 1: Java ACP-транспорт

| # | Файл | Статус | Примечания |
|---|------|:------:|-----------|
| 1 | `HermesAcpTransport.java` | ✅ | +imports, atomic write, timeout, AtomicInteger |
| 2 | `HermesAcpDaemon.java` | ✅ | +stderr consumer, +which check, +shutdown |
| 3 | `AcpEventStream.java` | ✅ | +LOG field, max 1000 events, 5-min timeout |
| 4 | `HermesAcpMessageAdapter.java` | ✅ | +gson field, +JsonArray import |

### Слой 2: Java провайдер-интеграция

| # | Файл | Статус | Примечания |
|---|------|:------:|-----------|
| 5 | `HermesSDKBridge.java` | ✅ | 301 строка, все FIX'ы: synchronized, orTimeout, getSessionMessages |
| 6 | `HermesProviderOperations.java` | ✅ | CRUD Hermes-провайдеров, PasswordSafe для apiKey |
| 7 | `ProviderHandler.java` | ✅ | 8 Hermes-типов |
| 8 | `ProviderOrderingService.java` | ✅ | hermesOps |
| 9–18 | 7 механических Java правок | ✅ | TokenUsageUtils, SlashCommandRegistry, ProjectConfigHandler, HistoryLoadService, SessionIndexManager, SdkDefinition, ModelProviderHandler |
| 19 | `ClaudeChatWindow.java` | ✅ | 4 getHermesSDKBridge, new HermesSDKBridge() |
| 20 | `HandlerContext.java` | ✅ | hermesSDKBridge поле + геттер |
| 21 | `ChatWindowDelegate.java` | ✅ | hermesSDKBridge в HandlerContext |
| 22 | `CodemossSettingsService.java` | ✅ | getInstance, Hermes поля + методы |
| 23 | `ClaudeSession.java` | ✅ | 4-й параметр |
| 24 | `SessionLifecycleManager.java` | ✅ | getHermesSDKBridge в SessionHost |
| 25 | `SessionProviderRouter.java` | ✅ | hermesSDKBridge + 3 ветки |
| 26 | `SessionSendService.java` | ✅ | sendToHermes, hermes в sendMessageToProvider |
| 27 | `SessionState.java` | ✅ | hermesModel поле + геттер/сеттер |

### Слой 3: Webview

| # | Файл | Статус | Примечания |
|---|------|:------:|-----------|
| 28 | `aiFeatureConfig.ts` | ✅ | Hermes в AiFeatureProvider, models, DEFAULT |
| 29 | `types.ts` | ✅ | AVAILABLE_PROVIDERS |
| 30 | `RuntimeProviderSelect.tsx` | ✅ | ProviderKind = ... \| 'hermes' |
| 31 | `modelCapabilities.ts` | ✅ | hermes_messages бакет |
| 32 | `ModelSelect.tsx` | ✅ | deepseek-v4-pro лейбл |
| 33 | `ReasoningSelect.tsx` | ✅ | Скрыт для Hermes |
| 34 | `useModelStatePersistence.ts` | ✅ | 'hermes' в валидации |
| 35 | `ContextBar.tsx` | ✅ | currentProvider === 'hermes' |

### Слой 4: sync-models

| # | Файл | Статус | Примечания |
|---|------|:------:|-----------|
| 36 | `sync-models.py` | ✅ | KEY_HERMES_CUSTOM, build_hermes_gui_models, normalize |

---

## Статистика

- **Новых файлов:** 6 (5 Java + 1 в copilot2api-fork)
- **Изменённых Java:** 17
- **Изменённых Webview:** 8
- **Изменённых Python:** 1 (sync-models.py)
- **Всего затронуто:** 32 файла
