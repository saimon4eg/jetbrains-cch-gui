import { STORAGE_KEYS } from '../types/provider';

export interface ModelCapabilitiesEntry {
  supports_1m?: boolean;
  reasoning_levels?: string[];
  actual_model?: string;
  context_window?: number;
  context_window_label?: string;
  [key: string]: unknown;
}

interface ModelCapabilitiesPayload {
  claude_messages?: Record<string, ModelCapabilitiesEntry>;
  codex_chat?: Record<string, ModelCapabilitiesEntry>;
  hermes_messages?: Record<string, ModelCapabilitiesEntry>;
}

interface ModelSelectionState {
  claudeModel?: string;
  codexModel?: string;
  longContextEnabled?: boolean;
}

const MODEL_SELECTION_STATE_KEY = 'model-selection-state';
const ONE_M_SUFFIX_RE = /\[1m\]$/i;
const CONTEXT_SUFFIX_RE = /\[(?:1m|\d+(?:\.\d+)?[km])\]$/i;

function readPayload(): ModelCapabilitiesPayload {
  try {
    const raw = localStorage.getItem(STORAGE_KEYS.MODEL_CAPABILITIES);
    if (!raw) {
      return {};
    }
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === 'object' ? parsed as ModelCapabilitiesPayload : {};
  } catch {
    return {};
  }
}

function readModelSelectionState(): ModelSelectionState {
  try {
    const raw = localStorage.getItem(MODEL_SELECTION_STATE_KEY);
    if (!raw) {
      return {};
    }
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === 'object' ? parsed as ModelSelectionState : {};
  } catch {
    return {};
  }
}

function stripOne1MSuffix(modelId: string): string {
  return modelId.replace(ONE_M_SUFFIX_RE, '');
}

function stripAllContextSuffixes(modelId: string): string {
  let current = modelId;
  while (CONTEXT_SUFFIX_RE.test(current)) {
    current = current.replace(CONTEXT_SUFFIX_RE, '');
  }
  return current;
}

function buildLookupCandidates(modelId: string | undefined | null): string[] {
  if (!modelId || typeof modelId !== 'string') {
    return [];
  }

  const candidates = [
    modelId,
    stripOne1MSuffix(modelId),
    stripAllContextSuffixes(modelId),
    stripAllContextSuffixes(stripOne1MSuffix(modelId)),
  ].filter(Boolean);

  return [...new Set(candidates)];
}

function findEntry(
  bucket: Record<string, ModelCapabilitiesEntry> | undefined,
  modelId: string | undefined | null,
): ModelCapabilitiesEntry | undefined {
  if (!bucket || typeof bucket !== 'object') {
    return undefined;
  }

  for (const candidate of buildLookupCandidates(modelId)) {
    const entry = bucket[candidate];
    if (entry && typeof entry === 'object') {
      return entry;
    }
  }

  return undefined;
}

export function getClaudeModelCapabilities(modelId: string | undefined | null): ModelCapabilitiesEntry | undefined {
  return findEntry(readPayload().claude_messages, modelId);
}

export function getCodexModelCapabilities(modelId: string | undefined | null): ModelCapabilitiesEntry | undefined {
  return findEntry(readPayload().codex_chat, modelId);
}

export function getClaudeSupports1M(modelId: string | undefined | null): boolean | undefined {
  const entry = getClaudeModelCapabilities(modelId);
  return typeof entry?.supports_1m === 'boolean' ? entry.supports_1m : undefined;
}

export function getClaudeReasoningLevels(modelId: string | undefined | null): string[] | undefined {
  const entry = getClaudeModelCapabilities(modelId);
  if (!entry || !Array.isArray(entry.reasoning_levels)) {
    return undefined;
  }
  return entry.reasoning_levels.filter((value): value is string => typeof value === 'string' && value.trim().length > 0);
}

export function getModelContextWindow(
  provider: 'claude' | 'codex',
  modelId: string | undefined | null,
): number | undefined {
  const entry = provider === 'claude'
    ? getClaudeModelCapabilities(modelId)
    : getCodexModelCapabilities(modelId);
  return typeof entry?.context_window === 'number' && isFinite(entry.context_window)
    ? entry.context_window
    : undefined;
}

export function getSelectedModelContextWindow(provider: 'claude' | 'codex'): number | undefined {
  const state = readModelSelectionState();
  const modelId = provider === 'claude' ? state.claudeModel : state.codexModel;
  const window = getModelContextWindow(provider, modelId);
  return window != null ? window : undefined;
}
