# Apple-native UI（批准的B精修稿）— 实现与历史验证记录

2026-12-08状态：75bb14d已集成到49并装车，原生设置/5GHz状态已观察；49 CarPlay连接未通过。以下development candidate/not installed等语句保留初始实现时点，最新入口见[当前状态](GEELY-8600-STATUS.md)与[最近调整](CHANGES-20261208.md)。

Branch `feat/apple-native-ui-20261207`, base `a95bf38` (45/1.2.13-FORENSICS). The approved visual is
`input/approved/mac-b-refined` (DESIGN.md, index.html, styles.css, app.js, glass.js) of the task
`geely-ui-native-20261207`; this change implements it with Android Views only. It is a **development
candidate**: not installed, not released, no vehicle verification.

## What changed

- **Home (CarPlayHostActivity persistent home and DiPlayActivity home):** DiPlayScreenShell (environment,
  top bar with brand · 连接/设置 tabs · 车机主页, body, toast), DiPlayConnectionView (USB / Wi-Fi tiles,
  status pane with title, lede, phone row, actions, diagram, status pill, three steps, diagnostics pane,
  picker sheet). `DiPlayHomeProgress` derives the three steps from the controller's real `CarPlayStatus`
  (read-only, exhaustive `when`).
- **Settings (DiPlayActivity):** DiPlaySettingsView — category sidebar (the five existing categories in
  their saved order) + panel with inset groups, iOS-style switches, segmented controls and navigation
  rows. Every builder keeps its preference keys, defaults, callbacks, reconnect confirmation and dialogs.
- **Material:** `DiPlayGlass` is a pixel port of the approved `glass.js renderGlass`; the content layer is
  shipped as the two lossless rasters the approved `drawEnvironment` produced
  (`res/drawable-nodpi/diplay_env_1920x{590,720}.png`). Generation source and SHA-256 manifest:
  `scripts/appleui-material/` (approved glass.js byte-for-byte, Chrome headless, stdlib Python). No
  whole-screen screenshot is used as a control; all controls are native Views.
- **Identity:** `scripts/geely-appleui-dev.init.gradle` → versionCode 45 / versionName
  `1.2.13-APPLEUI-DEV` (no new release slot).

Not changed: session owner/lifecycle, USB/AAC/native libraries/helper, audio, HUD, preference keys,
log semantics. The 16 native libraries, the helper and every asset are byte-identical to the base APK.

## Deliberate deviations from the approved canvas (and why)

| Approved | Native | Reason |
|---|---|---|
| Phone row also in USB states | Hidden on USB | Phone selection only applies to wireless; showing it on USB would be untruthful (existing `wiredConnectingViewOmitsSwitchPhone`). |
| Failed actions: 重试 · 换一台 iPhone · 诊断说明 | 重试 · 取消连接 · (换一台 iPhone on Wi-Fi) · 诊断说明 | Existing behaviour keeps a cancel in the failed state; the row stays inside the text column (tested). |
| Paired picker: three rows | Rows + 配对其他设备 row | Existing explicit pairing entry (`onPair`); at 590 the list scrolls inside the sheet. |
| Settings rows are the design's samples | The real rows of each category (e.g. 显示实时帧率, CarPlay 界面缩放, H52 diagnostics, group captions) | Functions are kept; copy and defaults come from the existing builders. |
| Version in the top bar of earlier builds | 关于 DiPlay row in 高级与诊断 shows 版本 … | The approved top bar has only the brand. |
| Focus ring outside the control (outline-offset) | Drawn inside the bounds | Android clips to the parent; same colour and width. |
| Weights 500/600/700 | API 21–27: sans-serif-medium / bold; API 18: regular / bold | `Typeface.create(…, weight, …)` is API 28. |
| letter-spacing | API 21+ only | `setLetterSpacing` is API 21. |
| `text-wrap: balance/pretty` | Not available | No platform equivalent; line boxes and clamps are exact. |
| Arrow keys move **and select** (radiogroup / tabs / categories / segments) | Arrow keys move focus only; Enter/Center selects; focus leaves a group at its edges | Selecting a transport starts a connection (DiPlayActivity) or ends a session (Host); a segment saves or asks to reconnect; a category rebuilds the page. |
| Unlock steps: 发现 ✓ · 建立连接 ✓ · 启动 CarPlay 等待允许 | 发现 ✓ · 建立连接 等待允许 · 启动 CarPlay | `CarPlayStatus.Pairing` happens inside the link step (also on wired connects with a saved pair record); the link is not done yet. |
| Row descriptions `nowrap` + ellipsis | Up to 2 lines + ellipsis | Real descriptions are longer than the samples. |
| CJK punctuation spacing (Chrome) | Platform text shaping | Font engine difference. |
| Status description clamps with an ellipsis | When the clamp cuts it (large font, long real copy): `…` + blue 更多, tappable/focusable, opening the full text in 诊断说明 | A cut description must be readable by touch and D-pad, not only by TalkBack. At the default font the approved samples fit, so nothing changes there. |

DiPlayActivity's home has no stage information, so its steps are hidden (the Host home shows them). Its
phone row replaces the base 选择 iPhone (READY / FAILED, both transports) and 换一台 iPhone (CONNECTING /
CONNECTED, wireless) actions with the same callback; FAILED there is a setup/authentication error, titled
请完成连接设置; DISCONNECTING is shown neutrally (pill 正在断开…, the phone as title, as before).

## Behaviour change to note: transport lock while busy

The approved design locks the USB / Wi-Fi tiles in connecting, unlock and connected (its own selftest:
"禁止点击和方向键切换连接方式"), and the task requires this lock. Base `a95bf38` let the Host switch
transport mid-connection (tear down + recreate) and DiPlayActivity reopen/offer a switch while connected.
With this change the user cancels or disconnects first; the tiles are enabled again in idle and failed.

## Material lifetime

One process-wide `DiPlayGlassStore` (application context only) serves every attached shell, so a rebuilt
screen (DiPlayActivity re-renders on category/picker changes) reuses the decoded environment and the glass
instead of decoding and blurring again. It is freed shortly after the last shell detaches, when the Host
hides the panel for projection and no other visible shell uses the store, and on `TRIM_MEMORY_UI_HIDDEN`.
A failed decode or render is latched (no retry loop from onDraw) until the next release.

Cancellation (independent review P2 on 53379ec, fixed in the follow-up commit): the environment and its
glass belong to one epoch with a `DiPlayGlassToken`; shadows (independent of the environment) use a
store-lifetime token. Release cancels both; a size change cancels only the epoch. The long loops poll the
token between rows/passes (environment pixels, every blur row/column, downsample rows, every glass row,
before/after the single Skia shadow draw); the single `BitmapFactory` decode is the one uninterruptible
call and is checked right after. Cancelled work stops at the next checkpoint, recycles its unpublished
bitmaps, posts nothing and is never latched as a failure. A queued stale glass task reads the environment
from its epoch when it starts, so it does not keep a dropped environment alive. Only the owning shell (the
most recently attached shell with a visible window) may change the size, so another visible shell of a
different size keeps its opaque fallback instead of cancelling the owner's work.

Disk cache (ADR-0019, 2026-12-08 repair branch): the releases above are unchanged, but the glass pixels the
main thread has published are also written (on a separate low-priority thread, atomically, CRC-checked,
in 64 KiB cancellable chunks) to `cacheDir/diplay-glass/<format-kit-versionCode-lastUpdateTime>/`. The 32 MiB
budget covers the whole `diplay-glass` root (old versions, temporary files, the complete temporary file
before its rename); a write that cannot be made to fit is refused. Pending writes belong to one owner that
holds at most 5 MiB of pixels (queued + running; overflow dropped, never run on the caller) and drops an
epoch's queued writes at its release/resize; a write blocked inside one OS call keeps its counted array until
that call returns. After a release the
environment task only decodes the raster when that size has cached glass; each glass is read back, and a
miss builds the blur levels once, lazily and cancellably. Host measurement: back/reopen worker time from
≈ 67–81 ms (JIT) / ≈ 2.0 s (-Xint) to ≈ 11–15 ms, pixel-identical; the first open after install is
unchanged. One `DiPlayGlass` line per epoch reports first-batch time, decode, levels (or skipped) and
glass hit/miss. Car timing is not measured.

Coordinates: `designRectOf` starts from the surface's own background box (scroll offset included), so a
surface that scrolls its own content (the 车机主页 marquee button) samples the environment behind its box.

## 简洁模式 (设置 → 显示, user decision 2026-12-08)

One APK, one runtime switch. 设置 → 显示 → 外观 → **简洁模式** (native switch, key `simple_mode` in the
existing `diplay` preferences, **on when nothing is saved**):

- **On** = the graphite look the user approved on the car (the screens before any material is decoded):
  the environment's static base gradient (34,36,41 → 23,24,28 → 14,15,18), panels/controls in the solid
  pre-render fill rgba(30,31,35,.74) with the 1 px line, the same dark text levels and the blue actions. No
  reduced-transparency dimming, no folds/highlights, no shadows. It is a mode of `DiPlayGlassShell`
  (`simple`), not a failure path: the shell, the glass backgrounds and the overlay layer never call
  `DiPlayGlassStore` (no environment decode, glass or shadow task, no material cache); turning it on frees
  the material.
- **Off** = the approved B glass, unchanged (23 of 24 glass captures byte-identical to the previous
  delivery; the 24th is the 显示 page with the new group).
- Every attached B shell listens to the saved choice, so the open settings page, the Host home (also under
  projection) and the picker/diagnostics overlays follow at once: no recreate, no reconnect, the settings
  page/scroll/focus stay. Connection, authentication, audio, HUD, USB and the OEM bars are untouched.
- The existing reconnect note keeps introducing 显示与性能 (spacing moved above the note).

## Car finding: material not restored after projection Back (glass, c6d0ceb)

Evidence (Windows, API 18 car, c6d0ceb): full-material home → 打开 CarPlay → Back (session kept) → the tabs
and the rail tiles show glass, the environment and the right panel stay solid ~1 min. Pixel check of the
screenshots: the environment is exactly the shell's fallback gradient (23,24,28 / 14,15,18) and the right
panel the background's fallback fill over it, i.e. both recorded the not-ready state and were never
invalidated again.

Model (`DiPlayGlassBackRecoveryTest`, Robolectric sdk 23): the API 18 hardware renderer re-records a view's
own display list only when the view is invalidated (or on requestLayout). Two test-SDK differences are
handled: Robolectric draws no window (the model records each surface only when the framework's own
`PFLAG_INVALIDATED` is set), and from API 23 `View.onVisibilityChanged` pushes visibility into background
drawables (an extra invalidation of every surface that API 18 does not have; neutralised by presetting the
drawables' state). Result: after Back only the shell and the right panel (requestLayout ancestors of the
refreshed status) re-record; the tabs and tiles reuse recordings that still hold the bitmaps of the epoch
released when the projection was revealed. That is the car's partition.

Root-cause hypothesis (one sentence): `DiPlayGlassStore.release()` dropped the waiting lists without
invalidating anyone, so on API 18 every surface that had recorded the not-ready state when a release came
(projection hide, `onLowMemory`, trim) kept that recording for good, and every surface not invalidated
kept a recording of the released epoch.

Reproduced on c6d0ceb with the platform callback: Back, the first frame records the not-ready state, then
`Application.onLowMemory()` → exactly the environment and the right panel stay on the fallback (RED); and
after Back the tabs/tiles never re-record (RED). Fix: `release()` invalidates every user shell subtree
after dropping the epoch — a visible shell redraws and requests its material at once, a hidden one carries
the invalidation to its next showing. Nothing is kept longer (still freed on hide / trim / low memory /
last detach); cancellation, the 24 MB cap, the failure latch and the size owner are unchanged (store tests
10/10). Mutation: without the invalidation both regressions fail again.

Boundary: which release reached the car's home after Back is not observable here (the captured
`DiPlayGlass` log was empty). The store now logs at INFO under tag `DiPlayGlass`: each release with its cause
(`home hidden`, `low memory`, `trim N`, `last shell detached`, `simple mode`) and the shell count, each
environment load start/ready time, and the first size refusal per epoch; the latched failure was already a
warning. Windows' car run with `logcat -s DiPlayGlass` (glass mode: 简洁模式 off) closes it.

## Review fixes (independent review FINAL-2/3, three P2s)

All three are fixed in the follow-up commit after `2a9e718`. Each was first reproduced by failing tests
on the unfixed source.

- **knownEmpty and the paired-list backend.** The picker remembered an "empty paired list" result as a
  plain flag. In this sequence the Host is never recreated, so the flag survives:
  1. Car Bluetooth (OEM) has an empty list.
  2. Switch the tile to USB in place.
  3. Open 设置 and change 车机蓝牙 → 系统蓝牙.
  4. Return to the Host and switch the tile back to Wi-Fi in place.

  The stale flag then routed the phone row to the EMPTY guide and hid phone B, which is bonded through
  the system. (A plain Wi-Fi backend change recreates the Host and cannot show this.)
  Cause: the empty result was not bound to the backend that produced it. Fix: the result is stored
  together with the `GeelyBluetoothConnectionEnabled` value it was computed for; `knownEmpty` is true
  only while that value is unchanged. A new lookup or opening pairing clears it.
- **诊断说明 and projection.** Opening the pane did not hold the home: the Host revealed the projection
  on MAIN ready (`shouldRevealProjection` ignored the pane), and DiPlayActivity's deferred entry
  ignored it as well. In addition, `show(model)` closed the pane by itself whenever the next state had no
  diagnostics button (for example CONNECTED). Cause: the pane was not part of the `overlayOpen` hold, and
  state rendering owned the pane's lifetime. Fix:
  - `DiPlayConnectionView.overlayOpen` (picker or pane) now holds the Host reveal and DiPlayActivity's
    `DeferredReentry`.
  - `show()` no longer closes the pane; only the user closes it (返回 button, Back key).
  - Closing calls `onDiagnosticsClosed`, wired to the existing re-evaluation of each owner
    (`updateDebugOverlays` / `refreshStatus`). This uses the existing gates, which reveal or enter once.
    - Host: a MAIN replaced while the pane was open is not revealed.
    - DiPlayActivity: the existing `DeferredReentry` drops the request only if no refresh ran between
      the replacement and the close. Otherwise the existing helper re-arms for the new session; see
      "Existing deferred-entry boundary" below.
  - On the Host, Back closes the pane first; it is not counted as a manual home.
  - No new session or settings owner was added.
- **Full text at large font.** At font scale 1.3 the clamped description was cut by `TextView`'s own
  ellipsis. The full text was only in `text`, so touch and D-pad users could not see it. Cause: the
  clamp had no visual path to the rest of the text. Fix:
  - When the real measured layout overflows the clamp, the description is shortened to the longest
    prefix that fits followed by `… 更多` (in the theme's blue), measured with the same `TextView`.
  - The cut description becomes clickable and focusable, with a focus ring, and its `contentDescription`
    is the full text.
  - Activating it, and also the 诊断说明 button, opens the pane, which then shows the full description
    above the help items. The pane scrolls.
  - If the description fits (every approved default-font sample), nothing changes: it is not
    focusable and the pane has no extra block.

## Review fix FINAL-4: the late MANUAL hotspot state closed 诊断说明

New UI fix in the follow-up commit after `5fb4c6e`.

- **Reproduction:** MANUAL hotspot mode. `DiPlayActivity.onResume` submits the real asynchronous
  `READ_STATE`. The test holds it at the platform `WifiManager.getWifiApState` call, the one
  `CarHotspotTools.readState` makes on the hotspot worker, until:
  1. the user has opened 诊断说明;
  2. the session's MAIN is ready (the deferred entry is armed).

  It then releases AP state 13 (ENABLED) or 11 (DISABLED), and the worker's real main-thread
  completion runs. Both states closed the pane and started `CarPlayHostActivity` under it. The opened
  full text of a cut description was lost as well.
- **Cause:** the State branch of `completeCarHotspotAction` refreshed the home with `render()`. That
  built a new `connectionView`, which dropped the open pane, its full text and focus. The
  `refreshStatus()` inside `render()` then saw no overlay and entered.
- **Fix:**
  - The late state updates an existing home **in place** with `refreshStatus()`, which already carries
    `hotspotOff`. The pane, an open picker, the full text and focus all stay.
  - Settings pages keep `render()` as before.
- **Same cause, other triggers:** these were checked and fixed the same way, without a new owner and
  without changing how the page is built.
  - `onConfigurationChanged` (DiPlayActivity handles `uiMode`, so a car day/night switch rebuilds
    the home).
  - Returning to DiPlayActivity (`onResume` rebuilds the home).

  `render()` now re-opens an open 诊断说明 on the rebuilt home, with the same full text, *before*
  `refreshStatus()` evaluates the deferred entry. An explicit navigation (`onNewIntent`) still shows a
  fresh home, which already drops the armed entry. After such a rebuild, closing returns focus to the
  诊断说明 button rather than to the description, because the new description is not measured yet.

## Existing deferred-entry boundary (since c054b0be, not changed here)

`DeferredReentry.decide` returns ARM while an overlay is open before it checks for a replaced session.
`updateDeferredCarPlayReentry` binds every ARM to the current session token. This affects settings and
the picker as well as 诊断说明:

1. Session A is replaced by B while an overlay is open.
2. A refresh runs while the overlay is still open (the 1 s tick).
3. The arm is now B's, so the close enters B if B is ready.

Recorded with real Activities in `out/review4/boundary-record.txt`: armed for token 1, re-armed for
token 2, the close entered `CarPlayHostActivity`. Only a replacement with no refresh before the close
is dropped (`diPlayHomeDoesNotEnterAReplacedSessionAfterTheDiagnosticsClose`). This UI work does not
change the session owner or this order.

## Verification on this Mac

- `:shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb
  -PgeelyPerformanceStage=B -PgeelyWifiQuiet=false --init-script scripts/geely-appleui-dev.init.gradle`:
  shared 941 / 0 failures / 4 skipped (= base); common 435 / 0 failures / 26 skipped (base 346; the skips
  are the 24 render captures, which only run with `DIPLAY_RENDER_OUT`, and the 2 wall-clock cancellation
  probes, which only run with `DIPLAY_GLASS_PROBE`); lint 0 errors / 6 warnings (the same pre-existing six).
- Review-fix tests:
  - `HostKnownEmptyBackendTest` (2): the real USB-bypass sequence without recreate selects phone B
    after the backend change; a lookup still running when the backend changes is dropped and marks
    nothing empty.
  - `DiagnosticsProjectionHoldTest` (9):
    - Host: the pane holds the home on MAIN ready, and closing it reveals once.
    - Host: a MAIN replaced while the pane is open is not revealed.
    - Host: Back closes the pane, not as a manual home.
    - DiPlayActivity: the pane stays open through CONNECTED, and closing it enters the Host exactly once.
    - DiPlayActivity: a replacement with no refresh before the close is not entered.
    - FINAL-4: the pane survives a day/night change and a return to the Activity, with no entry under it
      and one entry on close.
    - FINAL-4: at large font, the rebuilt pane keeps the same full text.
    - FINAL-4: an explicit new-intent home is fresh and does not enter.

    These step-by-step cases use Wi-Fi P2P hotspot mode, as `DiPlayStartupTest` does, so that no
    background read completes at an arbitrary step. The MANUAL read is covered on its real path by:
  - `ManualHotspotDiagnosticsHoldTest` (4), FINAL-4: the real `READ_STATE`, held at the platform
    `getWifiApState` by a Robolectric shadow and released late.
    - ENABLED and DISABLED: the pane stays open on the same view, the ready session is not entered,
      and the user's close enters once.
    - Large font, D-pad: the opened full text and the pane's focus stay; Back returns focus to the
      description.
    - The off-hotspot reminder still appears in place on the READY Wi-Fi home.
  - `DiPlayFailedFullTextTest` (4): uses the real Host failed model.
    - 590/720 × font 1.0/1.3: a cut description ends in 更多, stays inside the text column, and
      tap/Center shows the whole text in the visible pane.
    - D-pad Up from the phone row reaches it.
    - 诊断说明 shows the same full text.
    - The default-font approved sample is not changed.
  - Results on the unfixed source:
    - `HostKnownEmptyBackendTest`: 1 of 2 failed.
    - `DiagnosticsProjectionHoldTest`: 4 of 5 failed.
    - `DiPlayFailedFullTextTest`: 3 of 4 failed.

    Each class's remaining test is a guard that passed on the unfixed source and still passes: a dropped
    stale lookup, a replaced session not entered, and an unchanged default composition.
  - FINAL-4, on `5fb4c6e`: `ManualHotspotDiagnosticsHoldTest` failed 4 of 4, in 2 of 2 runs. With only
    the `render()` re-open removed, the day/night, return and large-font rebuild cases failed. The
    explicit new-intent guard passes either way.
- New tests: `DiPlayConnectionViewTest` (rewritten: 590/720 frame geometry, tile/panel flush, CSS line
  boxes, transport lock in busy states, long names, failed actions in the text column, modal picker
  inertness/Esc, sheet width, diagnostics pane, large font, compact), `DiPlaySettingsBTest` (five
  categories in saved order, real keys behind switches/segments/row taps, about sub-page and back,
  accessibility class, D-pad), `DiPlayGlassKitTest` (port vs Chrome goldens: max 1 level, alpha exact),
  `DiPlayHomeProgressTest`, `DiPlayGlassStoreTest` (shared store, release after the last shell, failure latch
  for glass and environment, running environment/glass cancellation on a real worker held mid-computation
  by `DiPlayGlassToken.probe`: no further checkpoint after the cancel, nothing posted, the next generation
  runs and matches the kit; queued environment/glass/shadow tasks do no work; a resize keeps shadow work;
  a hidden or differently sized shell does not cancel the visible owner's build). The tests fail against
  five mutations of the fix (no checkpoint throw, no owner check, hidden shell releases all, resize cancels
  shadows, cancellation latched); arrow-key, Back and action-callback cases. Updated with justification: HostPersistentHomeTest and
  SingleWindowConnectingTest (settings moved to the header tab), SingleWindowConnectingTest and
  DiPlayStartupTest (switch phone through the phone row).
- API 18: `scripts/check-api18-bytecode.py` on the final DEX vs the base DEX — three new references, all
  guarded: `Typeface.create(Typeface,int,boolean)` (SDK_INT ≥ 28), `TextView/TextPaint.setLetterSpacing`
  (SDK_INT ≥ 21). LRU caches use plain `LinkedHashMap` (a Kotlin subclass would carry API 24 bridges).
- Native renders (Robolectric NATIVE graphics, host Skia, host fonts) of 20 states compared with Chrome
  captures of the approved page: `DiPlayNativeRenderCapture` (env-gated). The review fixes add four
  large-font captures (failed 720, real long failure 720, full text in 诊断说明 at 590/720). Of the 20
  existing captures, 19 are byte-identical after the fixes; `home-failed-largefont-590` changed only by
  the `… 更多` ending.

## Not covered (needs the car)

- 简洁模式 and the glass Back recovery on the API 18 car (display lists, memory with a live session); the
  model above is not the car's GPU. The release cause after Back (see `DiPlayGlass` log). The car's look of
  简洁模式 vs the earlier car screenshots.

- Any rendering on the API 18 head unit: hardware-accelerated path/bitmap drawing, BlurMaskFilter in
  software layers, fonts (no PingFang/SF; the car's CJK font metrics), frame time of glass rendering and
  the first-frame fallback, memory (at 590: decoded environment 4.5 MB + sample levels ≈ 8.5 MB; at 720:
  5.5 MB + ≈ 10.4 MB; plus the glass/shadow cache bounded at 24 MB; all released when the panel is hidden
  or on TRIM_MEMORY_UI_HIDDEN) and whether that budget is acceptable next to video decoding on the car. Robolectric renders are **not** device verification.
- D-pad / rotary input and TalkBack on the car; touch feel (press scale, spring) at the car's frame rate.
  Where the car's CJK font cuts the description (and so shows 更多) differs from the host font.
- Real OEM paired-list behaviour on the car when switching 车机蓝牙/系统蓝牙. Real MAIN timing while
  诊断说明 is open, and the reveal/entry after it closes.
- The car's real `getWifiApState` timing and values in MANUAL mode. The car's real day/night
  configuration change while 诊断说明 is open.
- Real connection flows end-to-end (USB, Wi-Fi, unlock prompt, failure, reconnect, picker with OEM paired
  phones, pairing hand-off to the OEM launcher), boot/auto-connect, and the 590↔720 switch with a live
  session.
- Install over the currently installed build (signing on the car is not established by this build's
  task-level debug key).

## Pre-existing, not changed here

- If `DiPlayBootstrap.ensure` fails in `CarPlayHostActivity.onCreate` (missing offline authentication
  assets), `onCreate` returns before loading `wirelessEnabled` and `onResume`'s `syncTransport` recreates the
  finishing Activity repeatedly. Reproduced identically on base `a95bf38` under Robolectric (stack overflow
  in recreate); outside this UI task.
- Unit-test fixture for the HUD bridge (HUD code `shared/.../hud/BydHudBridge.kt`, since `9e4e2a1`,
  not changed). Windows failed on exact `5c27c04` with 1 of 430 common tests:
  `ManualHotspotDiagnosticsHoldTest`, inside `controller.setup()`, before any hotspot assertion. The
  cause, verified in Robolectric 4.17 bytecode:
  - `BydHudBridge` is process-wide. It keeps the first application context it sees, and while unbound
    its daemon re-binds the SOME/IP gateway every 300 ms.
  - Every bind reaches the *current* test's `ShadowInstrumentation`. `ShadowContextImpl` resolves it
    from the current `ActivityThread`, whichever context makes the call.
  - Each test gets a fresh instrumentation. Its unbindable list stays empty until that test's
    `@Before` calls `declareComponentUnbindable`.
  - A tick between the environment reset and `@Before` is accepted. It queues
    `onServiceConnected(null, null)` on the main looper (no `ComponentName` configured). Declaring the
    component later does not remove it, so the next idle throws on the bridge's non-null `name`.
  - Because a successful bind leaves the bridge bound, this hits at most one test per sandbox, which
    depends on timing and test order. Shielding only some classes would move it to another class.

  `SomeIpGatewayIsolationTest` reproduces this deterministically. One test leaves its application in the
  bridge; the next test runs the bridge's own `tick()` before declaring the gateway, then declares it
  and idles. That gives the same stack, failing in 3 of 3 runs without the fixture.

  The fix is test-only. `common/src/test/resources/robolectric.properties` registers
  `NoSomeIpGatewayShadow` for every common test. This `ShadowContextImpl` subclass refuses only the BYD
  SOME/IP gateway: it returns false with no callback, which is what Android does for a missing service.
  It is part of the sandbox configuration, which is applied before each test's reset, so the window does
  not exist. Every other bind keeps Robolectric's behaviour (test step 3). The fixture also applies with a
  class-level shadow under NATIVE graphics (test step 4). The real MANUAL `getWifiApState` path and all
  its assertions are unchanged.

  The exact refusal counts in steps 2 and 4 are read and asserted while holding the bridge's own
  `lock`, the monitor its 300 ms daemon `tick()` takes. A daemon tick therefore cannot land between the
  read and the count: in the fa4e531 version, an ordered concurrent tick made it +2. Step 5 starts a
  production `tick()` on another thread inside the locked interval, checks that it waits `BLOCKED`, and
  confirms it runs only afterwards. The test's own tick re-enters the monitor.

  This says nothing about the car. The car has no BYD gateway and `bindService` is expected to return
  false there, but that has not been verified on the car.
