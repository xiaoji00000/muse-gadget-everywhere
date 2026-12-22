# UI handover — Mumu terminal (Andor fork)

Read this first if you are picking up the **UI layer** of this app (for example a
contracted code agent doing a visual redesign). It covers what the app is, how it is
built and released, where the UI code lives, the interfaces you must code against,
and the parts you must not touch. Everything else you need is in the code itself.

## What this is

- A personal fork of `hypery11/muse-gadget-everywhere` (Apache-2.0), turned into a
  custom Muse standby terminal for one Pixel 10 Pro XL. GitHub: `xiaoji00000/muse-gadget-everywhere`.
- App label: 「Mumu 终端」. applicationId: `ai.muse.gadgeteverywhere.andor` (set in
  `app/build.gradle.kts`) — different from upstream, so this build coexists with the
  stock app on the same phone.
- The product is one landscape screen with four states:
  - **S0 clock** (centre, the resting state), **S1 calendar** (left wing emphasised),
    **S2 board** (right wing emphasised), **S3 chat** (a separate full-screen activity).
  - Exactly one state is emphasised at a time; the other zones stay present at a dimmer
    palette step. De-emphasis is done with colour steps — **never alpha, never blur**
    (a deliberate design rule; blurred/dimmed-by-transparency clocks tested badly).
  - Zone positions are fixed. Do not swap zone sides, do not animate zones to new
    positions; the only motion is the built-in anti-burn-in micro-shift (`wander()`).

## Build, CI, signing, release — the full pipeline

1. Work in the PC clone of the fork, commit in small steps, push to `main`.
2. Every push runs GitHub Actions (`.github/workflows/ci.yml`) with three jobs:
   `public-content` (public-file policy, docs link check, credential scan) and a
   `build` matrix producing `universal` and `modern` variants (assemble debug +
   androidTest + release, lint). **All jobs must be green.** A transient runner /
   plugin-repository outage may be re-run once; a code error is yours to fix.
3. **Fixed signing.** Release builds are signed in CI from four GitHub secrets
   (`ANDOR_KEYSTORE_BASE64`, `ANDOR_KEYSTORE_PASSWORD`, `ANDOR_KEY_PASSWORD`,
   `ANDOR_KEY_ALIAS`), decoded into the `MUSE_RELEASE_*` env vars the build reads.
   The keystore itself lives only on the maintainer's PC and in those secrets —
   never commit a keystore, a password, or any credential, and never change the
   signing steps of the workflow or the signing config in the build scripts.
   Because the certificate is fixed, new builds **overlay-install** over old ones
   and the phone keeps its SDK token and pairing. A build signed with anything
   else (including a per-run debug key) must never be installed.
4. **Verify before release.** Download the `muse-gadget-modern-debug` artifact of
   the green run; it contains `muse-gadget-modern-andor.apk` and `SHA256SUMS`.
   Check the APK's SHA-256 against `SHA256SUMS`, then verify the signing
   certificate fingerprint with the maintainer's `verify_sig.py` (kept with the
   keystore on the build PC, outside this repo). The expected fingerprint is
   recorded in `ANDOR_FORK.md` — compare against that, and stop if it differs.
5. **Release.** Publish a GitHub Release with a tag like `andor-stageNN-<slug>`
   and the single asset `muse-gadget-modern-andor.apk`. The phone installs from
   the release's direct-download link (Actions artifact pages do not work in the
   phone's browser). Do not install anything yourself; the owner installs and
   gives the real-device verdict.

## UI code map

All Kotlin lives in `app/src/main/java/ai/muse/gadgeteverywhere/`.

### Standby screen — `Standby.kt`

- `StandbyView` (a `ViewGroup`) hosts everything; `StandbyActivity` shows it as a
  page and `StandbyDream` as the system screen saver. Same view, two hosts.
- Four children: `calendarZone` (root is a `ScrollView` around a column),
  `clockZone` (plain column, centred), `boardZone` (root is a `ScrollView`),
  and the bottom `pill` (Muse's latest card line + unread dot; tap opens chat).
- Layout: `computeRects()` derives the zone rectangles from the `emphasis` map —
  base shares are calendar 22 / clock 50 / board 28; an emphasised wing grows to
  44, borrowed from the clock only. Portrait degrades to a vertical stack.
- Colour: three palettes are encoded per `Role` (PRIMARY / SECONDARY / ACCENT) in
  the `palettes` map as `[day presence, day full, night presence, night full]`;
  `applyEmphasis()` interpolates text sizes and colours with `ArgbEvaluator`
  (`colorFor()`), and `fitClockText()` shrinks the clock if it would overflow its
  zone. Night (23:00–07:00) switches the quiet zones to the dark-red steps.
- Content: `rebuildCalendar()`, `rebuildBoard()`, `refreshPill()` rebuild line
  lists; lines are `ZoneLine`s with a `detail` flag — detail lines only show while
  their zone is emphasised (`applyVisibility()`). `refresh()` runs on a 5 s tick.
- Anti-burn-in: `place()` / `wander()` micro-shift, applied as translation on the
  zone roots (independent of the wings' internal `scrollY`).

### State machine and gesture interface — `Standby.kt`

- States are the private enum `Focus { CLOCK, CALENDAR, BOARD }` (= S0 / S1 / S2).
- **`setFocus(target)` is the only state-transition entry point.** It animates the
  emphasis over 260 ms, resets both wings' scroll to the top, and re-arms the
  60 s idle return (`idleBack` → `setFocus(Focus.CLOCK)`).
- **`openChat()` is the S3 entry point** (starts `ChatActivity`). Keep both
  functions as the single doors; wire any new UI affordance through them.
- Taps: `tapAt(x, y)` — pill → chat; calendar zone toggles S1 (and requests the
  calendar permission); board zone toggles S2; clock zone → S0. A tap outside
  every zone fires `onTapOutside` (the activity host finishes; the dream host
  ignores it).
- Gestures: `dispatchTouchEvent()` classifies every gesture first — travel past
  the touch slop is a drag, a tap is a lift without travel. Drags belong to the
  wing `ScrollView`s; a drag ending as a fling goes to `swipe(dx, dy)`:
  S0 swipe right → S1, swipe left → S2; S1 swipe left → S0; S2 swipe right → S0;
  upward fling starting on the clock zone → `openChat()`. While the device is
  locked, taps and swipes change nothing (summaries only).
- Muse's latest card rides `LastCard` (in the same file); the pill shows its
  first line and an unread dot.

### Chat — `ChatPage.kt` + `ChatActivity.kt`

- `ChatActivity` is the standalone full-screen chat (S3): it hosts
  `ChatPage(activity, standalone = true)`. `ControlActivity` hosts the same page
  with `standalone = false` as a fallback inside its navigation. **One rendering
  implementation, two hosts — do not fork the chat UI per host.**
- `ChatPage.build()` assembles, top to bottom: the presence strip (non-standalone
  only: time + next event + connection state), the bubble list in its own
  `ScrollView` (`bubbleRow()`; bubbles are `res/drawable/bubble_mine.xml` and
  `bubble_theirs.xml`), a new-messages hint line, the secondary action row
  (`renderActions()`), an image note label, and the composer bar.
- Standalone shape: no strip; the action row hides behind the `+` button
  (`chat_more`, `toggleActions()`); a tap on the empty part of the list leaves
  (`finish()`), and so does pulling down past the top of the list (overscroll).
  Both exits share the `idleHeld()` guard with the 90 s idle return
  (`onIdleTimeout()`): never leave mid-reply, mid-recording, mid-call, during
  dictation, with a photo being prepared, or with an unsent draft.
- Scrolling follows the tail only while the reader is at the bottom
  (`followBottom`); otherwise the hint line offers the way back down.
- **Hold-to-talk:** in standalone mode a long press on the composer text box
  starts the existing voice-note recording and lifting the finger stops and
  sends. It is wired onto the same `startRecording()` / `finishRecording()` path
  as the `chat_voice` button — there is no second recording pipeline. The
  recording row's Stop / Cancel buttons remain the fallback.
- **View tags are an interface.** Device tests find views by tag; keep them
  stable: `chat_list`, `chat_send`, `chat_attach`, `chat_last_photo`,
  `chat_remove_photo`, `chat_call`, `chat_dictate`, `chat_voice`,
  `chat_voice_stop`, `chat_voice_cancel`, `chat_voice_time`, `chat_call_note`,
  `chat_more`.

### Resources

- Strings: `app/src/main/res/values/strings.xml` (`chat_*`, `standby_*` keys).
  Mixed Chinese/English is acceptable; the owner reads both.
- Colours: `app/src/main/res/values/colors.xml` (`bg`, `ink`, `ink_dim`, `accent`,
  `accent_ink`, `surface`, `line`, `ok`, `bad`).
- Drawables: `app/src/main/res/drawable/` — `bubble_mine.xml`, `bubble_theirs.xml`,
  `btn_primary*.xml`, `btn_secondary*.xml`, `card.xml`, `list_focus.xml`, nav icons.
- Shared view helpers: `Ui.kt` (`Ui.field`, `Ui.primaryButton`,
  `Ui.secondaryButton`, `Ui.bodyText`, `dp()`).

## Data interfaces (read-only for the UI layer)

- `CalendarReader` (`CalendarData.kt`): `load(context): CalendarState` —
  `NoPermission` or `Loaded(events: List<StandbyEvent>)`, covering today 00:00 to
  tomorrow 24:00 from the on-device calendar. `request(activity)` asks for the
  permission (`REQUEST_CODE = 4711`). No permission is a normal state: degrade
  gracefully, never block the screen on it.
- `BoardDataProvider` (`BoardData.kt`): `countdowns(context): List<String>` and
  `progress(context): List<String>` feed the board zone. The only implementation
  today is `EmptyBoardData` (both empty — the data channel is a later stage), so
  the board falls back to the next alarm and the week number. A real provider
  plugs in behind this interface. **Never hardcode personal dates or progress
  into code**; they belong in the data channel.
- `Alarms.next(context)`: the device's next alarm, shown on the board.

## Do not touch

- `ChatModel` and `ChatClient.kt` — conversation state, sending, streaming,
  history merge, voice-note upload. The UI renders `ChatModel`; it does not
  change it.
- The Muse SDK, pairing and transport: `PairActivity`, `DeviceBridge`,
  `GadgetService`, `BleTransport`, everything under `vendor/`, and the Python
  runtime under `app/src/main/python/`.
- `applicationId` / namespace in `app/build.gradle.kts`, the signing
  configuration, the signing steps of `.github/workflows/ci.yml`, and the GitHub
  secrets. (Registering a new UI activity in the manifest is fine.)
- The state-machine doors: transitions go through `setFocus()` / `openChat()`;
  the gesture classification stays in `StandbyView.dispatchTouchEvent()`.
- Product safety switches from the original audit stay off in code and in
  testing: "Hey Muse" always-listening and the trusted-developer shell.

## Acceptance for UI work

- CI green on all jobs (build + lint + public-content checks).
- Release APK passes the signature check against `ANDOR_FORK.md` (see the
  pipeline above) and is published as a GitHub Release with a direct-download
  link.
- The owner overlay-installs on the real Pixel and judges the result there;
  token and pairing must survive the install, and the stock app stays installed
  as the rollback until the owner says otherwise.
