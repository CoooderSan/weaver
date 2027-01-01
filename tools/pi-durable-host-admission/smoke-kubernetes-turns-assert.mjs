/** Shared #81 checks for a disposable single-replica Host Deployment. */
import assert from 'node:assert/strict';

export function envValue(container, name) {
  return (container.env ?? []).find(item => item.name === name)?.value;
}

export function volumeForMount(host, mount) {
  return (host.spec?.template?.spec?.volumes ?? []).find(volume => volume.name === mount?.name);
}

export function mountForPath(container, path) {
  return (container.volumeMounts ?? [])
    .filter(item => path === item.mountPath || path.startsWith(item.mountPath + '/'))
    .sort((a, b) => b.mountPath.length - a.mountPath.length)[0];
}

/** Cache and journal workspace must be per-Pod emptyDir so a replacement has no local snapshot. */
export function assertEmptyCacheHost(host) {
  assert.equal(host.metadata?.labels?.['weaver83-disposable'], 'true', 'disposable Host label');
  assert.equal(host.spec?.replicas, 1, 'disposable Host must be a single replica');
  const containers = host.spec?.template?.spec?.containers ?? [];
  const container = containers.find(item => envValue(item, 'WEAVER_ARTIFACT_CACHE_DIR'))
    ?? containers[0];
  assert.ok(container, 'Host container missing');
  const cacheDir = envValue(container, 'WEAVER_ARTIFACT_CACHE_DIR');
  assert.match(cacheDir ?? '', /^\/.+/);
  const cacheMount = mountForPath(container, cacheDir);
  assert.ok(cacheMount, 'WEAVER_ARTIFACT_CACHE_DIR must be a volume mount');
  assert.ok(volumeForMount(host, cacheMount)?.emptyDir, 'artifact cache must be emptyDir');
  const dataMount = mountForPath(container, envValue(container, 'WEAVER_DATA_DIR') ?? '/data');
  assert.ok(dataMount, 'Host data directory must be a volume mount');
  assert.ok(volumeForMount(host, dataMount)?.emptyDir, 'Host data must be emptyDir');
  return { cacheDir, cacheMount: cacheMount.name, dataMount: dataMount.name };
}

export function artifactLoad(events, digest) {
  const loaded = (events ?? []).filter(event => event.type === 'agent.artifact.loaded');
  assert.equal(loaded.length, 1, 'expected one agent.artifact.loaded');
  assert.equal(loaded[0].payload?.digest, digest);
  const cache = loaded[0].payload?.cache ?? {};
  assert.ok(Number.isInteger(cache.hits) && Number.isInteger(cache.misses));
  return loaded[0].payload;
}

export function assertColdLoad(payload) {
  assert.ok(payload.cache.misses >= 1, 'empty cache must download');
}

export function assertWarmLoad(payload) {
  assert.ok(payload.cache.hits >= 1, 'warm replica must reuse the snapshot');
}
