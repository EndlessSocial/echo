import { StorageService } from './storageService';
import type { StoredEncryptionKey } from '../types/encryption';

export class KeyVaultService {
  private static readonly STORE_NAME = 'encryption-keys';

  /** Store an encryption key for a community or chat room */
  static async storeKey(entry: StoredEncryptionKey): Promise<void> {
    const db = await StorageService.getDB();
    await db.put(this.STORE_NAME, entry);
  }

  /** Retrieve a stored encryption key by id (communityId or roomId) */
  static async getKey(id: string): Promise<StoredEncryptionKey | undefined> {
    // IndexedDB throws DataError on non-string/empty keys; treat those as "no key".
    if (typeof id !== 'string' || id.length === 0) return undefined;
    const db = await StorageService.getDB();
    return db.get(this.STORE_NAME, id);
  }

  /** Check if a key exists for the given id */
  static async hasKey(id: string): Promise<boolean> {
    const key = await this.getKey(id);
    return key !== undefined;
  }

  /** Remove a stored key */
  static async removeKey(id: string): Promise<void> {
    const db = await StorageService.getDB();
    await db.delete(this.STORE_NAME, id);
  }

  /** List all stored encryption keys */
  static async listKeys(): Promise<StoredEncryptionKey[]> {
    const db = await StorageService.getDB();
    return db.getAll(this.STORE_NAME);
  }

  /** List keys filtered by type */
  static async listKeysByType(type: StoredEncryptionKey['type']): Promise<StoredEncryptionKey[]> {
    const all = await this.listKeys();
    return all.filter(k => k.type === type);
  }

  /** Export all keys as a JSON string (for backup) */
  static async exportKeys(): Promise<string> {
    const keys = await this.listKeys();
    return JSON.stringify(keys);
  }

  /** Import keys from a JSON string (from backup). Merges with existing keys. */
  static async importKeys(json: string): Promise<number> {
    let parsed: unknown;
    try { parsed = JSON.parse(json); } catch { throw new Error('Invalid key backup format'); }
    if (!Array.isArray(parsed)) throw new Error('Invalid key backup format');
    const db = await StorageService.getDB();
    let imported = 0;
    for (const raw of parsed) {
      const key = KeyVaultService.sanitizeEntry(raw);
      if (!key) continue;
      await db.put(this.STORE_NAME, key);
      imported++;
    }
    return imported;
  }

  /** Accept only well-formed entries: a raw AES-256 key (32 bytes of base64),
   *  a bounded id, a known type/method. Unknown fields are dropped. */
  static sanitizeEntry(raw: unknown): StoredEncryptionKey | null {
    if (!raw || typeof raw !== 'object') return null;
    const r = raw as Record<string, unknown>;
    const types = ['community', 'chatroom', 'server'] as const;
    const methods = ['invite', 'password'] as const;
    if (typeof r.id !== 'string' || !/^\S{1,200}$/.test(r.id)) return null;
    if (!types.includes(r.type as any)) return null;
    if (typeof r.key !== 'string' || !/^[A-Za-z0-9+/_-]{42,44}={0,2}$/.test(r.key)) return null;
    try {
      const bin = atob(r.key.replace(/-/g, '+').replace(/_/g, '/'));
      if (bin.length !== 32) return null;
    } catch { return null; }
    return {
      id: r.id,
      type: r.type as StoredEncryptionKey['type'],
      key: r.key,
      method: methods.includes(r.method as any) ? r.method as StoredEncryptionKey['method'] : 'invite',
      label: typeof r.label === 'string' ? r.label.slice(0, 200) : '',
      joinedAt: typeof r.joinedAt === 'number' && Number.isFinite(r.joinedAt) ? r.joinedAt : Date.now(),
    };
  }

  /** Clear all stored encryption keys */
  static async clearAll(): Promise<void> {
    const db = await StorageService.getDB();
    await db.clear(this.STORE_NAME);
  }
}
