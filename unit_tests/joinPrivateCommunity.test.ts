import { describe, it, expect, vi, beforeEach } from 'vitest';

// Key vault + Gun stubs: we only care that the invite-link key is imported.
const stored: any[] = [];
vi.mock('../src/services/keyVaultService', () => ({
  KeyVaultService: {
    getKey: vi.fn(async () => undefined),
    storeKey: vi.fn(async (e: any) => { stored.push(e); }),
    hasKey: vi.fn(async () => false),
  },
}));

import { CommunityService } from '../src/services/communityService';
import { EncryptionService } from '../src/services/encryptionService';

describe('joining a private community from an invite link', () => {
  beforeEach(() => { stored.length = 0; vi.restoreAllMocks(); });

  it('imports the fragment key so the community can be decrypted', async () => {
    const key = await EncryptionService.generateKey();
    const meta = { name: 'secret-club', displayName: 'Secret Club', description: 'd', rules: [] };
    const encryptedMeta = await EncryptionService.encrypt(JSON.stringify(meta), key);
    vi.spyOn(CommunityService, 'getCommunity').mockResolvedValue({ id: 'c-1', encryptedMeta, memberCount: 1 } as any);
    vi.spyOn(CommunityService as any, 'put').mockResolvedValue(undefined);
    vi.spyOn(CommunityService as any, 'getCommunityNode').mockReturnValue({ get: () => ({}) });

    const fragmentKey = await EncryptionService.exportKeyAsBase64Url(key);
    await CommunityService.joinPrivateCommunity('c-1', fragmentKey, 'invite');

    expect(stored).toHaveLength(1);
    expect(stored[0]).toMatchObject({ id: 'c-1', type: 'community', method: 'invite', label: 'Secret Club' });
    const roundTrip = await EncryptionService.importKey(stored[0].key);
    expect(JSON.parse(await EncryptionService.decrypt(encryptedMeta, roundTrip)).name).toBe('secret-club');
  });

  it('rejects a wrong key instead of storing it', async () => {
    const key = await EncryptionService.generateKey();
    const encryptedMeta = await EncryptionService.encrypt(JSON.stringify({ name: 'x', displayName: 'x', description: '', rules: [] }), key);
    vi.spyOn(CommunityService, 'getCommunity').mockResolvedValue({ id: 'c-2', encryptedMeta, memberCount: 1 } as any);
    const wrong = await EncryptionService.exportKeyAsBase64Url(await EncryptionService.generateKey());
    await expect(CommunityService.joinPrivateCommunity('c-2', wrong, 'invite')).rejects.toThrow(/Invalid key/);
    expect(stored).toHaveLength(0);
  });
});
