#!/usr/bin/env node
/**
 * Startup boundary for a provider-neutral Agent/plugin development run.
 *
 * The Ops launcher intentionally owns an Ops composition and therefore must
 * not become the place where every future Agent is hard-coded.  This module
 * only resolves the Agent module and host capability registrations injected by
 * the process owner.  It never discovers providers, credentials or SDKs.
 * The returned binding can be passed to
 * `createProviderNeutralDevelopmentAgentRuntime` by a composition root.
 */
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const MAX_JSON_BYTES = 64 * 1024;
const MAX_CAPABILITIES = 128;
const IDENTIFIER = /^[A-Za-z][A-Za-z0-9_.:-]{0,63}$/u;
const CAPABILITY_ID = /^(?=.{1,128}$)[A-Za-z0-9][A-Za-z0-9_.:-]{0,62}(?:\/[A-Za-z0-9][A-Za-z0-9_.:-]{0,62})*$/u;
const DIGEST = /^sha256:[a-f0-9]{64}$/u;
const KINDS = new Set(['tool', 'mcp', 'skill', 'extension', 'subagent', 'background', 'code-mode']);

/**
 * @typedef {{kind: string, id: string, digest: `sha256:${string}`, operations: readonly string[]}} ProviderNeutralCapabilityBinding
 * @typedef {{modulePath: string, exportName: string, runtimeReleaseDigest?: `sha256:${string}`, compositionId?: string, capabilities: readonly ProviderNeutralCapabilityBinding[]}} ProviderNeutralAgentBinding
 */

/**
 * Read the explicit Agent/plugin process contract.
 *
 * `WEAVER_PI_AGENT_PLUGIN_MODULE` is a path to a built module exporting a
 * provider-neutral plugin (default export unless overridden).  Capability
 * registrations are host-owned metadata supplied as bounded JSON.  Unknown
 * fields, malformed identities and duplicate registrations fail closed.
 */
export function resolveProviderNeutralAgentBinding(environment = process.env) {
  const configuredPath = requireText(environment.WEAVER_PI_AGENT_PLUGIN_MODULE, 'WEAVER_PI_AGENT_PLUGIN_MODULE');
  if (configuredPath.includes('\0')) throw new Error('WEAVER_PI_AGENT_PLUGIN_MODULE contains a NUL byte');
  const modulePath = resolve(configuredPath);
  const exportName = environment.WEAVER_PI_AGENT_PLUGIN_EXPORT ?? 'default';
  if (!IDENTIFIER.test(exportName)) throw new Error('WEAVER_PI_AGENT_PLUGIN_EXPORT is invalid');
  const runtimeReleaseDigest = optionalDigest(environment.WEAVER_PI_AGENT_RUNTIME_RELEASE_DIGEST, 'WEAVER_PI_AGENT_RUNTIME_RELEASE_DIGEST');
  const compositionId = optionalCapabilityId(environment.WEAVER_PI_AGENT_COMPOSITION_ID, 'WEAVER_PI_AGENT_COMPOSITION_ID');
  const capabilities = parseCapabilityBindings(environment.WEAVER_PI_AGENT_CAPABILITIES_JSON);
  return Object.freeze({ modulePath, exportName, ...(runtimeReleaseDigest === undefined ? {} : { runtimeReleaseDigest }), ...(compositionId === undefined ? {} : { compositionId }), capabilities });
}

/**
 * Load and validate the plugin module selected by a binding.  The importer is
 * injectable to keep this boundary deterministic in tests.  No executable
 * capability is created here; the composition root still has to map the
 * plugin declarations to these host registrations.
 */
export async function loadProviderNeutralAgentPlugin(binding, importer = (specifier) => import(specifier)) {
  if (!binding || typeof binding !== 'object' || typeof binding.modulePath !== 'string') throw new TypeError('provider-neutral Agent binding is required');
  if (typeof importer !== 'function') throw new TypeError('provider-neutral Agent module importer is required');
  const loaded = await importer(pathToFileURL(binding.modulePath).href);
  const plugin = loaded?.[binding.exportName];
  assertPluginShape(plugin);
  const document = plugin.publication.document;
  if (binding.runtimeReleaseDigest !== undefined && document.runtimeReleaseDigest !== binding.runtimeReleaseDigest) throw new Error('provider-neutral Agent runtime release digest does not match startup binding');
  if (binding.compositionId !== undefined && document.compositionId !== binding.compositionId) throw new Error('provider-neutral Agent composition id does not match startup binding');
  const declarations = new Map(plugin.capabilities.map((capability) => [capability.name, capability]));
  for (const name of document.tools) if (!declarations.has(name)) throw new Error(`provider-neutral Agent tool is missing from plugin capabilities: ${name}`);
  if (declarations.size !== document.tools.length) throw new Error('provider-neutral Agent plugin declares capabilities outside its published tool list');
  const registeredIds = new Set(binding.capabilities.map((capability) => capability.id));
  for (const declaration of declarations.values()) {
    // Capability ids are host identities, not tool names. Every executable
    // plugin declaration must be explicitly admitted by the startup binding;
    // an unbound declaration would otherwise fail only after Pi starts.
    if (!registeredIds.has(declaration.capabilityId)) throw new Error(`provider-neutral Agent capability is not admitted by startup binding: ${declaration.capabilityId}`);
  }
  return Object.freeze({ plugin, binding });
}

function parseCapabilityBindings(serialized) {
  if (serialized === undefined || serialized.trim() === '') return Object.freeze([]);
  if (Buffer.byteLength(serialized, 'utf8') > MAX_JSON_BYTES) throw new Error('WEAVER_PI_AGENT_CAPABILITIES_JSON exceeds the bounded input limit');
  let parsed;
  try { parsed = JSON.parse(serialized); } catch { throw new Error('WEAVER_PI_AGENT_CAPABILITIES_JSON must be valid JSON'); }
  if (!Array.isArray(parsed) || parsed.length > MAX_CAPABILITIES) throw new Error('WEAVER_PI_AGENT_CAPABILITIES_JSON must be a bounded array');
  const seen = new Set();
  const capabilities = parsed.map((candidate, index) => {
    if (candidate === null || typeof candidate !== 'object' || Array.isArray(candidate)) throw new Error(`provider-neutral capability ${index} is invalid`);
    const keys = Object.keys(candidate).sort();
    if (keys.some((key) => !['kind', 'id', 'digest', 'operations'].includes(key))) throw new Error(`provider-neutral capability ${index} contains unsupported fields`);
    if (!KINDS.has(candidate.kind) || !CAPABILITY_ID.test(candidate.id) || !DIGEST.test(candidate.digest)) throw new Error(`provider-neutral capability ${index} identity is invalid`);
    if (!Array.isArray(candidate.operations) || candidate.operations.length === 0 || candidate.operations.some((operation) => !IDENTIFIER.test(operation)) || new Set(candidate.operations).size !== candidate.operations.length) throw new Error(`provider-neutral capability ${index} operations are invalid`);
    const key = `${candidate.kind}\u0000${candidate.id}`;
    if (seen.has(key)) throw new Error(`provider-neutral capability is duplicated: ${candidate.kind}/${candidate.id}`);
    seen.add(key);
    return Object.freeze({ kind: candidate.kind, id: candidate.id, digest: candidate.digest, operations: Object.freeze([...candidate.operations]) });
  });
  return Object.freeze(capabilities);
}

function assertPluginShape(plugin) {
  if (!plugin || typeof plugin !== 'object' || !plugin.publication || !plugin.publication.document || !Array.isArray(plugin.publication.document.tools) || !Array.isArray(plugin.capabilities)) throw new Error('provider-neutral Agent plugin export is invalid');
  if (plugin.publication.document.kind !== 'agent-data' || typeof plugin.publication.document.compositionId !== 'string' || !DIGEST.test(plugin.publication.document.runtimeReleaseDigest)) throw new Error('provider-neutral Agent plugin publication is invalid');
  const names = plugin.capabilities.map((capability) => capability?.name);
  if (names.some((name) => typeof name !== 'string') || new Set(names).size !== names.length) throw new Error('provider-neutral Agent plugin capabilities are invalid');
}

function requireText(value, name) {
  if (typeof value !== 'string' || value.trim() === '') throw new Error(`${name} is required`);
  return value.trim();
}

function optionalDigest(value, name) {
  if (value === undefined || value.trim() === '') return undefined;
  if (!DIGEST.test(value.trim())) throw new Error(`${name} is invalid`);
  return value.trim();
}

function optionalCapabilityId(value, name) {
  if (value === undefined || value.trim() === '') return undefined;
  if (!CAPABILITY_ID.test(value.trim())) throw new Error(`${name} is invalid`);
  return value.trim();
}

export { MAX_JSON_BYTES };
