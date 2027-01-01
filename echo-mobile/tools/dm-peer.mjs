// The web client's own message encryption as a process, for testing that Android speaks the same
// protocol. Reads one JSON command per line, answers with one JSON line.
// Storage and the account key are replaced by memory; everything else is the real source.
import { build } from 'esbuild';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const stubs = {
  storageService: `
    const data = new Map(); const rows = new Map(); const copy = (v) => v == null ? v : structuredClone(v);
    const same = (a, b) => JSON.stringify(a ?? null) === JSON.stringify(b ?? null);
    export const StorageService = {
      async getMetadata(k) { return copy(data.get(k)); },
      async setMetadata(k, v) { data.set(k, copy(v)); },
      async getChatMessage(id) { return copy(rows.get(id)); },
      async compareAndSwapMetadata(changes, row) {
        if (!changes.every((c) => same(data.get(c.key), c.before))) return false;
        for (const c of changes) data.set(c.key, copy(c.after));
        if (row) rows.set(row.id, copy(row));
        return true;
      },
    };`,
  keyService: `
    import { schnorr } from '@noble/curves/secp256k1.js'; import { bytesToHex, hexToBytes } from '@noble/hashes/utils.js';
    export const KeyService = { getPublicKey: (k) => bytesToHex(schnorr.getPublicKey(hexToBytes(k))) };`,
  // Calls only need these two for sending, which the test does itself.
  gunService: 'export const GunService = {};',
  websocketService: 'export const WebSocketService = {};',
  webrtcService: 'export const WebRTCService = {};',
};
const entry = `
  export { getOrCreateAuthenticatedIdentityBundle, SignalSession, getSafetyNumber } from './src/services/signalProtocol.ts';
  export { verifyAuthenticatedBundle } from './src/services/dmIdentity.ts';
  export { envelopeDigest } from './src/services/dmDelivery.ts';
  export { KeyService } from './src/services/keyService.ts';
  export { EncryptionService } from './src/services/encryptionService.ts';
  export { SignalingService } from './src/services/signalingService.ts';
  export { GroupSecurity, sealTo, openSeal, joinContext, epochHash } from './src/services/groupSecurity.ts';`;
const { outputFiles } = await build({
  stdin: { contents: entry, resolveDir: root, loader: 'ts' }, bundle: true, write: false, format: 'esm', platform: 'node',
  alias: { '@': path.join(root, 'src') }, logLevel: 'error', external: ['crypto', 'buffer'],
  banner: { js: "import { createRequire } from 'node:module'; const require = createRequire(import.meta.url);" },
  plugins: [{ name: 'stubs', setup(b) {
    b.onLoad({ filter: /services\/(storageService|keyService|gunService|websocketService|webrtcService)\.ts$/ }, ({ path: p }) =>
      ({ contents: stubs[path.basename(p, '.ts')], loader: 'ts', resolveDir: root }));
  } }],
});
const web = await import('data:text/javascript;base64,' + Buffer.from(outputFiles[0].text).toString('base64'))
  .catch(async () => {
    // createRequire needs a file URL, which data: modules do not have.
    const { writeFileSync, mkdirSync } = await import('node:fs');
    const out = path.join(root, 'echo-mobile/app/build/dm-peer/peer.mjs');
    mkdirSync(path.dirname(out), { recursive: true });
    writeFileSync(out, outputFiles[0].text);
    return import(out);
  });

// Group rooms ask the key service for the current account.
const privateKey = process.argv[2];
const me = web.KeyService.getPublicKey(privateKey);
const own = () => web.getOrCreateAuthenticatedIdentityBundle(me, privateKey);
const sessions = new Map();
const session = (peer) => sessions.get(peer) ?? sessions.set(peer, new web.SignalSession(me, peer)).get(peer);
const group = async () => new web.GroupSecurity(await own());
const spaceKey = (key) => web.EncryptionService.importKey(key);
const commands = {
  spacePassword: async ({ password, id }) => ({ key: await web.EncryptionService.exportKey(await web.EncryptionService.deriveKeyFromPassword(password, id + 'interpoll-v2')) }),
  spaceOpen: async ({ key, sealed, tag, fields }) => {
    const k = await spaceKey(key);
    return { text: await web.EncryptionService.decrypt(sealed, k), valid: await web.EncryptionService.verifyAuthTag(k, tag, ...fields) };
  },
  spaceSeal: async ({ key, text, fields }) => {
    const k = await spaceKey(key);
    return { sealed: await web.EncryptionService.encrypt(text, k), tag: await web.EncryptionService.generateAuthTag(k, ...fields) };
  },
  roomCreate: async ({ name, description }) => ({ epoch: await (await group()).create(name, description) }),
  roomAdopt: async ({ epoch }) => { const s = await (await group()).adopt(epoch); return { name: s.info.name, members: s.epoch.members.length }; },
  roomAdd: async ({ room, member }) => ({ epoch: await (await group()).change(room, { add: member }) }),
  roomRemove: async ({ room, member }) => ({ epoch: await (await group()).change(room, { remove: member }) }),
  roomWrite: async ({ room, text, x }) => {
    const g = await group(); const envelope = await g.candidate(room, text, 'Web', x); await g.publishOwn(room, envelope); return { envelope };
  },
  roomRead: async ({ room, envelope }) => { const { row } = await (await group()).receive(room, envelope); return { text: row.text, name: row.senderName, ext: row.ext ?? null }; },
  sealJoin: async ({ to, room, id, text }) => ({ sealed: await web.sealTo(to, text, web.joinContext(room, id)) }),
  openJoin: async ({ sealed, room, id }) => ({ text: await web.openSeal(await own(), sealed, web.joinContext(room, id)) }),
  callSeal: async ({ to, kind, call, sdp, candidate, meta }) => {
    Object.assign(web.SignalingService, { myPubkey: me, myPrivkey: privateKey });
    return { envelope: web.SignalingService.buildEnvelope({ pubkey: to }, kind, { callId: call, sdp, candidate, meta }, 'web-peer') };
  },
  callOpen: async ({ envelope }) => ({ signal: web.SignalingService.verifyEnvelope(envelope) }),
  account: async () => ({ account: me }),
  bundle: async () => ({ bundle: (await own()).bundle }),
  encrypt: async ({ peer, text, bundle }) => ({ envelope: await session(peer).encrypt(text, await own(), bundle) }),
  decrypt: async ({ peer, envelope, bundle }) => {
    await web.verifyAuthenticatedBundle(bundle, peer);
    return { text: await session(peer).decrypt(envelope, await own(), bundle.ik, me) };
  },
  digest: async ({ id, sender, recipient, envelope }) => ({ digest: await web.envelopeDigest(id, sender, recipient, envelope) }),
  safety: async ({ theirs }) => ({ number: await web.getSafetyNumber((await own()).bundle.ikSignPub, theirs) }),
};
console.log(JSON.stringify({ ready: true }));
for await (const line of createInterface({ input: process.stdin })) {
  const command = JSON.parse(line);
  try { console.log(JSON.stringify(await commands[command.do](command))); }
  catch (error) { console.log(JSON.stringify({ error: `${error.name}: ${error.message}` })); }
}
