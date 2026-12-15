# Echo in 45 seconds: promo video

All visuals are generated from `promo.html` and all audio from `music.py`. Nothing is stock footage, so there's nothing to license.

## Files

| File | What it is |
|---|---|
| `promo.html` | The animation. Every frame is `render(t)`. Open `promo.html?play` in a browser for a live preview, or `?t=31.5` to freeze a frame. `?captions=0` hides captions. |
| `render.mjs` | Renders the frames through headless Chromium into ffmpeg. |
| `music.py` | Synthesized score and sound design (numpy only). Writes `out/music.wav`, `out/sfx.wav` and `out/bed.wav`. |
| `out/echo-45s-captions.mp4` | Final cut with burned-in captions, music and SFX. No voice yet. |
| `out/echo-45s-clean.mp4` | The same cut without captions. |
| `out/bed.wav` | Music + SFX, already ducked about 7 dB under the VO sections. Drop your VO on top of it. |
| `out/music.wav`, `out/sfx.wav` | Separate stems, if you want to remix. |

`out/` is git-ignored. To rebuild:

```bash
python3 music.py
node render.mjs out/echo-45s-captions-silent.mp4
node render.mjs out/echo-45s-clean-silent.mp4 --captions=0
```

## Adding the voiceover later

Export the VO as one 45-second WAV with the lines placed at the timings below. Then:

```bash
ffmpeg -i out/echo-45s-captions-silent.mp4 -i out/bed.wav -i vo.wav -filter_complex "[2:a]highpass=f=80,acompressor=threshold=-18dB:ratio=3:attack=5:release=120[vo];[1:a][vo]amix=inputs=2:weights='0.8 1':normalize=0,loudnorm=I=-14:TP=-1:LRA=11[a]" -map 0:v -map "[a]" -c:v copy -c:a aac -b:a 256k -shortest echo-45s-final.mp4
```

If one VO line runs long, change its caption window in the `CAPS` array in `promo.html` and re-render.

## Timing sheet (VO script, tidied)

The captions use these lines. I fixed the spelling from the brief ("their are" became "there are", "surveiliance" became "watching") and kept the meaning.

| Time | VO line | Picture |
|---|---|---|
| 0.0 to 3.2 | (no voice) | Rapid-fire news and data cuts (headlines with highlighter sweeps, market crashes, hex dumps, CCTV grid, location pings, ad-auction stats), 0.26s cuts speeding up to 0.085s |
| 3.2 to 6.5 | (no voice) | Generic feed, reel and thread, each tap adding a row to one activity log: WATCH TIME, LINK CLICKS, DEVICE INFO, IP ADDRESS, then a flood of rows. The feed shrinks to a thumbnail beside the log. Glitch-out, blackout, impact |
| 6.7 to 8.5 | Privacy? Well, that doesn't exist. | "Privacy?" slams in, stamped "DOESN'T EXIST" |
| 8.5 to 9.8 | Not on mainstream media. | One central server with every user wired into it: "ONE COMPANY · ONE SERVER · EVERY CLICK" |
| 9.9 to 12.3 | On Echo, there's no central server watching you or your activity. | The hub shatters. An Echo post appears and syncs to five community relays |
| 12.3 to 13.9 | Communities can run their own servers. | `nightowl.relay` goes offline. The other relays still show "post ✓ still visible". Status: "4 of 5 relays online · post still live" |
| 13.9 to 16.4 | Public posts sync across the network, / and private chats are encrypted. | DM with the app's real label **End-to-end encrypted · relay.uni-coop**. Messages decrypt on screen while the "what the relay sees" panel stays ciphertext |
| 16.6 to 19.7 | Two minutes left. Can they equalise? | Football, clock 88:00. A live poll slides in, one tap, the vote shifts 41% to 47% |
| 20.0 to 23.2 | Polls are closing. Who takes the lead? | Election night, "RESULTS NOT YET CALLED", hex map filling in. Poll: Candidate A / B |
| 23.4 to 26.9 | The market opens in ten. Does the stock open higher? | Pre-market candles, "OPENS IN 00:10" counting down. Poll: Higher / Lower |
| 27.2 to 29.9 | Make your call before the result. | Back on the football poll. Votes fly in and the crowd's answer swings |
| 30.3 to 33.9 | Want to check the count? Open your vote receipt. | The receipt as the app shows it: **CHAIN VERIFIED**, Block #1,284, **Schnorr ✓**, "Receipt verified — block #1284 · Schnorr signature valid". Push-in so it's readable |
| 34.2 to 36.6 | And the people who make the coverage? | Live post-game studio. Host, producer and analyst cards come in |
| 36.7 to 41.2 | Echo is building a way for the host, the producer and the analyst to each get paid. | "CREATOR PAYOUTS €1,240.00" marked **IN DEVELOPMENT**, coins splitting 40/30/30 to Maya, Theo and Ines |
| 41.5 to 45.0 | (no voice) | Echo logo, "Polls and discussions nobody can switch off.", **endless.social** |

## Accuracy notes

- **Receipt label.** The app shows **CHAIN VERIFIED**, not "Vote verified" (`src/components/ReceiptViewer.vue`). The video uses the real label.
- **Live polls tied to broadcasts** are a concept, so those scenes have a small "LIVE POLL · CONCEPT" tag. The LIVE chip and "Closes in" timer match the real `PollInsights` UI.
- **Creator payouts** are labelled "IN DEVELOPMENT", as the brief asked.
- **Third-party platforms** in the opening are generic look-alikes ("feed", "Reels", "r/ everything") without logos. To show the real apps, swap in your own screen recordings rather than their logos.
- All headlines, teams, candidates, people and numbers are fictional.
- **Photosensitivity.** Flashes are capped at about 22% white and the cuts change content rather than strobing full-frame, but the first 3 seconds are fast. Run it through a PSE/Harding check if it's going on broadcast TV.
