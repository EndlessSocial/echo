// probe-relay.mjs — checks whether a deployed relay accepts and routes live DM frames.
//
//   cd relay-server && node ../chat-fixes/tools/probe-relay.mjs wss://interpoll.endless.social
//
// It opens one sender socket and TWO sockets for the same recipient user (the way the app does
// with bgChatService + ChatView), sends one chat-message shaped exactly like chatService's
// pushLiveFrame (no _hash/_sig/_pow), and reports what the relay did.
// Side effect: the relay may persist one junk ciphertext row addressed to a random probe user.
import WebSocket from 'ws';

const url    = process.argv[2] || 'wss://interpoll.endless.social';
const origin = process.argv[3] || 'https://endless.social';          // must be in the relay's ALLOWED_ORIGINS
const rnd    = Math.random().toString(36).slice(2, 8);
const SENDER = `probe-s-${rnd}`, RECIP = `probe-r-${rnd}`;

function client(peerId, userId) {
  const ws = new WebSocket(url, { headers: { Origin: origin } });
  const c = { got: [], waiters: [] };
  ws.on('message', m => { let d; try { d = JSON.parse(m.toString()); } catch { return; } c.got.push(d); c.waiters.forEach(w => w(d)); });
  ws.on('error', e => { c.err = e.message; });
  ws.on('close', (code, why) => { c.closed = `${code} ${why}`; });
  c.open = new Promise((res, rej) => { ws.on('open', res); ws.on('error', rej); });
  c.send = o => ws.send(JSON.stringify(o));
  c.waitFor = (pred, ms) => new Promise(res => {
    const hit = c.got.find(pred); if (hit) return res(hit);
    const to = setTimeout(() => res(null), ms);
    c.waiters.push(d => { if (pred(d)) { clearTimeout(to); res(d); } });
  });
  c.register = async () => { await c.open; c.send({ type: 'register', peerId, userId }); return c.waitFor(d => d.type === 'registered', 4000); };
  c.close = () => { try { ws.close(); } catch {} };
  return c;
}

const sender = client(`${SENDER}-p`, SENDER), r1 = client(`${RECIP}-1`, RECIP), r2 = client(`${RECIP}-2`, RECIP);
try {
  const regs = await Promise.all([sender.register(), r1.register(), r2.register()]);
  if (regs.some(x => !x)) {
    console.log('✗ could not register:', [sender, r1, r2].map(c => c.closed || c.err || 'no "registered" reply').join(' | '));
    console.log('  (if "origin not allowed": pass an allowed origin as the 2nd argument)'); process.exit(2);
  }
  console.log('✓ registered 3 sockets (1 sender, 2 for the same recipient user)');

  // ── 1. routing, with a realistically shaped frame ─────────────────────────
  const isMsg = d => d.type === 'chat-message';
  const mk = (id, authLen, epochLen, ctLen) => ({ type: 'chat-message', recipientId: RECIP, messageId: id, from: SENDER,
    v: 5, auth: 'A'.repeat(authLen), epoch: 'E'.repeat(epochLen), eph: 'x'.repeat(88), opkId: 'opk1', dh: 'd'.repeat(88),
    n: 0, pn: 0, ct: 'c'.repeat(ctLen), timestamp: Date.now() });

  async function trySend(label, frame) {
    const from = sender.got.length;
    const t0 = Date.now();
    sender.send(frame);
    const fresh = d => sender.got.indexOf(d) >= from;
    const [a, b, ack, bad] = await Promise.all([
      r1.waitFor(d => isMsg(d) && d.messageId === frame.messageId, 3500).then(d => d && Date.now() - t0),
      r2.waitFor(d => isMsg(d) && d.messageId === frame.messageId, 3500).then(d => d && Date.now() - t0),
      sender.waitFor(d => d.type === 'chat-delivered' && d.messageId === frame.messageId, 3500).then(d => d && Date.now() - t0),
      sender.waitFor(d => (d.type === 'error' || d.type === 'pow-required') && fresh(d), 3500),
    ]);
    const bytes = JSON.stringify(frame).length;
    const ok = ack != null;
    console.log(`${ok ? '✓' : '✗'} ${label.padEnd(22)} ${String(bytes).padStart(7)} bytes | ack ${ack != null ? ack + 'ms' : '—'} | sock1 ${a != null ? a + 'ms' : '—'} sock2 ${b != null ? b + 'ms' : '—'}` +
      (bad ? `  ← relay said: ${bad.type} ${bad.code || ''} ${bad.reason || ''}` : (!ok ? '  ← no reply at all (dropped)' : '')));
    return { ok, a, b, ack, bad };
  }

  console.log('\n── live chat-message routing (frame-size sweep) ──');
  const sweep = [
    ['tiny',               mk(`p1-${rnd}`,    1,      1,    8)],
    ['typical (≈2KB auth)',mk(`p2-${rnd}`, 2000,   1000,  300)],
    ['large (≈8KB auth)',  mk(`p3-${rnd}`, 8000,   3000,  600)],
    ['xlarge (≈32KB)',     mk(`p4-${rnd}`, 32000,  8000, 2000)],
    ['huge (≈100KB)',      mk(`p5-${rnd}`, 100000,16000, 4000)],
  ];
  const res = [];
  for (const [label, f] of sweep) res.push([label, await trySend(label, f)]);
  const firstBad = res.find(([, r]) => !r.ok);
  const any = res.find(([, r]) => r.ok)?.[1];
  console.log('');
  if (!any) console.log('✗ the relay accepted NONE of the frames → live WebSocket path is dead (see the relay message above).');
  else {
    if (any.a != null && any.b == null) console.log('→ only the FIRST socket of a user receives frames (old routing).');
    if (firstBad) console.log(`→ frames start failing at "${firstBad[0]}": a real message of that size is dropped by the relay (validator/size cap), so the client falls back to Gun and sits on ⋯.`);
    else if (any.b != null) console.log('→ all sizes accepted and delivered to both sockets.');
    else console.log('→ all sizes accepted (but see the first-socket-only note above).');
  }

  // ── 2. presence ───────────────────────────────────────────────────────────
  const fromP = sender.got.length;
  sender.send({ type: 'ping-peer', peerId: RECIP, id: 'pp1' });
  const pong = await sender.waitFor(d => d.type === 'pong-peer', 2500);
  const perr = sender.got.slice(fromP).find(d => d.type === 'error');
  console.log('\n── presence ──');
  if (pong) console.log(`✓ relay answers ping-peer (recipient online=${pong.online})`);
  else if (perr) console.log(`✗ relay REJECTS ping-peer: ${perr.code} ${perr.reason || ''}  (the relay refused this frame type — see code/reason)`);
  else console.log('✗ relay ignores ping-peer silently (old websocket.js still running?)');
} finally { [sender, r1, r2].forEach(c => c.close()); setTimeout(() => process.exit(0), 100); }
