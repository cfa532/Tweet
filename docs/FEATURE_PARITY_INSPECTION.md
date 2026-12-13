# Android / iOS Feature Parity Inspection

A repeatable check that the Android app (`Tweet`) and the iOS app (`Tweet-iOS`)
offer the same features and implement the shared ones the same way. Rerun it
after a large feature lands on one platform, before a release, or whenever the
two apps seem to behave differently.

The latest results are at the end. Each rerun replaces them and adds a line to
the run log.

---

## Scope

| App | Source to read | Skip |
| --- | -------------- | ---- |
| Android | `Tweet/app/src/main`, `fullPlay`, `play` | `.gradle_home`, `build`, `test`, `androidTest` |
| iOS | `Tweet-iOS/Sources`, `Tweet/*.lproj`, `Tweet.xcodeproj/project.pbxproj` | `DerivedData`, `.derivedData`, `build`, `Pods` |

Both apps talk to `TweetBackendApp/go`. Where the apps disagree about what the
server does, the backend and
`Leither/cfa532-docs/integrations/tweet/DATA_AND_SYNC_CONTRACT.md` decide.

---

## Procedure

### 1. Inventory

List the source files of each app and line up the screens:

- Android: routes in `navigation/NavTweet.kt` and `navigation/TweetNavGraph.kt`.
- iOS: tabs in `App/ContentView.swift`, pushed destinations in
  `App/AppNavigationDestinations.swift`, and the sheets each screen presents.

### 2. Feature presence sweep

Count the files that mention each feature in each app. A zero on one side, or
a very lopsided pair, is a lead to read, not a verdict. Run with `bash`; zsh
expands the `--include` globs itself and matches nothing.

```bash
cd /Users/cfa532/Documents/GitHub
bash -c '
A=Tweet/app/src; I=Tweet-iOS/Sources
while IFS= read -r pat; do
  a=$(grep -rliE "$pat" $A --include="*.kt" | grep -v /test/ | wc -l)
  i=$(grep -rliE "$pat" $I --include="*.swift" | wc -l)
  printf "%-55s A:%4s  I:%4s\n" "$pat" $a $i
done <<EOF
poll
report(Tweet|User|Content)|ReportTweet
termsOfService|eula
contentFilter
ownerSession|pairing
pin(ned)?Tweet|togglePin
bookmark
favorite
retweet
deleteAccount
AdminTweetEdit|editTweet|updateTweet
isPrivate
pdf
hls
upgrade
workmanager|BGTaskScheduler
badge
deeplink|appLinks
qrcode|codeScanner|AVMetadataObject
agentToken
mention
blockUser|block_user
EOF'
```

### 3. Menus, settings and strings

User-visible actions are easiest to compare through their labels:

- Tweet menu: `tweet/TweetDropdownMenuItems.kt` against the `UIAction`s and
  `Button`s in `Tweet/TweetItemHeaderView.swift`.
- Settings: `R.string` keys used in `profile/SystemSettings.kt` (resolve them in
  `res/values/strings.xml`) against the strings in `Screens/Settings.swift`.
- Chat: `R.string` keys in `chat/*.kt` and `viewmodel/Chat*.kt` against the
  strings in `Features/Chat/*.swift`.
- Languages: `res/values-*` against `Tweet/*.lproj`.

A screen that exists in source is not yet a feature. Check that something
presents it and that its actions do something. iOS once shipped
`PollCreationView`, which nothing presented and whose Add button only closed
the screen.

### 4. Implementation review of shared features

Both apps keep their server calls in `HproseInstance` (Kotlin and Swift), mostly
under the same function names. Compare these pairs side by side:

| Feature | Android | iOS |
| ------- | ------- | --- |
| Session on writes | `runWrite`, `userSession`, `ownedAccountKey` | `invokeApplication`, `userSession`, `ownedAccountID` |
| Like / bookmark | `toggleSavedTweet` | `toggleSavedTweet`, `savedTweetWriteRoute` |
| Retweet and its count | `retweet`, `updateRetweetCount` | `retweet`, `updateRetweetCount`, `decrementRetweetCountOfOriginal` |
| Delete tweet | `deleteTweet` | `deleteTweet`, `removeDeletedTweetLocally` |
| Pin, privacy, admin edit | `togglePinnedTweet`, `editTweetAsAdmin` | `togglePinnedTweet`, `toggleTweetPrivacy`, `updateTweet` |
| Posting | `service/TweetWorker.kt` (`UploadTweetWorker`), `viewmodel/TweetFeedViewModel.uploadTweet` | `Core/TweetUploadManager.swift`, `Core/UploadProgressManager.swift` |
| Video upload | `service/MediaUploadService.processVideoWithRouting` | `HproseInstance.MediaProcessor.processVideo` |
| Comments | `uploadComment`, `fetchComments`, `delComment` | `addComment`, `fetchComments`, `deleteComment` |
| Follow | `viewmodel/UserViewModel.toggleFollowingOptimistic`, `FollowUserWorker` | `FollowAction` in `App/TweetApp.swift` |
| Feed and new-tweets banner | `viewmodel/TweetFeedViewModel.kt`, `service/MainFeedCheckWorker.kt` | `Features/Home/FollowingsTweetViewModel.swift`, `AppDelegate` background tasks |
| Chat send / fetch | `sendMessage`, `fetchMessages`, `checkNewMessages` | `sendToSenderNodeWithRetry`, `fetchMessages`, `checkNewMessages` |
| Chat storage | `chat/ChatSessionRepository.kt`, `datamodel/ChatMessage.kt` (Room) | `Core/ChatCacheManager.swift` (CoreData) |
| Login, logout, delete account | `login`, `viewmodel/UserViewModel.logout`, `deleteAccount` | `login`, `logout`, `deleteAccount` |
| Search | `service/SearchScreen.kt`, `TweetCacheManager.search*Incremental` | `Features/Search/SearchScreen.swift`, `TweetCacheManager.search*Incremental` |
| Deep links | `parseDeepLink` in `navigation/TweetNavGraph.kt` | `Utils/DeeplinkManager.swift` |
| Background checks | `TweetApplication` work requests, `MessageCheckWorker` | `AppDelegate` `BGAppRefreshTask` handlers |

For every pair, check:

- **Offline**: refused up front, or sent and left to fail?
- **Server confirmation**: is a reply that confirms nothing treated as success?
- **Retries**: only idempotent calls retried (`retweet_added` / `retweet_removed`,
  explicit-state toggles); publishing a tweet or comment never repeated.
- **Optimistic UI**: is the change undone when the write fails, and does the
  failure reach the user the same way as other failed writes?
- **Session**: is `usersid` attached for owned entries, and are credentials sent
  only to the account's own root node?
- **Account scoping**: does anything stored or held in memory survive logout
  and show up for the next account on the same device? Check databases,
  activity-scoped view models, in-memory queues and the badge.
- **Background cost**: how often does it wake up while the app is in the background?

Where the two differ, say which one is better and why. A finding names files
and lines; check each one in the code before reporting it.

### 5. Record

Replace the results below, add a line to the run log, and commit the memo.

---

## Latest results (2026-12-13)

### Features on one platform only

| iOS only | Android only |
| -------- | ------------ |
| Owner pairing by QR or imported node key (`OwnerSession.swift`) | In-app APK update, `full` flavor (`TweetActivity.checkForUpgrade`) |
| Report Tweet: sends a report to the admin and hides the tweet on the reporter's device until restart | @mention suggestions while typing and highlighted @mentions |
| Filter Content: block the author | Chat: retry a failed attachment; sending continues after leaving the chat |
| Make Public / Private from the tweet menu | Chat: copy text |
| Terms of Service at registration | Light / Dark / System theme choice |
| Agent token in Settings | Cache usage panel in Settings |
| In-app PDF viewer | Privacy Policy screen |
| Uploads resume after an app restart | A failed upload reopens as a draft |
| Mac (Catalyst) app | |
| Settings: Mute Videos, Server IP | |

### Shared features that differ

| Feature | Better | Why |
| ------- | ------ | --- |
| Chat history across accounts | iOS (Android fixed) | Android kept chats keyed by the contact only and never cleared them on logout, so the next account could see them. Android now clears them on logout. |
| Posting with attachments | Same (Android fixed) | Both retry each attachment up to 3 times and save progress after each one, for tweets and comments. Android also survives the app being killed (WorkManager); a comment's finished attachments are kept only while the app runs. |
| Follow / unfollow | Even (Android fixed) | iOS waits for the server; Android updates at once and undoes the change on failure. Both report a failure once, in the same alert or card as other failed writes. Android used to also post a system notification. |
| Retweet count | Even (Android fixed) | Both retry the idempotent count call once, a second apart. iOS lowers the count at once and restores it on failure; Android changes nothing until the server answers. |
| Background new-tweets check | Even (Android fixed) | Both ask for every 15 minutes. iOS runs it when the OS allows and never while the app is open; Android runs it while the app is open too, so the banner can appear without reopening the app. |
| Deep links | Even (Android fixed) | Both open tweet and profile links, in the `#author/{id}` and `/author/{id}` forms, and both can share a profile (Android since the fix). Neither opens a tweet link without an author ID: iOS reads one and then stops. iOS queues links that arrive before its main view exists and retries a profile it could not load before opening; Android cannot lose an early link (it is the start screen or held by the activity) and opens the profile screen at once, which loads the user itself. |
| Session on writes | Even (Android fixed) | Every owner-checked write carries the session on both (iOS in the one function every call goes through, Android in `runWrite`, plus the chat send that attaches it itself). Admin moderation without a session now stops with the same "sign in again as admin" message on both; Android used to send it and show the server's bare "Session invalid". |
| Like / bookmark | Even (iOS fixed) | Both reject a server reply that carries neither the user nor the tweet. iOS's instant removal from the saved list is the better UI. |

Same on both: deleting tweets, chat send retries, video upload routing, local
search, account deletion, message checks and the app-icon badge.

### Open items

- [x] Android: chat history leaked between accounts on one device. Logout now
  clears the chat database, pending attachment sends, the badge and the chat list.
- [x] Android: per-attachment retry and saved progress for tweet uploads. Each
  attachment gets three tries; finished ones are kept with the draft and skipped
  when the work restarts or the draft is posted again.
- [x] Android: follow failures in the same error card as other failed writes. The
  card was already shown while the screen was open; the worker now reports it
  instead, once, and the extra system notification is gone.
- [x] Android: profile deep links. `#author/{id}`, `#/author/{id}` and `/author/{id}`
  open the profile; the manifest claims `/author/.*` in place of the unused
  `/user/.*` and `/profile/.*`.
- [x] Android: share a profile from the profile screen, with the same text and
  `https://dtweet.com/#author/{id}` link as iOS.
- [x] Android: per-attachment retry for comments. Finished attachments are kept
  for the comment's one retry while the app runs.
- [x] Android: a shown chat notification is cleared on logout.
- [x] Android: retry the retweet count call once when a retweet is deleted.
- [x] Android: admin moderation without a session stops with a clear message.
- [x] Android: background new-tweets check every 15 minutes instead of 5.
- [x] iOS: treat a like / bookmark reply that confirms nothing as a failure.

---

## Run log

| Date | Android commit | iOS commit | Notes |
| ---- | -------------- | ---------- | ----- |
| 2026-12-13 | `5b1afaf0` | `b6abdbc6a` | First run. iOS report no longer deletes the tweet on the server; dead poll and filter UI removed from iOS. |
