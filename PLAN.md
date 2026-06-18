# CCH GUI — План разработки

**Дата:** 2026-06-18
**Форк:** `saimon4eg/jetbrains-cch-gui` ← `zhukunpenglinyutong/jetbrains-cc-gui`
**Локальный путь:** `/home/saimon/projects/aiproxy/jetbrains-cch-gui`
**Цель:** добавить Hermes Agent как третьего провайдера в CC GUI (рядом с Claude Code и Codex), сохранив все UI-фичи: inline diff, gutter-маркеры, Accept/Reject, контекст-бар, стриминг

---

## Текущая архитектура (что меняем)

```
┌──────────────────────────────────────────────────────────────┐
│                    CC GUI Plugin (304 Java-файла)             │
│                                                               │
│  handler/provider/                                            │
│    ProviderHandler.java      ← жёстко: claude + codex         │
│    ClaudeProviderOperations  ← отдельный класс                │
│    CodexProviderOperations   ← отдельный класс                │
│    ProviderOrderingService   ← порядок: claude, codex         │
│                                                               │
│  provider/                                                    │
│    common/BaseSDKBridge.java ← getProviderName() абстрактный  │
│    claude/  (18 файлов)     ← ClaudeCodeSDKBridge, ...        │
│    codex/   (10 файлов)     ← CodexSDKBridge, ...             │
│                                                               │
│  session/SessionProviderRouter.java ← {CLAUDE, CODEX}         │
└──────────────────────────┬───────────────────────────────────┘
                           │ NDJSON
                           ▼
┌──────────────────────────────────────────────────────────────┐
│              ai-bridge (61 JS-файл, Node.js daemon)           │
│                                                               │
│  channel-manager.js      ← роутер: claude.send / codex.send  │
│  channels/claude-channel.js                                   │
│  channels/codex-channel.js                                    │
│  services/claude/  (38 файлов)  ← Claude SDK обвязка          │
│  services/codex/                ← Codex SDK обвязка           │
└──────────────────────────┬───────────────────────────────────┘
                           │ HTTP
                           ▼
                    API / модели
```

```
┌──────────────────────────────────────────────────────────────┐
│                Webview UI (353 TSX/TS-файла)                  │
│                                                               │
│  types/aiFeatureConfig.ts:                                    │
│    AiFeatureProvider = 'claude' | 'codex'  ← ЖЁСТКО          │
│                                                               │
│  ~55 файлов ссылаются на 'claude'/'codex'                     │
│  компоненты: ChatInputBox, ModelSelector, ...                 │
└──────────────────────────────────────────────────────────────┘
```

---

## Скоуп изменений

### По слоям

| Слой | Файлов (затронуто) | Суть изменений |
|------|---------------------|----------------|
| **Java provider** | ~10 новых + ~10 правок | `HermesProviderOperations`, `HermesSDKBridge`, добавить в `ProviderHandler`/`ProviderOrderingService` |
| **Java session** | 2 правки | `SessionProviderRouter` — добавить `HERMES` |
| **ai-bridge** | ~5 новых + 2 правки | `hermes-channel.js`, `hermes-runtime.js` (ACP через spawn) |
| **Webview types** | ~3 правки | `AiFeatureProvider = 'claude' \| 'codex' \| 'hermes'` |
| **Webview UI** | ~10 правок | Новый таб Hermes, селектор моделей, контекст-бар |
| **patch_cc_gui** | 8 файлов (уже готово) | Динамический 1M, reasoning, контекст-бар — применить первым коммитом |

**Итого: ~30 новых + ~30 правок = ~60 файлов**

---

## План по этапам

### Этап 0: патч CC GUI (включить в форк)

**Файлы:** 8 webview-файлов из существующего патча

Патч `/home/saimon/projects/aiproxy/copilot2api-fork/patch_cc_gui/patches/0001-dynamic-capabilities-webview.patch` (596 строк) применяется чисто на текущий main.

**Что делает патч:**
- 1M toggle — из `supports_1m` в `ccgui-model-capabilities-v1`
- Reasoning selector — из `reasoning_levels`
- Context indicator — из `context_window`
- Codex model source — из `codex-custom-models`
- Reactive refresh на изменения LevelDB

**Действие:** `git am` патч первым коммитом в форке.

---

### Этап 1: Hermes-провайдер — Java backend

**Цель:** научить Java-часть управлять третьим провайдером.

#### 1a. `provider/hermes/HermesSDKBridge.java` (новый)
- Наследует `BaseSDKBridge`
- `getProviderName()` → `"hermes"`
- `configureProviderEnv()` — пробрасывает DEEPSEEK_API_KEY, ANTHROPIC_BASE_URL
- `processOutputLine()` — парсит теги `[STREAM_START]`, `[CONTENT_DELTA]`, `[USAGE]`, `[TOOL_USE]`, `[MESSAGE_END]` (те же, что Claude)
- `sendMessage()` — аналог Claude/Codex, но команда `hermes.send`

#### 1b. `handler/provider/HermesProviderOperations.java` (новый)
- По образцу `ClaudeProviderOperations`
- `handleGetHermesProviders()`, `handleSwitchHermesProvider()`, `handleAddHermesProvider()`, ...

#### 1c. `handler/provider/ProviderHandler.java` (правки)
- Добавить `hermesOps` и обработку `get_hermes_providers`, `switch_hermes_provider`, ...

```java
private final HermesProviderOperations hermesOps;
// ...
case "get_hermes_providers":
    hermesOps.handleGetHermesProviders();
    return true;
case "switch_hermes_provider":
    hermesOps.handleSwitchHermesProvider(content);
    return true;
// ...
```

#### 1d. `handler/provider/ProviderOrderingService.java` (правки)
- Добавить `handleSortHermesProviders()`

#### 1e. `session/SessionProviderRouter.java` (правки)
```java
public enum Provider { CLAUDE, CODEX, HERMES }
```

---

### Этап 2: ai-bridge — Hermes channel

#### 2a. `ai-bridge/channels/hermes-channel.js` (новый, ~50 строк)
```javascript
export async function handleHermesCommand(command, args, stdinData) {
    switch (command) {
        case 'send':
            return hermesSendMessage(stdinData);
        case 'sendWithAttachments':
            return hermesSendMessageWithAttachments(stdinData);
        // ...
    }
}
```

#### 2b. `ai-bridge/services/hermes/hermes-runtime.js` (новый, ~150 строк)
- `spawn('hermes', ['acp'])` через `child_process`
- ACP-транспорт: `@agentclientprotocol/sdk` → `ndJsonStream` + `ClientSideConnection`
- Маппинг ACP-событий в NDJSON-теги:
  - `agent_message_chunk` (text) → `[STREAM_START]` / `[CONTENT_DELTA]`
  - `tool_call` → `[TOOL_USE_START]`
  - `session_info_update` → `[SESSION_ID]`
  - итоговый ответ → `[MESSAGE_END]`

#### 2c. `ai-bridge/channel-manager.js` (правки)
- Добавить `import { handleHermesCommand } from './channels/hermes-channel.js'`
- В `switch(provider)` добавить `case 'hermes'`

---

### Этап 3: Webview UI — третий провайдер

#### 3a. Типы
- `types/aiFeatureConfig.ts`: `AiFeatureProvider = 'claude' | 'codex' | 'hermes'`
- `types/provider.ts`: добавить `hermes` в provider types
- Все `Record<AiFeatureProvider, ...>` — добавить ключ `hermes`

#### 3b. Селектор провайдера
- Добавить таб/кнопку Hermes в переключатель Claude/Codex
- Иконка Hermes (добавить в assets)

#### 3c. Модели Hermes
- `hermes-custom-models` — новый ключ в LevelDB (пишет `sync-models.py`)
- `ccgui-model-capabilities-v1` — уже содержит `hermes_messages` секцию (добавить в sync-models.py)
- Модель-пикер Hermes: как Claude, но с ACP-специфичными настройками

#### 3d. Специфичные UI-элементы Hermes
- Контекст-бар (usage из ACP `session_info_update`)
- Approval-промпты (ACP permission request → UI кнопки Allow/Deny)

---

### Этап 4: Интеграционное тестирование

- Проверить полный цикл: пользователь → Hermes → aiproxy → модель → ответ → UI
- Проверить стриминг tool_calls через ACP
- Проверить переключение между Claude/Codex/Hermes без перезапуска
- Проверить историю сессий Hermes

---

## Что НЕ входит в план

- **ACP-сервер в Hermes** — уже есть (`hermes acp`). Используем как есть.
- **Модели Hermes** — уже синхронизируются через `sync-models.py`. Добавим `hermes-custom-models` ключ.
- **Свой тулсет для Hermes** — `hermes-acp` toolset уже определён в Hermes.
- **Backward compatibility** — форк, можно ломать совместимость со старым CC GUI.

---

## Оценка трудозатрат

| Этап | Оценка |
|------|--------|
| 0. Применить патч | 5 минут |
| 1. Java backend | 3–5 дней |
| 2. ai-bridge channel | 1–2 дня |
| 3. Webview UI | 2–3 дня |
| 4. Тестирование | 1–2 дня |
| **Итого** | **7–12 дней** |

---

## Структура форка

```
jetbrains-cch-gui/
├── ai-bridge/                  # Node.js daemon
│   ├── channels/
│   │   ├── claude-channel.js
│   │   ├── codex-channel.js
│   │   └── hermes-channel.js       ← НОВЫЙ
│   ├── services/
│   │   ├── claude/
│   │   ├── codex/
│   │   └── hermes/                 ← НОВЫЙ
│   │       └── hermes-runtime.js
│   └── channel-manager.js          ← ПРАВКИ
├── src/main/java/com/github/claudecodegui/
│   ├── handler/provider/
│   │   ├── ClaudeProviderOperations.java
│   │   ├── CodexProviderOperations.java
│   │   ├── HermesProviderOperations.java    ← НОВЫЙ
│   │   ├── ProviderHandler.java            ← ПРАВКИ
│   │   └── ProviderOrderingService.java     ← ПРАВКИ
│   ├── provider/
│   │   ├── common/BaseSDKBridge.java
│   │   ├── claude/   (18 файлов)
│   │   ├── codex/    (10 файлов)
│   │   └── hermes/                          ← НОВЫЙ
│   │       └── HermesSDKBridge.java
│   └── session/
│       └── SessionProviderRouter.java       ← ПРАВКИ
├── webview/src/
│   ├── types/
│   │   ├── aiFeatureConfig.ts              ← ПРАВКИ
│   │   └── provider.ts                     ← ПРАВКИ
│   └── components/                          ← ~10 файлов правок
├── patches/                                 ← из patch_cc_gui
│   └── 0001-dynamic-capabilities-webview.patch
├── PLAN.md                                  ← этот файл
└── README.md                                ← обновить
```
