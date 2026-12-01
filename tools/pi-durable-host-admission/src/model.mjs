/**
 * Model ports for the isolated host.
 *
 * - `createStubModels`: a plain Models stub for the HTTP surface smoke.
 * - `createTranscriptFaux`: a pi-ai faux provider that answers with the number
 *   of user turns it has seen and optionally dumps each request context, which
 *   lets a smoke prove cross-turn context from shared conversation storage.
 *
 * A production host must bind a real host-owned Models port instead.
 */
import { mkdirSync, writeFileSync } from "node:fs";
import { createModels } from "@earendil-works/pi-ai/models";
import { fauxAssistantMessage, fauxProvider } from "@earendil-works/pi-ai/providers/faux";

const STUB_MODEL = Object.freeze({
  provider: "stub",
  modelId: "stub-1",
  api: "stub",
  contextWindow: 128000,
  maxTokens: 4096,
  reasoning: false,
});

function stubAssistant(text) {
  return {
    role: "assistant",
    provider: "stub",
    modelId: "stub-1",
    content: [{ type: "text", text }],
    stopReason: "stop",
    timestamp: Date.now(),
    usage: { input: 1, output: 1, total: 2 },
  };
}

export function createStubModels(answerText = "stub answer") {
  return {
    getModel: (provider, modelId) =>
      provider === STUB_MODEL.provider && modelId === STUB_MODEL.modelId ? STUB_MODEL : undefined,
    getModels: () => [STUB_MODEL],
    getProviders: () => [],
    getProvider: () => undefined,
    getModelsOfType: () => [STUB_MODEL],
    getModelOfType: () => STUB_MODEL,
    getAllModels: () => [STUB_MODEL],
    refresh: async () => ({}),
    checkAuth: async () => undefined,
    getAvailable: async () => [STUB_MODEL],
    getAvailableOfType: async () => [STUB_MODEL],
    completeSimple: async () => stubAssistant(answerText),
    streamSimple: () => {
      const message = stubAssistant(answerText);
      const events = (async function* () {
        yield { type: "done", partial: message };
      })();
      events.result = async () => message;
      return events;
    },
    fetchDeferred: async () => undefined,
    cancelDeferred: async () => undefined,
  };
}

export function createTranscriptFaux(dumpDir) {
  const faux = fauxProvider();
  const models = createModels();
  models.setProvider(faux.provider);
  const model = faux.getModel();
  if (dumpDir) mkdirSync(dumpDir, { recursive: true });
  let calls = 0;
  faux.setResponses([(context) => {
    calls += 1;
    if (dumpDir) {
      writeFileSync(`${dumpDir}/call-${Date.now()}-${calls}.json`, JSON.stringify(context, null, 2));
    }
    const messages = context?.messages ?? [];
    const userTurns = messages.filter((message) => message?.role === "user").length;
    return fauxAssistantMessage(`answer-${userTurns}`);
  }]);
  return { models, modelRef: { provider: model.provider, modelId: model.id } };
}
