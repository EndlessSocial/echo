// src/services/keyService.ts — Schnorr key pair management (secp256k1)
import { schnorr } from '@noble/curves/secp256k1.js';
import { bytesToHex, hexToBytes } from '@noble/hashes/utils';
import { StorageService } from './storageService';
import { CryptoService } from './cryptoService';
import type { StoredKeyPair } from '../types/nostr';

export class KeyService {
  private static readonly KEYPAIR_META_KEY = 'nostr-keypair';
  private static cachedKeyPair: StoredKeyPair | null = null;
  private static pendingKeyPair: Promise<StoredKeyPair> | null = null;
  private static readonly WRAP_META_KEY = 'nostr-keypair-wrap';

  // ── At-rest protection ─────────────────────────────────────────────────────
  // The private key is stored AES-GCM-encrypted under a non-extractable
  // WebCrypto key that itself lives in IndexedDB. Copying the profile files or
  // a backup of them no longer yields the hex key. Script running in the page
  // can still use it, so this does not defend against XSS.

  private static async getWrapKey(): Promise<CryptoKey | null> {
    try {
      if (!globalThis.crypto?.subtle) return null;
      const isKey = (v: unknown): v is CryptoKey => !!v && typeof v === 'object' && 'algorithm' in v;
      const existing = await StorageService.getMetadata(this.WRAP_META_KEY);
      if (isKey(existing)) return existing;
      // Create under a cross-tab lock and re-check inside it: two tabs minting
      // different wrap keys would leave one tab's wrapped identity undecryptable.
      const create = async (): Promise<CryptoKey | null> => {
        const again = await StorageService.getMetadata(this.WRAP_META_KEY);
        if (isKey(again)) return again;
        const key = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);
        await StorageService.setMetadata(this.WRAP_META_KEY, key);
        const reread = await StorageService.getMetadata(this.WRAP_META_KEY);
        return isKey(reread) ? reread : null;
      };
      const locks = typeof navigator !== 'undefined' ? navigator.locks : undefined;
      return locks ? await locks.request('interpoll-keywrap-init', create) : await create();
    } catch {
      return null; // CryptoKey not storable here: fall back to plaintext storage.
    }
  }

  /** Persist a key pair, encrypting the private key when the platform allows. */
  private static async persist(keyPair: StoredKeyPair): Promise<void> {
    const wrapKey = await this.getWrapKey();
    if (wrapKey) {
      try {
        const iv = crypto.getRandomValues(new Uint8Array(12));
        const ct = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, wrapKey, new Uint8Array(hexToBytes(keyPair.privateKey))));
        await StorageService.setMetadata(this.KEYPAIR_META_KEY, {
          publicKey: keyPair.publicKey,
          createdAt: keyPair.createdAt,
          wrapped: { v: 1, iv: bytesToHex(iv), ct: bytesToHex(ct) },
        });
        return;
      } catch { /* fall through to plaintext */ }
    }
    await StorageService.setMetadata(this.KEYPAIR_META_KEY, keyPair);
  }

  /** Read the stored pair, unwrapping and migrating legacy plaintext. Never generates. */
  static async readStoredKeyPair(): Promise<StoredKeyPair | null> {
    const stored = await StorageService.getMetadata(this.KEYPAIR_META_KEY);
    if (!stored?.publicKey) return null;
    if (typeof stored.privateKey === 'string' && stored.privateKey) {
      const pair = stored as StoredKeyPair;
      await this.persist(pair).catch(() => {}); // migrate to wrapped form
      return pair;
    }
    if (stored.wrapped?.ct) {
      const wrapKey = await this.getWrapKey();
      if (!wrapKey) throw new Error('KEY_UNWRAP_UNAVAILABLE');
      const pt = await crypto.subtle.decrypt(
        { name: 'AES-GCM', iv: new Uint8Array(hexToBytes(stored.wrapped.iv)) }, wrapKey, new Uint8Array(hexToBytes(stored.wrapped.ct)),
      );
      const privateKey = bytesToHex(new Uint8Array(pt));
      if (this.getPublicKey(privateKey) !== stored.publicKey) throw new Error('KEY_UNWRAP_MISMATCH');
      return { privateKey, publicKey: stored.publicKey, createdAt: stored.createdAt };
    }
    return null;
  }

  // Generate a new 32-byte random private key (hex)
  static generatePrivateKey(): string {
    const privateKeyBytes = crypto.getRandomValues(new Uint8Array(32));
    return bytesToHex(privateKeyBytes);
  }

  // Derive the x-only public key from a private key
  static getPublicKey(privateKey: string): string {
    return bytesToHex(schnorr.getPublicKey(hexToBytes(privateKey)));
  }

  // Generate a fresh key pair, store it, and return it
  static async generateAndStoreKeyPair(): Promise<StoredKeyPair> {
    const privateKey = this.generatePrivateKey();
    const publicKey = this.getPublicKey(privateKey);
    const keyPair: StoredKeyPair = { privateKey, publicKey, createdAt: Date.now() };

    await this.persist(keyPair);
    this.cachedKeyPair = keyPair;

    return keyPair;
  }

  // Retrieve the stored key pair, generating one if none exists
  static async getKeyPair(): Promise<StoredKeyPair> {
    if (this.cachedKeyPair) return this.cachedKeyPair;

    // Share one load-or-generate across concurrent callers: on first run several
    // callers race here, and each would otherwise mint and store its own identity.
    if (!this.pendingKeyPair) {
      this.pendingKeyPair = this.loadOrGenerateKeyPair().finally(() => {
        this.pendingKeyPair = null;
      });
    }
    return this.pendingKeyPair;
  }

  private static async loadOrGenerateKeyPair(): Promise<StoredKeyPair> {
    const run = async (): Promise<StoredKeyPair> => {
      const stored = await StorageService.getMetadata(this.KEYPAIR_META_KEY);
      if (stored?.publicKey && (stored.privateKey || stored.wrapped)) {
        // A wrapped key that fails to unwrap must throw, never be replaced by a
        // freshly generated identity.
        const pair = await this.readStoredKeyPair();
        if (!pair) throw new Error('KEY_UNREADABLE');
        this.cachedKeyPair = pair;
        return pair;
      }
      return this.generateAndStoreKeyPair();
    };

    // Serialise across tabs too: a second tab re-reads storage inside the lock
    // and picks up the first tab's key instead of overwriting it.
    const locks = typeof navigator !== 'undefined' ? navigator.locks : undefined;
    return locks ? locks.request('interpoll-keypair-init', run) : run();
  }

  // Get just the public key (safe to share)
  static async getPublicKeyHex(): Promise<string> {
    const keyPair = await this.getKeyPair();
    return keyPair.publicKey;
  }

  // Get just the private key (internal use only)
  static async getPrivateKeyHex(): Promise<string> {
    const keyPair = await this.getKeyPair();
    return keyPair.privateKey;
  }

  // Import an existing private key (e.g. from backup)
  static async importPrivateKey(privateKeyHex: string): Promise<StoredKeyPair> {
    if (!/^[0-9a-f]{64}$/i.test(privateKeyHex)) {
      throw new Error('Invalid private key format: must be 64 hex characters');
    }

    const publicKey = this.getPublicKey(privateKeyHex);
    const keyPair: StoredKeyPair = {
      privateKey: privateKeyHex.toLowerCase(),
      publicKey,
      createdAt: Date.now(),
    };

    await this.persist(keyPair);
    this.cachedKeyPair = keyPair;

    return keyPair;
  }

  // ── Portable-identity backup/restore ───────────────────────────────────────
  // The keypair is the portable protocol identity. These let a user carry it to
  // another device/browser (the private key never leaves the device otherwise).

  // Export the raw private key (hex) for backup. Handle with care — full identity.
  static async exportPrivateKey(): Promise<string> {
    return this.getPrivateKeyHex();
  }

  // Export the identity as a 24-word BIP-39 recovery phrase (human-copyable backup).
  static async exportMnemonic(): Promise<string> {
    const privateKey = await this.getPrivateKeyHex();
    return CryptoService.privateKeyToMnemonic(privateKey);
  }

  // Restore identity from a 24-word recovery phrase produced by exportMnemonic().
  static async importFromMnemonic(mnemonic: string): Promise<StoredKeyPair> {
    const privateKey = CryptoService.mnemonicToPrivateKey(mnemonic);
    return this.importPrivateKey(privateKey);
  }

  // Check if a key pair already exists
  static async hasKeyPair(): Promise<boolean> {
    if (this.cachedKeyPair) return true;
    const stored = await StorageService.getMetadata(this.KEYPAIR_META_KEY);
    return !!(stored && (stored.privateKey || stored.wrapped));
  }

  // Clear in-memory cache
  static clearCache(): void {
    this.cachedKeyPair = null;
  }
}
