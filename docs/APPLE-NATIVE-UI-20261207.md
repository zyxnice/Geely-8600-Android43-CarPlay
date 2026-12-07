# Apple-native UI (approved B 精修稿) — development candidate, 2026-12-07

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
    (`updateDebugOverlays` / `refreshStatus`). This uses the existing gates: the projection is revealed
    or entered once, and only if the same session's MAIN is still the current one. A replaced setup is
    not entered.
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

## Verification on this Mac

- `:shared:testDebugUnitTest :common:testDebugUnitTest :mobile:lintGeelyUsb :mobile:assembleGeelyUsb
  -PgeelyPerformanceStage=B -PgeelyWifiQuiet=false --init-script scripts/geely-appleui-dev.init.gradle`:
  shared 941 / 0 failures / 4 skipped (= base); common 422 / 0 failures / 26 skipped (base 346; the skips
  are the 24 render captures, which only run with `DIPLAY_RENDER_OUT`, and the 2 wall-clock cancellation
  probes, which only run with `DIPLAY_GLASS_PROBE`); lint 0 errors / 6 warnings (the same pre-existing six).
- Review-fix tests:
  - `HostKnownEmptyBackendTest` (2): the real USB-bypass sequence without recreate selects phone B
    after the backend change; a lookup still running when the backend changes is dropped and marks
    nothing empty.
  - `DiagnosticsProjectionHoldTest` (5):
    - Host: the pane holds the home on MAIN ready, and closing it reveals once.
    - A MAIN replaced while the pane is open is not revealed.
    - Back closes the pane, not as a manual home.
    - DiPlayActivity: the pane stays open through CONNECTED, and closing it enters the Host exactly once.
    - A replaced session is not entered.

    The DiPlayActivity cases set the hotspot mode to Wi-Fi P2P, as `DiPlayStartupTest` does. Otherwise
    the asynchronous hotspot state read from `onResume` re-renders the view mid-test and makes it flaky.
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

- Any rendering on the API 18 head unit: hardware-accelerated path/bitmap drawing, BlurMaskFilter in
  software layers, fonts (no PingFang/SF; the car's CJK font metrics), frame time of glass rendering and
  the first-frame fallback, memory (at 590: decoded environment 4.5 MB + sample levels ≈ 8.5 MB; at 720:
  5.5 MB + ≈ 10.4 MB; plus the glass/shadow cache bounded at 24 MB; all released when the panel is hidden
  or on TRIM_MEMORY_UI_HIDDEN) and whether that budget is acceptable next to video decoding on the car. Robolectric renders are **not** device verification.
- D-pad / rotary input and TalkBack on the car; touch feel (press scale, spring) at the car's frame rate.
  Where the car's CJK font cuts the description (and so shows 更多) differs from the host font.
- Real OEM paired-list behaviour on the car when switching 车机蓝牙/系统蓝牙. Real MAIN timing while
  诊断说明 is open, and the reveal/entry after it closes.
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
