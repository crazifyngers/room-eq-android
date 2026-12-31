# Room EQ for Android

Room EQ measures a speaker with a USB measurement microphone and writes a parametric EQ (PEQ) for it into the player's DSP in [Music Assistant](https://music-assistant.io). The phone plays the test sounds through the speaker (Music Assistant fetches them from the phone), records the room with the microphone, works out the response, fits a set of filters to a target curve and applies them to the speaker, with a read-back check and an Undo.

It is a personal-scale tool and not affiliated with Music Assistant or any microphone maker. Use it at your own risk: the app plays loud test sounds on your speakers and changes their DSP settings.

## What it does

- **Measures** with logarithmic sweeps (several sweeps per spot, with a pause to nudge the mic) or a moving microphone (periodic pink noise). Every sweep carries an acoustic timing reference, so the capture lines up with playback and the clock drift between phone and speaker is measured and corrected.
- **Checks itself:** per-frequency signal-to-noise ratio, harmonic distortion, a compression check (the same sweep at two levels), lost or late microphone data, clock outliers and a usable-range rule are reported next to the result, and a bad sweep is asked for again.
- **Applies the microphone's calibration file** (REW/miniDSP style text file).
- **Combines spots** into one room response: the main spot counts more, or the whole room counts equally.
- **Fits** up to 20 parametric filters per side to a target curve (flat, Harman-style, B&K, Olive/Toole slope, a REW-style room curve, or an imported curve file), following REW's automatic-EQ rules. The sum of all filters never goes above 0 dB. Three fits are offered (most accurate; fewest filters with peaks within 1.0 dB or 1.5 dB) and a table shows filters against error.
- **Applies** only this app's own `parametric_eq` filter in the speaker's Music Assistant DSP chain (other filters stay), reads the configuration back and checks it. If the speaker's DSP is off, Apply also turns it on, after asking when that would switch other filters on. **Undo** restores the previous configuration exactly, and asks first when the DSP was changed after the Apply. A protective high-pass can be added as a separate filter.
- **Stereo:** for a left/right pair it measures both sides together (Combined) or one side at a time (Individual) and writes a per-side correction.
- **Follows the speaker's sample rate:** the test sounds are made at the rate Music Assistant reports for the speaker.
- **Keeps sessions:** every measurement is saved on the phone and can be re-fitted, refined (measure again with the EQ on and adjust the filters), compared, exported as a JSON file (Download/RoomEQ) and as an APO/REW-style filter text, and deleted.

## Requirements

- An Android phone or tablet, Android 8.0 (API 26) or newer. A recent version is recommended.
- A USB measurement microphone that Android records from as a USB audio device, ideally with its calibration file. The app is developed with a Dayton UMM-6.
- [Music Assistant](https://music-assistant.io) 2.10 or newer with **DSP** available on the player (the player's DSP config is read and written through Music Assistant's websocket API), reachable over **https** from the phone, and a long-lived token from an **admin** user (Settings > Profile in the Music Assistant web UI). The token is stored encrypted with a key in the Android Keystore and is never shown or exported.
- The phone and Music Assistant on the same private network. The phone serves the test sounds to Music Assistant over plain HTTP on a private (RFC 1918) address, only while they play and up to 30 seconds after; connections from other sources are refused. (Music Assistant checks TLS certificates, and a phone has none it would accept.)
- Grouped players cannot be measured (Music Assistant switches DSP off for them): ungroup first.

## Install

Download the APK from the project's releases page and install it (allow installs from your browser or file manager). To get updates, add the repository's releases page to [Obtainium](https://obtainium.imranr.dev/).

The APK is signed with a key that only the maintainer holds. To check a download:

```sh
apksigner verify --print-certs room-eq-<version>.apk
```

The certificate's SHA-256 digest is `f147f312d7f91920600cd00f4f1fb7be68eaceade52d4d6b0908fac4313a0b56`.

## First run

1. Open **Music Assistant** on the main screen: enter the server address (https only) and the token. Nothing is pre-filled.
2. Pick the **Speaker**. The DSP chain is listed with this app's fit marked.
3. Plug in the microphone, load its calibration file, and run the silent **Mic check**.
4. **New measurement:** pick the target, the sweep mode and the weighting, then measure three to five spots (one of them the main spot). The first press asks you to confirm that test sounds will play on the speaker at its current volume.
5. Look at the result, fit a curve, and **Apply**. The sheet shows exactly which bands change. **Undo** is on the main screen.

Test sounds are loud. Start with a low volume and raise it only as far as the level check asks.

## Build

Requirements: JDK 17, the Android SDK (platform 35, build tools 35.0.0) and network access for the first build. No other tools are needed; the Gradle wrapper pins Gradle 8.14.8 (Android Gradle Plugin 8.13.2, Kotlin 2.2.21).

```sh
./gradlew test :app:assembleDebug          # all unit tests + debug APK
./gradlew :app:assembleRelease             # release APK (see signing below)
```

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`. `local.properties` with `sdk.dir=...` (or `ANDROID_HOME`) tells Gradle where the SDK is.

The Robolectric screenshot tests render every screen to PNG and need about 3 GB of memory; run `:app:testDebugUnitTest` in its own Gradle call and give Gradle a heap of at least 1.5 GB (the repository sets 2 GB).

### Signing

The release build is signed with a key given by environment variables, never committed:

```sh
export ROOMEQ_KEYSTORE=/path/to/release.keystore
export ROOMEQ_KEYSTORE_PASS_FILE=/path/to/file-holding-the-password
export ROOMEQ_KEY_ALIAS=roomeq        # optional, default "roomeq"
./gradlew :app:assembleRelease
```

Without these variables the release build is signed with your local debug key (fine for trying it out). A build signed with another key cannot be installed over the published APK.

## Modules

| Module | Contents |
| --- | --- |
| `:core` | Pure Kotlin/JVM, no Android. All signal processing: sweep and noise generation, deconvolution, calibration files, averaging, smoothing, the usable-range and quality checks, target curves, the PEQ fitter and biquad maths. |
| `:ma-client` | Pure Kotlin/JVM. Music Assistant websocket (TLS) client, `DspEditor`/`DspService` (edits only this app's filter and turns the DSP on if it was off, read-back check, undo snapshots), and a fake Music Assistant server for the tests. |
| `:engine` | Pure Kotlin/JVM. The measurement session: stimuli, capture orchestration, spot and moving-mic measurement, combine, fit, apply, the session file format and export, and the plain-HTTP server for the test sounds. |
| `:app` | The Android application `app.roomeq.android` (minSdk 26, target 35): screens, audio capture and playback, the Keystore-backed token store, the foreground service that serves the test sounds. |

Almost all logic is in the three JVM modules so it can be tested on a computer. Test data in `*/src/test/resources` are anonymised example measurements.

## How it works

1. **Test sounds.** The app makes three WAV files itself: a 5 s logarithmic sweep with a short chirp before and after it (the timing references), the same sweep 6 dB quieter, and 70 s of periodic pink noise. They are made at the speaker's sample rate, are checked by size and sha256 every time they are served, and Music Assistant fetches them from the phone over plain HTTP on the local network. The server opens right before a test sound, closes 30 seconds after the last one has ended (at once when a measurement is stopped or fails, or the screen is left), and has a new port and random path every time it opens; it answers GET and HEAD with byte ranges, from private addresses only. A foreground service keeps the app serving with the screen locked. As an option, a hosted https folder can be used instead; a hosted file is accepted only if it is byte for byte the file the phone made.
2. **Capture.** 2–3 s of room noise is recorded first (for the SNR), then the sweep. The timing chirps give t=0 and the clock offset between the microphone and the speaker's clock (in ppm); the capture is resampled by that offset before analysis.
3. **Analysis.** Each sweep is deconvolved with the inverse sweep (Farina), windowed to the direct sound, calibrated with the microphone file and smoothed with a variable octave smoothing. A spot's sweeps are averaged in power (never coherently). Distortion is read from the harmonic impulse responses.
4. **Combine.** Spots are shape-normalised, outliers are found, levels are aligned and the spots are averaged by power with SNR gating and trimming (rules adapted from Music Assistant's draft room-correction code, see `THIRD_PARTY_NOTICES.md`).
5. **Fit.** The PEQ fitter searches peaks and, where REW's rule allows, shelves, for each filter count, under the rule that the summed EQ never exceeds 0 dB on a dense grid. Boost and cut limits per filter, flatness goal, narrow-bass handling and the number of filters are settings.
6. **Apply.** One `parametric_eq` filter owned by the app is written before the safety limiter, the configuration is read back and every band is compared; a fingerprint marks the filter as the app's own so that it is never mistaken for yours. Each Apply stores an undo snapshot.

## Limits

- Music Assistant only: there is no other output target. The app needs Music Assistant's DSP and an admin token.
- The correction is a set of parametric filters (peaks and shelves, up to 20 per side) plus an optional high-pass. It does not do FIR, time alignment or phase correction.
- Combined stereo measures the sum of both sides at the microphone; use Individual for a pair with different rooms or levels per side.
- Without a calibration file, levels are relative (20 Hz–20 kHz) and the result is only as flat as the microphone itself.
- The analysis range is limited by the signal-to-noise ratio and the microphone's calibration range; the app reports the usable range per spot and fits only inside it.
- Analysis and fitting are heavy on a phone: a fit takes under a minute on a recent device and longer on an older one.
- Only tested with a Dayton UMM-6 and Music Assistant 2.10.x.
- Android keeps the screen on during a measurement; background restrictions on some phones can still interrupt the capture (the app reports dropped connections and lost microphone data).

## Tests

```sh
./gradlew :core:test :ma-client:test :engine:test
./gradlew --stop
./gradlew :app:testDebugUnitTest
```

Some serving tests use ffmpeg/ffprobe 7.x from `$ROOMEQ_FF_DIR` and need a private (RFC 1918) address on the host; they skip with a message without them.

## Dialog button roles

Every platform dialog (`AlertDialog`) in the app is built from one function, `Ui.roleDialog`, and every button in it has a role. Bottom sheets are the exception: `Sheet` (in `ui/Shell.kt`) builds its own `Dialog` and follows the same rule with its own buttons (see below). The roles decide the look and the position of the button, so the dialogs behave the same everywhere.

### The one rule

**The filled button marks the default or expected next action.** A repeat, a "do it anyway" or a destructive action is never the filled default.

### The four roles

`DialogRole` (in `app/src/main/kotlin/app/roomeq/android/ui/DialogRoles.kt`):

| Role | Look | Use for |
| --- | --- | --- |
| `EXPECTED` | Filled, accent color. At most one per dialog; always the rightmost button. | The default next step: Save, Apply, Done, Close, the safe fix. |
| `ALTERNATIVE` | Quiet (plain text). | Another way forward: Run again, Try again, Retry, "Keep anyway", "Measure anyway", "Apply anyway", Overwrite, extra actions such as Export details. |
| `DESTRUCTIVE` | Red text and red outline, **not filled**. At most one. | Stop measuring, every delete, clear the calibration, stop the level match or the blind test. A dialog with a destructive button has no filled button. |
| `CANCEL` | Quiet. | Cancel, Keep, Discard, Close when something else is expected, Stop on a progress dialog. |

### Placement

Left to right: `CANCEL`, `ALTERNATIVE`, `DESTRUCTIVE`, `EXPECTED`, so the answer the dialog expects is always on the right. A dialog has 1 to 3 buttons. Buttons with the same role keep the order you pass them in. `roleDialog` sorts them for you and puts the role on each platform button as its `tag`.

Bottom sheets (`Sheet`) follow the same rule with stacked buttons: `sheet.danger("Delete")` is a red outline (never filled) above a quiet `sheet.secondary("Keep")`. `sheet.primary(...)` is the filled button of a sheet. A sheet button that repeats something (the Fit settings sheet's "Fit with these settings") is restyled with `Buttons.style(button, pal, filled)`: filled only while a setting differs from the one the curve has, quiet otherwise.

### Kind of action to role

| Kind of action | Buttons |
| --- | --- |
| Confirm a write (Apply, Save, Restore) | Action `EXPECTED`, Cancel `CANCEL` (`ui.confirm`) |
| Repeat (Run again, Try again, Retry) | `ALTERNATIVE` next to the `EXPECTED` Done or Close |
| "Anyway" on a warning | "Keep anyway", "Measure anyway", "Apply anyway" are `ALTERNATIVE`; the safe fix (drop the spot, measure again, use the suggested rate) is `EXPECTED`. When there is no fix to offer, Stop is `EXPECTED` |
| Delete, or stop and discard | Red `DESTRUCTIVE` plus a quiet Keep or Cancel, no filled button (`ui.confirmDestructive`, `Sheet.danger`) |
| Result dialogs | Done `EXPECTED`, Run again `ALTERNATIVE` (`ui.resultDialog`) |
| Overwrite | Cancel `EXPECTED`, Overwrite `ALTERNATIVE` (`ui.confirmOverwrite`) |
| Error | Close `EXPECTED`, Retry `ALTERNATIVE` (`ui.showError`) |

The wrappers `confirm`, `confirmFacts`, `confirmChain`, `pickMany`, `confirmOverwrite`, `confirmDestructive`, `showError`, `resultDialog` and `runningDialog` in `ui/Ui.kt`, and the level-match and blind-test dialogs in `CompareDialogs` (`ui/CompareScreens.kt`: `matchStart`, `matchResult`, `matchRefused`, `matchEnded`, `matchStop`, `blindStop`, `safety`, `problem`, `matchFirst`), already pick these roles. Use them when one fits.

### Adding a dialog

```kotlin
ui.roleDialog(
    "Keep this spot?",
    listOf(ui.dialogText("The measurement is complete.")),
    listOf(
        DialogButton("Discard", DialogRole.CANCEL) { drop() },
        DialogButton("Keep", DialogRole.EXPECTED) { keep() },
    ),
    details = raw,   // optional raw text, shown under "Details"
)
```

`DialogButton.check` throws at once when a dialog breaks a rule: more than 3 buttons, two `EXPECTED`, two `DESTRUCTIVE`, or `EXPECTED` next to `DESTRUCTIVE`.

### Plain words for errors

Never show `ExceptionClass: message` to the user. Turn the throwable into plain words with `PlainError.say(e)` (`ui/PlainError.kt`), show `say.plain`, and pass the raw text as `details`. It appears under a closed "Details" expander, selectable so it can be copied into a bug report:

```kotlin
val say = PlainError.say(e, step = "the speaker check")
ui.showError("Speaker check failed", say.plain, retry = { again() }, details = say.details)
```

An exception that carries numbers carries them as fields, and `PlainError` formats the fields; it never re-reads the message text, so rewording an engine message cannot change what the user sees. `CaptureGapException.facts` (`CaptureGapFacts`: samples lost, gaps, read errors, samples got and expected) and `VolumeNotAppliedException.speaker`, `.asked` and `.reported` are the two that do. Only `IllegalStateException` and `IOException`, which the code reuses for many causes, are told apart by their message (`byMessage`). For a message string that is not a throwable, use `PlainError.sayText(raw)`. Keep class names, ids and personal data out of the plain text. The raw text also goes to the event log.

### The tests that enforce it

- `DialogRolesGalleryTest` (`app/src/test/kotlin/app/roomeq/android/ui/`) opens every dialog (platform `AlertDialog`s built by `Ui.roleDialog`), light and dark, and checks the rules: at most one filled button, never next to a red one, the expected button rightmost, 1 to 3 buttons, no `ExceptionClass:` text in the body. It does not open bottom sheets.
- `DialogSitesTest` reads the app source and fails when a dialog call site has no gallery step: a literal title must be in a gallery `Expect("...")`, a computed title must be listed with the step that opens it, and no dialog may be built outside `Ui.roleDialog`. Add the new dialog to the gallery in the same change. It is a guard on the list, not proof the dialog is right: the gallery step is.
- Sheets: the Fit settings sheet's two states (changed, not changed) are asserted in `CurvesScreenTest`; the delete and apply sheets in the same file.

## Words the app uses

One word for one thing, on every screen, dialog, export and event line. A source test (`GlossaryTest` in `app/src/test/kotlin/app/roomeq/android/ui/`) fails on each retired variant in a string the user can read.

| Word | Means | Not |
| --- | --- | --- |
| **main spot** | The listening position: where you usually sit. Stored as `Spot 1 (main spot)`; sessions saved before the rename hold `Spot 1 (MLP)` and still open (`SpotNames`). | MLP, main seat, main listening position, listening spot, "1 (MLP)", "Main seat only (Spot 1)" |
| **spot** | One mic position with its sweeps. | position, seat |
| **curve** | A target, plus the fit to it, in the session tree. | |
| **fit** | The filter set fitted to a curve. | "correction" for the app's own filters |
| **refine pass** | A measurement with the fit on, used to adjust that fit. Always "refine pass", never "pass" alone. A level-match adjustment is a "round". | "pass 1", "Pass" |
| **preset** | A Music Assistant DSP preset, and nothing else. "Compare presets" works on presets; "Compare curves" overlays the predicted responses of curves and touches no preset. | |
| **Applied** | The curve is on the speaker. Shown as `Applied · <time>`, greyed, never "new". | "On speaker", "plays now" |
| **level match** | One spelling. The verb is "match levels", the progress is "Matching levels", the missing state is "Needs a level match". | "Level-match", "re-match" |
| **A/B**, **blind test** | One spelling each. | "ABX", "A-B" |
| **Stop** | Stopping a running spot, fit or run. "Cancel" only backs out of a dialog before anything started. | "Cancel" on a running thing |

**Reading an export:** the JSON file marks the main spot with the boolean `mlp` on `positions[]`; do not match on the spot name. `positions[].name` is `Spot N (main spot)` in files written by this version and `Spot N (MLP)` in older files, and the event and log lines changed with the words above (for example "N spot(s)" was "N position(s)", "fit stopped" was "fit canceled"). Scripts that read exports must key on `mlp` and not on text.

Kept as they are: the REW terms (Overall Max Boost, RMS, shelf, Q), "other EQ" for the speaker's filters that are not this app's, and "Uncorrected" for the Music Assistant preset of that name. "Strict", "Relaxed" and "Best" are never used.

## Licence

Apache License 2.0, see `LICENSE`. Third-party code and references: `THIRD_PARTY_NOTICES.md`.
