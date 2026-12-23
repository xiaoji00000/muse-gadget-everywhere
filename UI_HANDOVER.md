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
- The product is one landscape screen. Its zones: **S0 clock** (centre), **S1 calendar**
  (left wing emphasised), **S2 board** (right wing emphasised) — and, since stage 5,
  three full-screen states of the standby itself: **recording** (the dome grown, a voice
  note being held), **reply** (Muse's answer read in a centred column) and, since
  stage 5.1, **conversation** (the whole transcript read back in the same column,
  opened by an upward swipe on the clock state). The chat
  activity still exists, but the standby no longer opens it; it is a fallback reached
  from the control screen's navigation only.
  - Exactly one zone is emphasised at a time; the other zones stay present at a dimmer
    palette step. De-emphasis is done with colour steps — **never alpha, never blur**
    (a deliberate design rule; blurred/dimmed-by-transparency clocks tested badly).
    State *transitions* (recording, reply) do animate alpha and size over 250–400 ms;
    that is motion between states, not a way of dimming a resting zone.
  - Zone positions are fixed. Do not swap zone sides; the only positional motion is
    the built-in anti-burn-in micro-shift (`wander()`), plus the resting level's wide
    drift (below).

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
- Children: `calendarZone` (root is a `ScrollView` around a column), `clockZone`
  (plain column, centred), `boardZone` (root is a `ScrollView`), the bottom **dome**
  (a Mumu-aqua half-ellipse: waveform glyph, latest card line, unread dot — and the
  voice terminal's one control), the reply column (`replyScroll`, hidden until a
  reply is read), and `restClock` (the resting clock's drawn faces, hidden unless a
  drawn resting style is active).
- Layout: `computeRects()` derives the zone rectangles from the `emphasis` map —
  base shares are calendar 22 / clock 50 / board 28; an emphasised wing grows to
  44, borrowed from the clock only. Portrait degrades to a vertical stack. Two
  animated factors bend the layout: `domeGrow` (the dome grows upward for
  recording; the zones keep the ungrown height) and `replyT` (the clock zone
  glides to a shallow strip across the top; the reply column takes the middle
  60% of the width between the strip and the dome). `convT` bends it the other
  way (stage 5.2): the clock zone glides to a narrow rail on the left at full
  height, and the conversation column takes the middle 60% of the width at the
  screen's full height, from the top edge down to above the small dome head.
- Colour: three palettes are encoded per `Role` (PRIMARY / SECONDARY / ACCENT) in
  the `palettes` map as `[day presence, day full, night presence, night full]`;
  `applyEmphasis()` interpolates text sizes and colours with `ArgbEvaluator`
  (`colorFor()`), and `fitClockText()` shrinks the clock if it would overflow its
  zone. Night (23:00–07:00) takes the same grey scale one step darker. The screen's
  one colour is the dome's Mumu aqua.
- Content: `rebuildCalendar()`, `rebuildBoard()`, `refreshDome()` rebuild line
  lists; lines are `ZoneLine`s with a `detail` flag — detail lines only show while
  their zone is emphasised (`applyVisibility()`). `refresh()` runs on a 5 s tick.
- Anti-burn-in: `place()` shift, applied as translation on the zone roots
  (independent of the wings' internal `scrollY`). Since stage 5.2 the ordinary
  wander **teleports**: one pseudo-random ground per five-minute slot (seeded
  by the slot, anywhere within ±max(10 dp, w/40) × ±max(10 dp, h/40)), jumped
  to outright — no glide, no steps. (This replaces both the old minute-stepped
  `wander()`, kept for reference, and stage 5.1's continuous `wanderSmooth()`
  glide.) `place()` runs on the 5 s refresh tick, so a new slot lands within
  seconds of its boundary. The **resting level** adds a wide drift on the clock
  zone only: a pseudo-random ground (seeded by the five-minute slot, up to a
  seventh of the screen in either direction), likewise teleported — and every
  teleport inside a rest also advances the resting clock's face (below). The
  only glide left is the fold back to the ordinary wander when the screen wakes
  (600 ms). Hit tests subtract only the ordinary wander, and the resting screen
  takes no hits but the waking touch, so the drift never disturbs them; the full
  state keeps the ordinary wander alone.
- **Battery ring.** A small widget-style ring in the bottom-left corner (the empty
  ground under the calendar wing): 40 dp across, a thin dark-grey track, an aqua
  arc as long as the charge, the percentage small inside it - everything drawn a
  step dimmer than the standby's own palette steps. It is standby furniture only — it
  rides the same wander translation as the zones and the dome, fades out with the
  wings for recording and reply, and never shows at the resting level. Data comes
  from the sticky `ACTION_BATTERY_CHANGED` broadcast read on the refresh tick
  (`refreshBattery()`, no receiver registered). The ring is static: charging
  changes nothing on it - no breathing, no blinking anywhere. At 20% or under it
  turns the cancel red, dimmed like the rest of the ring; night takes the
  night aqua. Colours are handed in by the standby at its
  own steps — the ring only draws.
- **Resting clock faces.** The resting level rotates five faces, advancing at
  every entry and at every five-minute teleport inside the rest (stage 5.2 — a
  long rest cycles through the faces instead of wearing one), all at the resting
  dim step (0.28 day / 0.16 night of the face's base colour — never brighter):
  0 thin white (the standby's own), 1 thin warm ivory, 2 an aqua outline (stroke
  only), 3 a system serif in warm grey, 4 a dot matrix. Faces 2 and 4 are drawn
  by `RestClockView` on canvas (a 3×5 dot font lives there); the rest only
  restyle the `TextClock`. No font files are bundled.

### State machine and gesture interface — `Standby.kt`

- Zone states are the private enum `Focus { CLOCK, CALENDAR, BOARD }` (= S0 / S1 / S2).
- **`setFocus(target)` is the only zone-transition entry point.** It animates the
  emphasis over 260 ms, resets both wings' scroll to the top, and re-arms the
  idle return. The one idle countdown (`idleBack`, armed by `resetIdle()`) is
  state-aware: the standby, in any state, falls straight to the resting level
  after 20 s untouched (stage 5.3 - a wing no longer settles at the clock
  first), a reply or a conversation is closed at 90 s - and it is disarmed
  entirely while the dome records or an answer is owed, so neither state can
  fall to rest.
- **The dome hold is the voice door** (`beginVoicePress()` / `finishVoicePress()`).
  A hold on the dome band (the system's long-press timeout) records in place:
  the wake word pauses (`WakeWord.VOICE_NOTE`), a `VoiceNoteRecorder` runs (its
  real RMS level drives the dome's waveform), the dome grows (`domeGrow`) and
  the wings fade (`wingsOut`, shared with the reply's fade via `applyWingFade()`).
  Sliding the held finger up past 70 dp arms the cancel (hint turns red,
  `R.string.chat_voice_release_cancel`; the dome reddens); lifting sends through
  `ChatModel.sendVoice` — the chat page's own send path — or discards through
  the recorder's `cancel()` (temp file deleted, no draft). A lift that comes
  while the microphone is still being freed is kept as `releasePending` and
  finishes the note the moment the recording starts. Guards are the chat
  page's: not while locked, not during a call, not while `ChatModel.busy`,
  and without the microphone permission the hold only asks for it — a grant
  is not a press. The reply is watched for on the conversation line the send
  made (`awaitLine`, polled; two-minute give-up).
- **The reply state** (`showReply()` / `exitReply()`): entered by a finished
  voice reply or by a card that has just arrived (the first card seen after
  attach is only a baseline). The text sits in the reading column (the chat
  reading column's shape: aqua dot, 20 sp body, 1.45 line height, scrollable);
  a fresh reply starts in `mumu_aqua` and settles to white over 2.5 s. A tap
  anywhere closes it; drags scroll the column. While resting, a new card
  still lights the dome for 15 s (the peek), and a touch on the lit dome
  opens that card as a reply instead of only waking the screen.
- **The conversation state** (`showConversation()` / `exitConversation()`, stage
  5.1, layout and gestures revised 5.2): an upward swipe **that starts on the
  dome band** opens the whole transcript (`ChatModel.lines`, the same lines the
  reply state watches) in the reading column - his lines as aqua bubbles (a
  voice note as the wave glyph and its seconds; the line carries no
  transcript), Muse's as 20 sp body text with the aqua dot. The clock steps
  aside into a narrow rail on the left at full height (the reply state keeps
  its top strip), the wings fade, and the dome shrinks to a small head whose
  hold records exactly as on the standby (slide-up cancel included); sending
  stays in the state and the reply lands in the column. Opening lands on the
  newest line. The column rebuilds on a 600 ms ticker when the conversation
  moves, following the tail unless the reader has scrolled up. Inside, the
  list scrolls **natively**, exactly like any chat app - push up for what
  follows, pull down for what came before; no direction is reversed and no
  overscroll or fling leaves the state. Exits: a tap outside the column, a
  reading drag that slides down into the dome band (sliding home to the
  dome), or 90 s idle. It is separate from the reply state: a reply arriving
  at the standby still opens the reply state, and while the conversation is
  open, arrivals land in the column instead.
- Taps: `tapAt(x, y)` — dome → the unread card as a reply (nothing unread:
  the tap is spent; **no chat screen opens**); calendar zone toggles S1 (and
  requests the calendar permission); board zone toggles S2; clock zone → S0.
  A **double tap** (two clean taps within 300 ms and 48 dp of each other) in a
  standby state drops the screen straight to the resting level (stage 5.3): it
  is told apart at the second tap, which never reaches `tapAt`; the first tap
  has already done its own work. One exception: a double tap starting on the
  dome with an unread card - the first tap opens the reply, and the second
  closes it, as any tap in the reply state does.
  A tap outside every zone fires `onTapOutside` (the activity host ignores it
  since stage 4.1; the dream host ignores it too).
- Gestures: `dispatchTouchEvent()` classifies every gesture first — travel past
  the touch slop is a drag, a tap is a lift without travel. Drags belong to the
  wing `ScrollView`s; a drag ending as a fling goes to `swipe(dx, dy)`:
  S0 swipe right → S1, swipe left → S2; S1 swipe left → S0; S2 swipe right → S0.
  S0 swipe **up** → the conversation state, but only when the swipe **starts on
  the dome band** (stage 5.2; an up-swipe from anywhere else opens nothing).
  The dome's three gestures are told apart by the existing guards: a tap is
  spent on the dome, a hold past the long-press timeout records (any travel
  past 70 dp disarms the hold first), and a quick up-fling lifts before the
  timeout with the hold disarmed on the lift. Swipes are off while recording
  or reading. While the device is locked, taps and swipes change nothing
  (summaries only).
- **Terminal pinning.** `StandbyActivity` (only) calls `startLockTask()` on
  resume: pinned, the status bar cannot be pulled down and other apps'
  notifications stay out. The way out is a **three-second hold on the clock
  zone** (`StandbyView.onClockLongPress` → `stopLockTask()` + `finish()`); a
  small hint line names it for a few seconds when the pin engages. Pinning
  needs the system's own "app pinning" setting — without it the call fails
  and the activity stays the plain immersive screen (Back/Home leave). The
  dream is never pinned. If you change the terminal, keep this exit working.
- Muse's latest card rides `LastCard` (in the same file); the dome shows its
  first line and an unread dot.

### Chat — `ChatPage.kt` + `ChatActivity.kt`

- `ChatActivity` is the standalone full-screen chat: it hosts
  `ChatPage(activity, standalone = true)`. `ControlActivity` hosts the same page
  with `standalone = false` as a fallback inside its navigation. **One rendering
  implementation, two hosts — do not fork the chat UI per host.** Since stage 5
  the standby never opens it (the dome hold and the reply column replaced the
  old doors); it stays as the typed-conversation fallback. The standby's voice
  notes still send through this page's own machinery — `ChatModel.sendVoice`,
  `ChatPage.micGranted` / `ChatPage.requestMic` — so keep that path intact.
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
  `progress(context): List<String>` feed the board zone. The live provider is
  `RemoteBoardData` (stage 5.3): a tiny JSON file, `board.json`, kept on this
  repo's **`board-data` branch** (the repo is public, so the raw URL needs no
  token) and fetched about every 30 min into an on-device cache:
  `{ "generated_at": "yyyy-MM-dd", "lines": [ { "label": "...", "value": "..." } ] }`,
  at most four lines. The board renders each line as two dim columns (label,
  value) above the device's own lines; a file whose generated day is more than
  36 h old gets a dimmer stale marker (「数据旧 · MM-DD」) above the rows instead
  of being hidden. No cache or an unparsable file - the fetch failing is a
  normal state - and the board is the fallback alone: the next alarm and the
  week number. A file that does not parse never replaces the cache.
  `EmptyBoardData` stays as the empty provider. The file is rewritten by a
  Muse-side daily job, not by hand for a release. **Never hardcode personal
  dates or progress into code**; they belong in the data channel.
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
