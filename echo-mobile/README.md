# Echo Mobile

Echo Mobile is the Kotlin and Jetpack Compose Android client. It installs alongside the Capacitor app as `social.endless.echo.mobile` and supports Android 7.0 and newer. Android 7 has no `PBKDF2WithHmacSHA256`, no notification channels and no Let’s Encrypt root certificate, so the app brings its own versions. Check changes on an API 24 emulator too: lint does not see missing algorithms.

Build with JDK 21 and Android SDK Platform 37. From the repository root, run `.\android\gradlew.bat -p echo-mobile :app:assembleDebug` on Windows or `bash android/gradlew -p echo-mobile :app:assembleDebug` on Linux and macOS. The debug APK is at `echo-mobile/app/build/outputs/apk/debug/app-debug.apk`.

For the APK to give people, run `:app:assembleRelease` instead. It is minified and about 24 MB, most of it the calling library for three processor types. It is signed when `~/.interpoll-signing/keystore.properties` exists (the same key as the Capacitor app) and unsigned otherwise. Raise `versionCode` in `app/build.gradle.kts` for every release. A debug install has to be removed before a release build can be installed, because their signatures differ. Removing the app also removes the account, so save the recovery phrase first.

## What the app does itself

| Screen | Native behavior |
| --- | --- |
| Feed and Search | Public posts and polls, pull to refresh, older pages, Mine and Relay scopes, topics, tag filters, relay search with an offline fallback, photos and IPFS video. Authors who did not choose to show their name get the same pseudonym as on the web. |
| Post and poll details | Voting with a verifiable receipt, threaded replies, likes and dislikes, editing and deleting your own replies, hiding people, saving, sharing. Results follow the poll's own rules. |
| Publish | Posts with up to eight photos, polls, and new public or private spaces. Drafts persist, and text and photos can be shared into the app. |
| Messages | End-to-end encrypted conversations with web and Android users: text, photos and files, delivery state, typing, security codes, and a warning when somebody's device changes. |
| Group rooms | Encrypted rooms shared with the web: invites, joining with the owner's approval, replies, reactions, polls, photos, pins. |
| Calls | Voice and video calls with web and Android users. Only people you have written to can make the phone ring, and only while the app is open. A running call continues in the background. |
| Private spaces | Create one or join with an invite link or password. Posts, polls and replies are encrypted on the phone and refused if the key is missing. |
| Account | Signing key in the Android Keystore, 24-word recovery phrase (the same as on the web), profile, vote receipts, and everything still waiting to be sent. |
| Orbit, Spaces, Saved, Network, Resilience | Public map and directory, local follows, offline reading list, relay checks. |
| Android | Home screen widget, notifications with direct reply, app lock, launcher shortcuts, links to `endless.social`, light and dark theme, tablets, landscape and large text. |

Everything a person does goes through a queue on the phone (`core/Outbox.kt`) and is sent when a relay can be reached, also after the app was closed.

## Still only on the web

- Polls that need a sign-in, photos in private spaces (the web stores those unencrypted, so the app refuses them), group calls, and moderation.
- Deleting a published post or poll.
- Google and Microsoft sign-in, which opens the web flow. It needs the Digital Asset Links file on `endless.social` and `ECHO_ENABLE_COMPOSE_OAUTH=true` on the relay.

## Limits to know about

- Echo has no push server. With the app closed, the phone looks for messages and replies about every 30 minutes, and Android may delay that further.
- An account receives messages on one device at a time, which is how the web protocol works. The app asks before it takes over from a browser, and contacts then have to accept the new device.
- The app does not report which posts somebody looked at, so reading in it does not raise view counts.

- Calls depend on the networks in between. When neither side can be reached directly, they only work if the relay offers a TURN server (`TURN_SECRET`, `TURN_URLS`).
- Call signals are signed but not encrypted, as on the web, so the relay and anybody reading the graph can see who calls whom and the network addresses while a call is set up. The app removes them once read, or after a minute. Encrypting them needs a change in both clients.
- In a private space the relay still sees when something was posted, who wrote a poll or reply, and how many votes each option has.

## Code that has a twin elsewhere

The files in `core/` produce the same bytes as the web client. Change both sides together.

| Android | Web |
| --- | --- |
| `Pseudonym.kt` | `src/utils/pseudonym.ts` |
| `core/Js.kt`, `core/Records.kt`, `core/ProofOfWork.kt` | `shared-validation/`, `src/utils/authorship.ts`, `src/services/chainService.ts` |
| `core/Ratchet.kt` | `src/services/signalProtocol.ts`, `dmIdentity.ts`, `dmSessionEpoch.ts`, `dmReceiveState.ts` |
| `core/Messenger.kt` | `src/services/chatService.ts`, `dmDelivery.ts` |
| `core/Attachments.kt` | `src/services/chatMediaService.ts` |
| `core/Rooms.kt`, `core/RoomKeeper.kt` | `src/services/groupSecurity.ts`, `groupRoomTransport.ts` |
| `core/PrivateSpaces.kt` | `src/services/encryptionService.ts`, and the encryption in the post, poll and comment services |
| `core/Calls.kt` | `src/services/callMachine.ts`, `callService.ts`, `signalingService.ts` |

## Tests

Run these from the repository root after `npm ci`:

```bash
ECHO_WEB_PEER=1 bash android/gradlew -p echo-mobile :app:testDebugUnitTest :app:lintRelease
node echo-mobile/tools/check-records.mjs
```

With `ECHO_WEB_PEER=1` the tests exchange messages with the web client's real encryption code (`tools/dm-peer.mjs`). `check-records.mjs` passes what Android signed to the relays' own validators.

`StagingTest` needs both relays on this computer and is skipped otherwise. Never point it or a test build at the live relays. Start a throwaway MySQL, then `relay-server/relay-server-enhanced.js` and, once that is connected, `gun-relay/gun-relay-enhanced.js`, with `PORT`, `MYSQL_*`, `GUN_DATA_DIR` and `CHAT_MEDIA_DIR` set to test values. Then:

```bash
export ECHO_STAGE_API=http://127.0.0.1:18080 ECHO_STAGE_GRAPH=http://127.0.0.1:18765
bash android/gradlew -p echo-mobile :app:testDebugUnitTest
# The minified app on an emulator, which reaches this computer as 10.0.2.2:
bash android/gradlew -p echo-mobile :app:assembleStaging -PechoApi=http://10.0.2.2:18080 -PechoGraph=http://10.0.2.2:18765
```
