import test from 'node:test';
import assert from 'node:assert/strict';
import {
  assertEmptyCacheHost, artifactLoad, assertColdLoad, assertWarmLoad,
} from './smoke-kubernetes-turns-assert.mjs';

function host({ cacheDir = '/data/code-cache', dataDir = '/data', empty = true } = {}) {
  const volume = name => empty ? { name, emptyDir: { sizeLimit: '1Gi' } } : { name, persistentVolumeClaim: { claimName: name } };
  return {
    metadata: { labels: { 'weaver83-disposable': 'true' } },
    spec: {
      replicas: 1,
      template: {
        spec: {
          containers: [{
            env: [
              { name: 'WEAVER_ARTIFACT_CACHE_DIR', value: cacheDir },
              { name: 'WEAVER_DATA_DIR', value: dataDir },
            ],
            volumeMounts: [
              { name: 'data', mountPath: '/data' },
              { name: 'code-cache', mountPath: '/data/code-cache' },
            ],
          }],
          volumes: [volume('data'), volume('code-cache')],
        },
      },
    },
  };
}

test('emptyDir cache and data are required', () => {
  const mounts = assertEmptyCacheHost(host());
  assert.equal(mounts.cacheDir, '/data/code-cache');
  assert.equal(mounts.cacheMount, 'code-cache');
  assert.throws(() => assertEmptyCacheHost(host({ empty: false })), /emptyDir/);
  const two = host();
  two.spec.replicas = 2;
  assert.throws(() => assertEmptyCacheHost(two), /single replica/);
});

test('sidecar next to the Host does not hide the cache mount', () => {
  const fixture = host();
  fixture.spec.template.spec.containers.push({ name: 'fixture', env: [], volumeMounts: [] });
  assert.equal(assertEmptyCacheHost(fixture).cacheMount, 'code-cache');
});

test('artifact load distinguishes cold and warm cache stats', () => {
  const digest = 'sha256:' + 'a'.repeat(64);
  const cold = artifactLoad([{ type: 'agent.artifact.loaded', payload: { digest, cache: { hits: 0, misses: 1 } } }], digest);
  assertColdLoad(cold);
  assert.throws(() => assertWarmLoad(cold), /warm/);
  const warm = artifactLoad([{ type: 'agent.artifact.loaded', payload: { digest, cache: { hits: 1, misses: 1 } } }], digest);
  assertWarmLoad(warm);
});
