# Echo Mobile

Echo Mobile is the Kotlin and Jetpack Compose Android client. It installs alongside the Capacitor app as `social.endless.echo.mobile` and supports Android 8.0 and newer.

Build with JDK 21 and Android SDK Platform 37. From the repository root, run `.\android\gradlew.bat -p echo-mobile :app:assembleDebug` on Windows or `bash android/gradlew -p echo-mobile :app:assembleDebug` on Linux and macOS. The debug APK is at `echo-mobile/app/build/outputs/apk/debug/app-debug.apk`.

For the APK to give people, run `:app:assembleRelease` instead. It is minified to about 2.4 MB, against about 16 MB for the debug build, and starts much faster. It is signed when `~/.interpoll-signing/keystore.properties` exists (the same key as the Capacitor app) and unsigned otherwise. Raise `versionCode` in `app/build.gradle.kts` for every release. A debug install has to be removed before a release build can be installed, because their signatures differ.

Run `:app:testDebugUnitTest` and `:app:lintRelease` before pushing. `Pseudonym.kt` is a port of `src/utils/pseudonym.ts`; change both together.

## Android screens available now

| Screen | Native behavior |
| --- | --- |
| Feed and Search | Public posts and polls, pull to refresh, older pages, Mine and Relay scopes, topics, multiple tag filters, and search of every public item through the relay, falling back to loaded and saved items when offline. Older pages load while scrolling. For You ranks each loaded page by follows and views. Latest keeps the relay order. The feed toolbar stays visible when scrolling, and post photos (from the public graph or IPFS) and IPFS videos have previews. Authors who did not choose to show their name get the same per-item pseudonym as on the web. |
| Post and poll details | Text, tags, native share links, saved items, public reply counts, images and IPFS playback. Poll results are shown only when current public feed data permits them. |
| Orbit and Spaces | Public map, searchable and sortable space directory, individual space feeds, and local follows. The public directory and up to 100 recent feed entries are available offline. Nearby opens Echo's existing consent flow. |
| Saved | Local reading list with text and hashtag search and separate post and poll filters. Saved records are independent of the recent-feed cache. |
| Publish | Persistent post and poll drafts, poll choices, public space selection, and Android share input. Continue in Echo editor opens the web editor with the draft filled in (`appDraft` in `src/utils/sharedDraft.ts`) and also copies it. |
| Messages | Local contact and draft search, a separate chat header and keyboard-aware composer, emoji insertion, protected clipboard copy, and Android Keystore encryption for explicit local saves. The web inbox still handles live messages, rooms, attachments, and calls. |
| Account and Settings | Local theme, feed order, introduction, and media preview preferences. Account sign-in uses the existing web flow until native deployment prerequisites are met. Media playback requires a tap. |
| Bottom tabs | Feed, Orbit, Publish, Messages, and Network by default. Hold and drag to swap tabs. Hold and release to replace a tab, or open App settings and select Customize bottom tabs. The order is stored on the device. |
| Feed actions | Public reaction and reply counts when the API includes them, permitted poll tallies, and Android sharing. Like and Dislike open the item on Echo. The Vue Filter action requires moderation permissions. |
| Network and Resilience | Network follows the web screen’s section order and checks public HTTPS reachability. Open Echo on the web for mesh peers, anonymity, relay configuration, and transport. Relay activity and Resilience contain metrics and diagnostic tools. |

## Backend, GUN, and relay handoff

These integrations are intentionally left for the server and protocol owner. Android should stay on the working Echo web flow for each row until the contract is available and verified.

| Area | What the owner needs to provide | Check before replacing the web flow |
| --- | --- | --- |
| Native authentication | Publish the Digital Asset Links association on `endless.social` for package `social.endless.echo.mobile` and the intended signing certificate. Use the exact callback `https://endless.social/auth/mobile/callback`. The earlier local proposal in `relay-server/native-oauth.js` and `relay-server/routes.js` is optional and has not been deployed. It advertises the callback only with `ECHO_ENABLE_COMPOSE_OAUTH=true`. Provide native session revocation and preserve the existing Capacitor callback. | Android 12+ verifies the domain. Test Google and Microsoft callback, cancellation, expired or replayed codes, and sign-out using staging accounts. The current Android session lives in memory. |
| Identity and recovery | Define cross-client identity and device registration with the existing recovery formats and signed bindings in `identityRestoreService.ts` and `dmIdentity.ts`. Keep relay login separate from recovery of message or membership keys. | Recover a test identity and verify its public identity and device binding match across clients. |
| Direct messages and rooms | Provide a supported authenticated transport and local key/session integration for `chatService.ts`, `chatRoomService.ts`, and group membership. The existing relay history returns encrypted envelopes and is not a replacement for the device's decryption state. | Verify web-to-Android and Android-to-web delivery, ordering, reconnect, unread/read state, group approval/removal, and key rotation without weakening existing protections. |
| Replies and moderation | Provide a read contract for currently visible public replies with pagination and the same deletion, edit, and moderation behavior as Vue/GUN. Provide authenticated comment writes. The current count endpoint is not a reply-body endpoint. | Compare public threads across clients and verify deleted, private, encrypted, and moderated replies remain hidden. |
| Votes and publishing | Provide supported authenticated writes or a tested compatible GUN client for posts, polls, votes, reactions, and spaces. Keep vote authorization, eligibility, deduplication, receipts, and results visibility intact. | Test publishing, retries after network failure, duplicate prevention, and receipt verification against existing web clients. |
| Nearby and relay controls | Provide opt-in coarse location and expiration semantics, private membership sync, peer configuration, and supported relay switching. Current native Network checks the public HTTPS API. | Verify consent and disabling/wiping location, membership privacy, and correct failover with test relays. |
| Uploads, chat media, calls, and notifications | Define the authenticated upload, encrypted attachment, signaling, and push registration contracts. | Test attachment retry/expiry, permissions, notifications, and calls on physical Android devices in foreground and background. |
| Chain Explorer | Provide a supported public chain/receipt read path and compatible verification inputs if this screen moves to Compose. | Compare results and receipt checks against the existing Echo explorer. |

Changes from the earlier Vue draft handoff and relay OAuth work remain local in the repository. The Android screens do not require deploying those changes for public browsing, drafts, local chat, or offline reading.
