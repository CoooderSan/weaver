import type { RuntimeAgentCatalog } from './contracts';

/** Missing capability retains the version-one declarative contract. */
export function supportsDeclaration(composition: RuntimeAgentCatalog['compositions'][number]): boolean {
  return composition.publicationMode !== 'prebuilt-only';
}

export function declarativeInstalledAgents(catalog: RuntimeAgentCatalog): RuntimeAgentCatalog['prebuiltAgents'] {
  return catalog.prebuiltAgents.filter(({ artifact }) => catalog.compositions.some((composition) =>
    composition.compositionId === artifact.manifest.compositionId
    && composition.runtimeReleaseDigest === artifact.manifest.runtimeReleaseDigest
    && supportsDeclaration(composition)));
}
