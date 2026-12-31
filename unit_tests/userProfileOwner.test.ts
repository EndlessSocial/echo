import { beforeEach, describe, expect, it, vi } from 'vitest';

const nodes: Record<string, any> = {};
vi.mock('../src/services/gunService', () => {
  const node = (path: string): any => ({ get: (k: string) => node(path ? `${path}/${k}` : k), once: (cb: any) => cb(nodes[path]) });
  return { GUN_NAMESPACE: 'v5', GunService: { getGun: () => node(''), onReconnect: () => () => {} } };
});
import { UserService } from '../src/services/userService';
import { CryptoService } from '../src/services/cryptoService';
import { generateKeyPair } from '../shared-validation/signatures.js';

const aliceKeys = generateKeyPair(), malloryKeys = generateKeyPair();
const alice = aliceKeys.publicKey, mallory = malloryKeys.publicKey, device = 'c'.repeat(64);
/** A profile correctly signed by its own key, as UserService writes it (keys in sorted order). */
function profile(keys: { publicKey: string; privateKey: string }) {
  const body = { id: keys.publicKey, publicKey: keys.publicKey, username: 'x' };
  const canonical = JSON.stringify(body);
  return { ...body, _hash: CryptoService.hash(canonical), _pub: keys.publicKey, _sig: CryptoService.sign(canonical, keys.privateKey) };
}

describe('profile ownership', () => {
  beforeEach(() => { for (const k of Object.keys(nodes)) delete nodes[k]; vi.spyOn(console, 'warn').mockImplementation(() => {}); });

  it('accepts a profile only from the key it was looked up by', async () => {
    nodes[`users/${alice}`] = profile(aliceKeys);
    expect((await UserService.getUser(alice))?.publicKey).toBe(alice);
    nodes[`users/${alice}`] = profile(malloryKeys);
    expect(await UserService.getUser(alice)).toBeNull();
  });

  it('reads an old device-id node only for the key it is meant to belong to', async () => {
    nodes[`users/${device}`] = profile(aliceKeys);
    expect(await UserService.getUser(device)).toBeNull();
    expect((await UserService.getUser(device, alice))?.publicKey).toBe(alice);
    expect(await UserService.getUser(device, mallory)).toBeNull();
  });
});
