# Third-party notices

Room EQ is licensed under the Apache License 2.0 (see `LICENSE`). It contains or is built on the following third-party work.

## 1. Resonalyze (MIT)

Source: https://github.com/DIMOSUS/Resonalyze (commit 4de20ec: `dsp/PeriodicNoiseSynthesis.cs` and `source/Measurements/NoiseSignal.cs`; the moving-microphone recipe follows its noise measurement).

Ported to Kotlin and used in:

- `core/src/main/kotlin/app/roomeq/android/core/analysis/Stimulus.kt`: the periodic pink noise (a spectrally exact 1/sqrt(f) period, seed phases and clip-and-restore passes that lower the crest factor).
- `core/src/main/kotlin/app/roomeq/android/core/analysis/MovingMicAccumulator.kt`: the moving-microphone average (drop the first frames, cumulative power mean, calibration applied).

Differences: the seed phases use `java.util.Random(42)` (Resonalyze uses .NET `Random(42)`), so the waveform differs but the method is the same.

The licence text of Resonalyze, as published in its repository (`License.md`):

```
Copyright (c) 2023 dimosus

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## 2. Music Assistant (Apache-2.0)

Source: https://github.com/music-assistant/server, licensed under the Apache License 2.0 (repository `LICENSE`).

- `core/src/main/kotlin/app/roomeq/android/core/analysis/CombinePositions.kt` adapts the rules of `music_assistant/helpers/room_correction/combine.py` from the draft pull request https://github.com/music-assistant/server/pull/8358 (head commit `b4f1f6983ef553bea9e5b57438ed30a0f7261d79`): shape normalisation, outlier spots, level alignment, the SNR gate, trimming, the weighted power mean and the main-spot weight of 2.0. The file carries no separate copyright header; the repository's Apache-2.0 licence applies. The Kotlin code is a re-implementation with the differences listed in its header comment.
- `core/src/main/kotlin/app/roomeq/android/core/fit/Biquad.kt` and `HighPassModel.kt` compute biquad coefficients so that they match those of Music Assistant 2.10.x (`music_assistant/helpers/dsp.py`, tag 2.10.8, commit 59468f8, which implements the RBJ Audio-EQ-Cookbook). The formulas are the published cookbook formulas; the code is original and written to give the same numbers.
- `ma-client` implements the client side of Music Assistant's websocket API (commands such as `config/players/dsp/get` and `config/players/dsp/save`); the message shapes follow the server and `music_assistant_models` (Apache-2.0). `FakeMaServer` in the test fixtures mimics the server for the tests.

Music Assistant is a trademark of its project; this app is not affiliated with it.

## 3. Material Icons (Apache-2.0)

Source: https://github.com/google/material-design-icons (the icons' SVG path data). Copied into `app/src/main/res/drawable/ic_kit_*.xml` (20 icons: back, more, gear, chevron, down, check, warning, mic, speaker, bars, tune, undo, plus, minus, hearing, play, info, link, file, bug), used by the component kit in `app/src/main/kotlin/app/roomeq/android/ui/kit/`. Licensed under the Apache License 2.0, the same licence as this repository (see `LICENSE`). Unchanged except that each path is wrapped in an Android vector drawable.

## 4. Libraries used (not copied into this repository)

| Library | Licence |
| --- | --- |
| OkHttp, MockWebServer, okhttp-tls 4.12 | Apache-2.0 |
| kotlinx.serialization 1.9 | Apache-2.0 |
| Kotlin standard library and coroutines | Apache-2.0 |
| AndroidX (via the Android Gradle plugin) | Apache-2.0 |
| JUnit 5 (tests) | EPL-2.0 |
| JUnit 4 (tests) | EPL-1.0 |
| Robolectric (tests) | MIT |
| Gradle wrapper (`gradle/wrapper/gradle-wrapper.jar`) | Apache-2.0 |

## 5. Published methods used (no code copied)

- Room EQ Wizard (REW) documentation: https://www.roomeqwizard.com/help/ (acoustic timing reference, automatic EQ rules, calibration-file format, target curve formats).
- Farina, "Simultaneous measurement of impulse response and distortion with a swept-sine technique", AES 108th Convention, 2000 (exponential sweep and its inverse filter).
- R. Bristow-Johnson, "Cookbook formulae for audio EQ biquad filter coefficients".
- Target curves: the "Harman" curve is the app's own fit of two shelving filters to the median of six freely published approximations, which were used as references only (no data of theirs is copied; they are named in the comment above `harman2013` in `TargetCurves.kt`). "B&K" is the app's own digitisation of Fig. 5 of Brüel & Kjær Application Note 17-197 (1974). "Olive/Toole slope" follows Olive, Acoustics Today 18(1), 2022. Each curve's source is shown in the app next to its name.
