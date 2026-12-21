"""Synthesized score + sound design for the Echo 45s promo (numpy only).

Writes three 48 kHz stereo WAVs into out/:
  music.wav  - score only (drone, riser, drums, bass, pads, arps)
  sfx.wav    - hits, glitches, taps, chimes, coins (synced to promo.html)
  bed.wav    - music + sfx, already ducked under the VO sections

The score is 120 BPM from the 6.5 s impact, so every scene change after
it (9.9, 16.5, 27, 34, 41.5) lands on a beat.
"""
import os
import wave
import numpy as np

SR = 48000
DUR = 45.0
N = int(SR * DUR)
rs = np.random.default_rng(3)
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out")
os.makedirs(OUT, exist_ok=True)


def T(n):
    return np.arange(n) / SR


def mtof(m):
    return 440.0 * 2 ** ((m - 69) / 12)


def fft_filter(x, lo=None, hi=None, order=4):
    """Smooth spectral band filter (whole-signal FFT, zero phase)."""
    n = len(x)
    X = np.fft.rfft(x)
    f = np.fft.rfftfreq(n, 1 / SR)
    g = np.ones_like(f)
    if hi:
        g /= 1 + (f / hi) ** (2 * order)
    if lo:
        g *= 1 - 1 / (1 + (np.maximum(f, 1e-6) / lo) ** (2 * order))
    return np.fft.irfft(X * g, n)


def saw(freq, n, detune=0.0, phase=0.0):
    t = T(n)
    return 2 * ((t * freq * (1 + detune) + phase) % 1.0) - 1


def env(n, a=0.005, d=0.1, s=0.0, r=0.05, hold=None):
    """ADSR. hold = seconds at sustain level before release (default: fill)."""
    out = np.zeros(n)
    ai, di, ri = int(a * SR), int(d * SR), int(r * SR)
    ai = max(ai, 1)
    out[:ai] = np.linspace(0, 1, ai)[: n]
    end_d = min(n, ai + di)
    if end_d > ai:
        out[ai:end_d] = np.linspace(1, s, di)[: end_d - ai]
    hi = n - ri if hold is None else min(n - ri, ai + di + int(hold * SR))
    if hi > end_d:
        out[end_d:hi] = s
    if ri > 0 and hi < n:
        out[hi:hi + ri] = np.linspace(out[hi - 1] if hi > 0 else s, 0, ri)[: n - hi]
    return out


def place(buf, sig, t, gain=1.0, pan=0.0):
    i = int(t * SR)
    if i >= N:
        return
    sig = sig[: N - i]
    l = np.cos((pan + 1) * np.pi / 4)
    r = np.sin((pan + 1) * np.pi / 4)
    buf[0, i:i + len(sig)] += sig * gain * l * 1.414
    buf[1, i:i + len(sig)] += sig * gain * r * 1.414


def reverb(x, secs=2.4, wet=0.25, seed=0):
    """FFT convolution with a decaying stereo noise IR."""
    n_ir = int(secs * SR)
    r = np.random.default_rng(seed)
    out = np.zeros_like(x)
    nfft = 1 << int(np.ceil(np.log2(x.shape[1] + n_ir)))
    decay = np.exp(-np.linspace(0, 7, n_ir))
    for ch in range(2):
        ir = r.standard_normal(n_ir) * decay
        ir = fft_filter(ir, lo=180, hi=6500, order=2)
        ir /= np.sqrt(np.sum(ir ** 2))
        y = np.fft.irfft(np.fft.rfft(x[ch], nfft) * np.fft.rfft(ir, nfft), nfft)[: x.shape[1]]
        out[ch] = x[ch] * (1 - wet) + y * wet * 2.2
    return out


# ------------------------------------------------------------------ voices
def kick(dur=0.5, f0=150, f1=42, punch=1.0):
    n = int(dur * SR)
    t = T(n)
    f = f1 + (f0 - f1) * np.exp(-t * 28)
    ph = 2 * np.pi * np.cumsum(f) / SR
    s = np.sin(ph) * np.exp(-t * 7)
    click = rs.standard_normal(n) * np.exp(-t * 300) * 0.3 * punch
    return np.tanh((s + click) * 1.6)


def boom(dur=3.0, f0=70, f1=28):
    n = int(dur * SR)
    t = T(n)
    f = f1 + (f0 - f1) * np.exp(-t * 6)
    s = np.sin(2 * np.pi * np.cumsum(f) / SR) * np.exp(-t * 1.6)
    crash = fft_filter(rs.standard_normal(n), lo=300, hi=9000) * np.exp(-t * 3.5) * 0.45
    thump = rs.standard_normal(n) * np.exp(-t * 60) * 0.6
    return np.tanh((s * 1.4 + crash + thump) * 1.3)


def snare(dur=0.35):
    n = int(dur * SR)
    t = T(n)
    body = np.sin(2 * np.pi * 190 * t) * np.exp(-t * 25)
    nz = fft_filter(rs.standard_normal(n), lo=1200, hi=9000) * np.exp(-t * 16)
    return np.tanh((body * 0.6 + nz) * 1.4)


def hat(dur=0.06, open_=False):
    n = int((0.25 if open_ else dur) * SR)
    t = T(n)
    return fft_filter(rs.standard_normal(n), lo=7000, order=3) * np.exp(-t * (14 if open_ else 70))


def tick(f=2400, dur=0.04):
    n = int(dur * SR)
    t = T(n)
    return np.sin(2 * np.pi * f * t) * np.exp(-t * 160)


def glitch(dur=0.08, seed=0):
    r = np.random.default_rng(seed)
    n = int(dur * SR)
    t = T(n)
    sq = np.sign(np.sin(2 * np.pi * r.uniform(80, 900) * t))
    nz = r.standard_normal(n)
    crush = np.repeat(nz[:: r.integers(8, 40)], 40)[:n] if n else nz
    s = 0.5 * sq + 0.5 * crush
    return fft_filter(s, lo=200, hi=r.uniform(3000, 9000)) * np.exp(-t * 30)


def whoosh(dur=0.9, up=True):
    n = int(dur * SR)
    t = T(n)
    nz = rs.standard_normal(n)
    # crude moving band: mix of two filtered copies crossfading
    lo_b = fft_filter(nz, lo=200, hi=1200)
    hi_b = fft_filter(nz, lo=2500, hi=10000)
    k = t / dur if up else 1 - t / dur
    e = (k ** 2.2) if up else np.exp(-t * 5)
    return (lo_b * (1 - k) + hi_b * k) * e


def pluck(m, dur=0.35, bright=4000):
    n = int(dur * SR)
    t = T(n)
    f = mtof(m)
    s = saw(f, n) + 0.6 * saw(f, n, 0.004)
    s = fft_filter(s, hi=bright, order=2)
    return s * np.exp(-t * 9) * 0.5


def chime(m, dur=1.6):
    n = int(dur * SR)
    t = T(n)
    f = mtof(m)
    s = np.sin(2 * np.pi * f * t) + 0.4 * np.sin(2 * np.pi * f * 2.76 * t) * np.exp(-t * 4) + 0.25 * np.sin(2 * np.pi * f * 5.4 * t) * np.exp(-t * 9)
    return s * np.exp(-t * 2.6) * np.minimum(1, t * 400)


def coin(dur=0.35):
    n = int(dur * SR)
    t = T(n)
    f = np.where(t < 0.06, mtof(88), mtof(93))
    return np.sin(2 * np.pi * np.cumsum(f) / SR) * np.exp(-t * 10) * np.minimum(1, t * 800)


def pad(notes, dur, cutoff=1800):
    n = int(dur * SR)
    s = np.zeros(n)
    for m in notes:
        f = mtof(m)
        for d in (-0.006, 0.0, 0.0065):
            s += saw(f, n, d, phase=rs.random())
    s = fft_filter(s, hi=cutoff, order=2) / (len(notes) * 3)
    return s * env(n, a=0.35, d=0.2, s=0.85, r=0.6)


# ------------------------------------------------------------------ montage timings (mirror promo.html)
def montage_cuts():
    out, t = [], 0.0
    while t < 3.2:
        out.append(t)
        d = 0.26 + (0.085 - 0.26) * (t / 3.2) ** 0.8
        t += d
    return out


LOG_T = [3.45, 3.95, 4.45, 4.95, 5.25, 5.36, 5.46, 5.55, 5.63, 5.70, 5.76, 5.82]

music = np.zeros((2, N))
sfx = np.zeros((2, N))

# ================================================================== INTRO 0 – 6.5
n_in = int(6.38 * SR)
t_in = T(n_in)
# dark drone (A1 + E2) swelling
drone = saw(55, n_in) + saw(55, n_in, 0.007) + 0.7 * saw(82.41, n_in, -0.004) + 0.5 * saw(27.5, n_in)
drone = fft_filter(drone, hi=420, order=2) * (0.25 + 0.75 * (t_in / 6.38) ** 1.5) * 0.55
# Shepard-ish rising tones
rise = np.zeros(n_in)
for k in range(4):
    f = 110 * 2 ** (k + (t_in / 6.38) * 1.6)
    rise += np.sin(2 * np.pi * np.cumsum(f) / SR) * np.exp(-((np.log2(f / 440)) ** 2) / 2.5)
rise *= (t_in / 6.38) ** 2 * 0.22 * (1 + 0.5 * np.sin(2 * np.pi * (2 + 14 * t_in / 6.38) * t_in))
# noise riser
nr = whoosh(6.38, up=True) * 0.35
for ch in range(2):
    music[ch, :n_in] += drone + rise + nr
# accelerating heartbeat sub
hb, tt = [], 0.0
while tt < 6.3:
    hb.append(tt)
    tt += 0.62 - 0.36 * (tt / 6.3)
for i, h in enumerate(hb):
    place(music, kick(0.45, 110, 38), h, 0.85)
    place(music, kick(0.35, 100, 40) * 0.6, h + 0.14, 0.5)
# glitch cut hits on every montage cut + log row blips
for i, c in enumerate(montage_cuts()):
    place(sfx, glitch(0.07 + 0.05 * (i % 3), seed=i), c, 0.55, pan=((i * 37) % 11 - 5) / 7)
    place(sfx, tick(3200 if i % 2 else 1800, 0.03), c, 0.35)
place(sfx, boom(1.2, 90, 40) * 0.7, 3.2, 0.7)  # cut from news to feeds
for i, lt in enumerate(LOG_T):
    place(sfx, tick(1400 + 120 * i, 0.05), lt, 0.5 if i < 4 else 0.3, pan=0.4)
    if i < 4:
        place(sfx, glitch(0.12, seed=40 + i), lt, 0.35, pan=0.4)
for tp in (3.2 + 0.38, 3.2 + 0.75 + 0.38, 3.2 + 1.5 + 0.38, 3.2 + 2.25 + 0.38):  # taps in the feeds
    place(sfx, tick(900, 0.05), tp, 0.45, pan=-0.4)
place(sfx, whoosh(0.5, up=True), 5.75, 0.4)  # feed shrinks
place(sfx, glitch(0.18, seed=99), 6.3, 0.7)

# ================================================================== MAIN 6.5 – 45 @120 BPM
B = 0.5
START = 6.5
# chord loop (1 bar = 4 beats = 2 s): Am – F – C – G, roots for bass
CHORDS = [([57, 60, 64, 71], 45), ([53, 57, 60, 64], 41), ([48, 55, 60, 64], 36), ([55, 59, 62, 67], 43)]


def chord_at(t):
    bar = int((t - START) // 2)
    return CHORDS[bar % 4]


# big impact at 6.5 (the "Privacy?" slam)
place(sfx, boom(3.2, 80, 26), 6.5, 1.1)
place(music, pad([45, 52, 57], 3.4, cutoff=700) * 1.2, 6.5, 0.8)

# section energy: (start, end, kick, hats, arp, bass, pad)
SECTIONS = [
    (6.5, 9.9, 0, 0, 0, 1, 1),     # Privacy? - sparse, sub pulses
    (9.9, 16.5, 1, 1, 0, 1, 1),    # relays + chat - groove starts
    (16.5, 27.0, 1, 2, 1, 1, 1),   # live events - full drive
    (27.0, 30.4, 1, 1, 1, 1, 1),   # hold
    (30.4, 34.0, 0, 1, 1, 1, 1),   # receipt - lift
    (34.0, 41.5, 1, 2, 1, 1, 1),   # creators - full
]
for (a, b, k, h, arp, bs, pd) in SECTIONS:
    nbeats = int(round((b - a) / B))
    for i in range(nbeats):
        bt = a + i * B
        if k:
            place(music, kick(0.45), bt, 0.9)
            if i % 2 == 1 and h >= 1:
                place(music, snare(0.3), bt, 0.32)
        if h:
            for s in range(4 if h == 2 else 2):
                place(music, hat(open_=(s == 2 and i % 2 == 1)), bt + s * B / (4 if h == 2 else 2), 0.10 if s % 2 else 0.16, pan=0.3)
        if bs:
            root = chord_at(bt)[1]
            for e8 in range(2):
                n = int(0.24 * SR)
                f = mtof(root - 12 if e8 == 0 else root)
                sb = fft_filter(saw(f, n) + np.sin(2 * np.pi * mtof(root - 12) * T(n)) * 1.5, hi=380, order=2)
                place(music, sb * env(n, 0.004, 0.08, 0.6, 0.05) * (0.55 if k else 0.4), bt + e8 * B / 2, 0.7)
        if arp:
            notes = chord_at(bt)[0]
            for s in range(4):
                m = notes[(i * 4 + s) % len(notes)] + 12
                place(music, pluck(m, 0.22, 2600 + 1800 * ((i % 8) / 8)), bt + s * B / 4, 0.16, pan=0.5 if s % 2 else -0.5)
    if pd:
        bar = a
        while bar < b - 0.01:
            dur = min(2.0, b - bar)
            place(music, pad(chord_at(bar)[0], dur + 0.4), bar, 0.42)
            bar += 2.0

# clock ticks during the live-event countdowns
for i in range(int((27 - 16.5) / (B / 2))):
    place(sfx, tick(4200 if i % 2 else 3000, 0.025), 16.5 + i * B / 2, 0.16, pan=-0.6)

# section hits + risers into them
for t_hit, g in [(9.9, 0.6), (16.5, 0.85), (27.0, 0.6), (34.0, 0.7)]:
    place(sfx, boom(1.8, 75, 34), t_hit, g)
    place(sfx, whoosh(1.0, up=True), t_hit - 1.0, 0.35 * g / 0.6)
for t_c in (19.9, 23.3, 30.4):  # smaller cuts
    place(sfx, whoosh(0.5, up=False), t_c, 0.35)
    place(sfx, kick(0.4, 120, 45), t_c, 0.5)

# relays: sync blips, offline glitch
for i in range(5):
    place(sfx, chime(84 + [0, 3, 7, 10, 12][i], 0.5) * 0.5, 9.9 + 1.0 + i * 0.18 + 0.5, 0.25, pan=(i - 2) / 3)
place(sfx, glitch(0.45, seed=7) * 1.2, 12.7, 0.65, pan=0.5)
place(sfx, kick(0.6, 60, 30), 12.7, 0.5)
# encrypted chat: scramble chatter while decrypting, then a soft lock
for i in range(16):
    place(sfx, tick(2000 + (i * 397) % 2500, 0.02), 14.2 + 0.4 + i * 0.07, 0.12, pan=-0.3)
place(sfx, chime(79, 0.8), 14.2 + 0.25, 0.25)
# poll taps (UI click + confirm)
for t0 in (16.5, 19.9, 23.3):
    place(sfx, tick(1100, 0.06), t0 + 1.75, 0.6)
    place(sfx, chime(88, 0.6), t0 + 1.8, 0.28)
    place(sfx, whoosh(0.5, up=False) * 0.5, t0 + 0.45, 0.35)  # poll card slides in
# receipt verified chime (30.4 + 1.0)
for j, m in enumerate([76, 81, 88]):
    place(sfx, chime(m, 1.8), 31.4 + j * 0.07, 0.35)
# payout coins
for i in range(3):
    for c in range(3):
        place(sfx, coin(), 34 + 4.6 + c * 0.22 + i * 0.1 + 0.8, 0.14, pan=(i - 1) * 0.6)
place(sfx, chime(84, 1.0), 34 + 3.6, 0.3)

# ================================================================== END CARD 41.5 – 45
place(sfx, boom(3.5, 85, 26), 41.5, 1.05)
place(sfx, whoosh(1.5, up=True), 40.0, 0.5)
end_n = int(3.5 * SR)
fin = pad([45, 57, 64, 69, 71, 76], 3.5, cutoff=2400) * np.linspace(1, 0, end_n) ** 1.3
place(music, fin, 41.5, 0.9)
for j, m in enumerate([81, 88, 93]):
    place(music, chime(m, 2.6), 41.5 + 0.35 + j * 0.12, 0.22)

# ================================================================== mix
music = reverb(music, 2.2, wet=0.22, seed=1)
sfx = reverb(sfx, 1.6, wet=0.15, seed=2)
# fade to silence at the very end
fade = np.ones(N)
fi = int(44.2 * SR)
fade[fi:] = np.linspace(1, 0, N - fi) ** 2
music *= fade
sfx *= fade

# VO ducking curve: full during the intro and end card, ~-7 dB under VO
duck = np.ones(N)
t = T(N)
vo = (t >= 6.6) & (t < 41.3)
duck[vo] = 0.45
duck = np.convolve(duck, np.ones(int(0.12 * SR)) / int(0.12 * SR), mode="same")  # smooth edges


def norm(x, peak=0.89):
    m = np.max(np.abs(x))
    return x * (peak / m) if m > 0 else x


def soft_clip(x):
    return np.tanh(x * 1.2) / np.tanh(1.2)


def write(name, x):
    x = np.clip(x, -1, 1)
    pcm = (x.T * 32767).astype("<i2")
    with wave.open(os.path.join(OUT, name), "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes(pcm.tobytes())
    print("wrote", name)


music_n = norm(music, 0.8)
sfx_n = norm(sfx, 0.8)
write("music.wav", music_n)
write("sfx.wav", sfx_n)
bed = soft_clip(music_n * duck * 0.85 + sfx_n * (0.55 + 0.45 * duck) * 0.75)
write("bed.wav", norm(bed, 0.95))
