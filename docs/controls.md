# Controls implementation and real-device checks

- The overlay is an idle-only, draggable start affordance (FloatingController); dragging snaps to the nearest edge, retains the vertical fraction on subsequent shows, and does not start a capture. Its click action is also accessible.
- The foreground-service owner must call hide() on the Android main thread before creating the recorder virtual display. Wait for the system consent and evaluate the first frames for compositor leakage (view removal is immediate, composition is asynchronous).
- Start ShakeDetector only while recording. It uses the accelerometer at a requested ~29 Hz, has a short warm-up, and requires four strong alternating impulses as a two-shake gesture. Thresholds are hypotheses to tune on the POCO, not validated device guarantees. If no accelerometer/register fails, no gesture is armed. The notification stop remains necessary.
- On the POCO: drag the button to each edge in portrait and landscape; ensure Wild Rift controls outside its bounds are unaffected; start and inspect the first/last frames; try grip changes and quick normal inputs; try two deliberate shakes and verify one saved file; test notification stop, denied/revoked overlay permission, canceled Android capture consent, and recording restart.
- Run synthetic detector traces with bash tests/controls/check-shake.sh (JDK and kotlinc, no Android SDK needed for these traces).

## Dismiss the idle floating button

Tap the red dot to record, drag to move it, or hold to dismiss. The visible dot is 32 dp and the touch area is 44 dp square; taps outside that window remain with the underlying app. TalkBack exposes a Dismiss recording button long-press action. Dismissal removes the idle overlay immediately and never requests capture consent. Re-enable it from the app.

Test on the POCO: a short tap should still request capture; a long press should remove the red dot without launching the consent prompt; releasing after the hold must not start capture. Repeat using TalkBack's long-click action. Confirm a drag snaps to its edge without dismissing, and a canceled or multi-touch gesture cannot start capture or trigger a delayed dismissal. Re-arm from the app and repeat. Verify the controller remains absent during actual capture and only returns on the intended post-save or re-arm flow.
