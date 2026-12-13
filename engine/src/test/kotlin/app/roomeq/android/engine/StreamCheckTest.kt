package app.roomeq.android.engine

import app.roomeq.android.engine.QueueFixtures.PID
import app.roomeq.android.engine.QueueFixtures.URL
import app.roomeq.android.engine.QueueFixtures.norm
import app.roomeq.android.engine.QueueFixtures.queue
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.EqBand
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.OurEq
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The stream check's rules, on queue results shaped like Music Assistant 2.10.14 sends them (see [StreamCheck] for the field names
 * and where each comes from): what stops a session, what is only recorded, and how the DSP plan MA reports is compared with the
 * saved DSP config.
 */
class StreamCheckTest {
    private fun eval(q: JsonObject?, expect: DspExpectation? = null) = StreamCheck.evaluate(q, URL, "Living Room", expect, PID)

    // ------------------------------------------------------------------ the good case and its one-line form

    @Test fun aSoundEffectWithNothingAppliedIsOkAndReadsAsTheUserWillCheckIt() {
        val r = eval(queue())
        assertEquals(StreamVerdict.OK, r.verdict); assertTrue(r.problems.isEmpty())
        assertEquals("OK: sound effect, normalization disabled, crossfade disabled, DSP enabled with 2 filters, 48\u00A0kHz", r.line())
        assertFalse(r.stop)
    }

    @Test fun oneFilterIsNotPlural() {
        val one = FakeMaServer.obj("""{"enabled":true,"filters":[{"enabled":true,"type":"safety_limiter","ceiling":-1.0}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""")
        assertEquals("OK: sound effect, normalization disabled, crossfade disabled, DSP enabled with 1 filter, 48\u00A0kHz", eval(queue(dsp = one)).line())
    }

    // ------------------------------------------------------------------ what Music Assistant made of the URL

    @Test fun aStreamThatIsNotASoundEffectStopsEvenWithNormalizationReportedOff() {
        for (type in listOf("track", "radio", "podcast_episode", "audiobook", "unknown")) {
            val r = eval(queue(mediaType = type, mode = "disabled"))
            assertEquals(StreamVerdict.STOP, r.verdict, type)
            assertTrue(r.problems.single().startsWith("Music Assistant treated the test sound as $type, not a sound effect"), r.problems.toString())
        }
        val msg = StreamCheck.stopMessage(eval(queue(mediaType = "track")), "Living Room")
        assertTrue(msg.startsWith("Music Assistant treated the test sound as track, not a sound effect."), msg)
        assertTrue(msg.endsWith("Nothing was measured."), msg)
    }

    @Test fun anUnreportedMediaTypeIsUnverifiedNotAStop() {
        val r = eval(queue(mediaType = null))
        assertEquals(StreamVerdict.UNVERIFIED, r.verdict)
        assertTrue(r.notes.any { it.contains("media_type is not set") }, r.notes.toString())
    }

    // ------------------------------------------------------------------ loudness normalization and gain

    @Test fun dynamicNormalizationStops() {
        val r = eval(queue(mode = "dynamic", apNorm = norm("dynamic", "null")))
        assertEquals(StreamVerdict.STOP, r.verdict)
        assertTrue(r.problems.any { it.contains("volume normalization is on") && it.contains("streamdetails.volume_normalization_mode = dynamic") }, r.problems.toString())
        assertTrue(r.problems.any { it.contains("audio_processing.queue_processing.normalization.mode = dynamic") }, r.problems.toString())
    }

    @Test fun everyNormalizationModeExceptDisabledUnknownAndSourceStops() {
        for (m in listOf("dynamic", "measurement_only", "fixed_gain", "fallback_fixed_gain", "fallback_dynamic")) {
            assertEquals(StreamVerdict.STOP, eval(queue(mode = m)).verdict, m)
        }
        assertEquals(StreamVerdict.OK, eval(queue(mode = "disabled")).verdict)
        assertEquals(StreamVerdict.UNVERIFIED, eval(queue(mode = "unknown")).verdict)
        val source = eval(queue(mode = "source"))
        assertEquals(StreamVerdict.UNVERIFIED, source.verdict)
        assertTrue(source.notes.any { it.contains("levels its own audio") })
    }

    @Test fun aNonZeroNormalizationGainStopsEvenWithModeDisabled() {
        val r = eval(queue(mode = "disabled", gain = "-2.5"))
        assertEquals(StreamVerdict.STOP, r.verdict)
        assertTrue(r.problems.any { it.contains("-2.50 dB") && it.contains("volume_normalization_gain_correct") }, r.problems.toString())
        val ap = eval(queue(mode = "disabled", apNorm = norm("fixed_gain", "-3.1")))
        assertEquals(StreamVerdict.STOP, ap.verdict)
        assertTrue(ap.problems.any { it.contains("-3.10 dB") && it.contains("applied_gain_db") }, ap.problems.toString())
        assertEquals(StreamVerdict.OK, eval(queue(mode = "disabled", gain = "0.0")).verdict)
        assertEquals(StreamVerdict.OK, eval(queue(mode = "disabled", gain = "0.001")).verdict)
    }

    @Test fun aPlaybackSpeedOrAnOverlayAlsoAltersTheTestSignal() {
        assertEquals(StreamVerdict.STOP, eval(queue(speed = 1.25)).verdict)
        assertEquals(StreamVerdict.STOP, eval(queue(overlay = true)).verdict)
    }

    // ------------------------------------------------------------------ crossfade and repeat are stop rules

    @Test fun aCrossfadeThatIsNotDisabledStops() {
        for (m in listOf("smart_crossfade", "standard_crossfade", "source")) {
            val r = eval(queue(crossfade = m))
            assertEquals(StreamVerdict.STOP, r.verdict, m)
            assertTrue(r.problems.single().contains("crossfade is on") && r.problems.single().contains("crossfade_mode = $m"), r.problems.toString())
        }
        assertEquals(StreamVerdict.OK, eval(queue(crossfade = "disabled")).verdict)
        val unknown = eval(queue(crossfade = "unknown"))
        assertEquals(StreamVerdict.UNVERIFIED, unknown.verdict, "not reported is not a stop, and not a pass")
        assertTrue(unknown.notes.any { it.contains("crossfade mode is reported as unknown") })
    }

    @Test fun repeatOneOrAllStopsTheCheckToo() {
        for (m in listOf("one", "all")) {
            val r = eval(queue(repeat = m))
            assertEquals(StreamVerdict.STOP, r.verdict)
            assertTrue(r.problems.single().contains("repeat is on") && r.problems.single().contains("repeat_mode = $m"), r.problems.toString())
        }
        assertEquals(StreamVerdict.OK, eval(queue(repeat = "off")).verdict)
    }

    // ------------------------------------------------------------------ audio_processing that has not attached

    @Test fun aChainThatNeverAttachedIsUnverifiedWithTheReasonAndNoStop() {
        val r = eval(queue(apPresent = false))
        assertEquals(StreamVerdict.UNVERIFIED, r.verdict)
        assertTrue(r.unverifiedBecause!!.contains("audio_processing did not attach"), r.unverifiedBecause)
        assertTrue(r.unverifiedBecause!!.contains("dropped its DSP plan"), "names the Sendspin swallow")
        assertTrue(r.line().startsWith("UNVERIFIED ("), r.line())
        assertFalse(StreamCheck.hasAudioProcessing(queue(apPresent = false)))
        assertTrue(StreamCheck.hasAudioProcessing(queue()))
    }

    @Test fun missingDetailsAreUnverifiedNotAStop() {
        assertEquals(StreamVerdict.UNVERIFIED, eval(null).verdict)
        assertEquals(StreamVerdict.UNVERIFIED, eval(queue(currentItem = false)).verdict)
        assertEquals(StreamVerdict.UNVERIFIED, eval(queue(streamdetails = false)).verdict)
        assertEquals(StreamVerdict.UNVERIFIED, eval(queue(mode = null, mediaType = null, apPresent = false)).verdict)
        assertEquals(StreamVerdict.UNVERIFIED, eval(queue(outputs = false)).verdict)
        assertTrue(eval(queue(streamdetails = false)).notes.any { it.contains("no streamdetails") })
        assertTrue(eval(queue(outputs = false)).notes.any { it.contains("no outputs") })
    }

    // ------------------------------------------------------------------ format, fade-in note, export shape

    @Test fun theOutputFormatIsRecordedAndAnotherSampleRateIsWarnedAbout() {
        val ok = eval(queue())
        val fmt = ok.toJson()["reported"]!!.jsonObject["output_format"]!!.jsonObject
        assertEquals("48000", fmt["sample_rate"]!!.jsonPrimitive.content)
        assertEquals("16", fmt["bit_depth"]!!.jsonPrimitive.content)
        assertEquals("1", fmt["channels"]!!.jsonPrimitive.content)
        assertEquals("flac", fmt["codec_type"]!!.jsonPrimitive.content)
        assertTrue(ok.warnings.isEmpty())

        // v0.3.1: the rate is compared with the rate the file was made at (no rate given: nothing compared, nothing hard-coded)
        assertTrue(eval(queue(outputRate = 44100)).warnings.isEmpty())
        val odd = StreamCheck.evaluate(queue(outputRate = 44100), URL, "Living Room", expectedRate = 48_000)
        assertEquals(StreamVerdict.OK, odd.verdict, "a warning here; the engine stops on it (SampleRateEngineTest)")
        assertEquals(listOf("Music Assistant resampled the test sound: the test sound was made at 48\u00A0kHz; Music Assistant read it as 48\u00A0kHz, processed it at 48\u00A0kHz, sent the speaker 44.1\u00A0kHz"), odd.warnings)
        assertTrue(odd.rate!!.resampled); assertEquals(44_100, odd.rate!!.suggested)
        assertEquals("true", odd.toJson()["sample_rate"]!!.jsonObject["resampled"]!!.jsonPrimitive.content)
        assertFalse(StreamCheck.evaluate(queue(outputRate = 44100, sourceRate = 44100, pcmRate = 44100), URL, "Living Room", expectedRate = 44_100).rate!!.resampled)
        assertTrue(odd.line().contains("44.1\u00A0kHz") && odd.line().contains("warning:"), odd.line())
        assertEquals(odd.warnings.single(), odd.toJson()["warnings"]!!.jsonArray.single().jsonPrimitive.content)
    }

    @Test fun fadeInIsReportedAsNotReadableWithTheSourceNotAsAbsent() {
        val r = eval(queue())
        val note = r.notes.single { it.startsWith("fade-in:") }
        assertTrue(note.contains("does not report it") && note.contains("serialize=omit") && note.contains("models streamdetails.py:220-225"), note)
        assertTrue(note.contains("fade_in=False") && note.contains("queue_loader.py:153") && note.contains("controller.py:957-966"), note)
        assertTrue(r.fields["fade_in"]!!.jsonPrimitive.content.contains("not reported"))
    }

    @Test fun theReportKeepsFormatDspAndTheRawCurrentItemWithoutLibraryMetadata() {
        val r = eval(queue(mediaItem = """{"item_id":"x","name":"big metadata","metadata":{"description":"long"}}"""))
        val j = r.toJson()
        assertEquals("ok", j["verdict"]!!.jsonPrimitive.content)
        assertEquals(r.line(), j["line"]!!.jsonPrimitive.content)
        val rep = j["reported"]!!.jsonObject
        assertEquals("sound_effect", rep["media_type"]!!.jsonPrimitive.content)
        assertEquals("48000", rep["audio_format"]!!.jsonObject["sample_rate"]!!.jsonPrimitive.content)
        assertEquals("pcm_s16le", rep["audio_format"]!!.jsonObject["codec_type"]!!.jsonPrimitive.content)
        assertEquals("disabled", rep["volume_normalization_mode"]!!.jsonPrimitive.content)
        assertEquals("off", rep["queue"]!!.jsonObject["repeat_mode"]!!.jsonPrimitive.content)
        assertEquals("enabled", rep["dsp"]!!.jsonObject["state"]!!.jsonPrimitive.content)
        assertEquals("2", rep["dsp"]!!.jsonObject["filters"]!!.jsonPrimitive.content)
        val raw = j["current_item_raw"]!!.jsonObject
        assertEquals("roomeq-sweep-48k-5s-ref-v2.wav", raw["name"]!!.jsonPrimitive.content)
        assertEquals("(left out of the export)", raw["media_item"]!!.jsonPrimitive.content)
        assertNotNull(raw["streamdetails"])
        assertFalse(j.toString().contains("big metadata"))
    }

    @Test fun aCurrentItemThatIsNotTheTestSoundIsNotedButTheRuleStillApplies() {
        val other = eval(queue(mode = "dynamic", itemName = "Some Song", itemId = "spotify--abc"))
        assertEquals(StreamVerdict.STOP, other.verdict, "normalization on the queue's audio is still a stop")
        assertTrue(other.notes.any { it.startsWith("current_item does not look like the test sound (name=Some Song, item_id=spotify--abc)") }, other.notes.toString())
        assertTrue(eval(queue()).notes.none { it.contains("does not look like the test sound") })
    }

    @Test fun theStopMessageNamesTheSettingsToChange() {
        val m = StreamCheck.stopMessage(eval(queue(mode = "dynamic", crossfade = "smart_crossfade", repeat = "all")), "Living Room")
        assertTrue(m.contains("Turn off volume normalization for Living Room in Music Assistant"), m)
        assertTrue(m.contains("Settings > Players > Living Room > Audio > Volume normalization"), m)
        assertTrue(m.contains("Turn off crossfade for Living Room in Music Assistant"), m)
        assertTrue(m.contains("Turn off repeat for Living Room in Music Assistant"), m)
        assertTrue(m.endsWith("Nothing was measured."), m)
    }

    @Test fun theQueueItemIsRecognisedByTheTestSoundsFileName() {
        assertEquals(true, StreamCheck.queueItemIs(queue(), "roomeq-sweep-48k-5s-ref-v2.wav"))
        assertEquals(false, StreamCheck.queueItemIs(queue(itemName = "Announcement", itemId = "tts://1"), "roomeq-sweep-48k-5s-ref-v2.wav"))
        assertEquals(true, StreamCheck.queueItemIs(queue(itemName = "x", itemId = "builtin://sound_effect/https%3A//h/roomeq-sweep-48k-5s-ref-v2.wav"), "roomeq-sweep-48k-5s-ref-v2.wav"))
        assertNull(StreamCheck.queueItemIs(queue(currentItem = false), "roomeq-sweep-48k-5s-ref-v2.wav"))
        assertNull(StreamCheck.queueItemIs(null, "x"))
    }

    // ------------------------------------------------------------------ the DSP plan MA reports against the saved DSP config

    private val exampleRoom = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
    private val ourEq = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")), preamp = 0.0)

    /** The chain with our filter ON, with our filter OFF, and our filter itself. */
    private class Chains(val on: JsonObject, val off: JsonObject, val ours: JsonObject)

    private fun chains(): Chains {
        val ed = DspEditor()
        val e = ed.withOurs("p", exampleRoom, ourEq); ed.commit(e)
        val off = ed.withoutOurs("p", e.updated).updated
        return Chains(e.updated, off, e.updated["filters"]!!.jsonArray[e.filterIndex!!].jsonObject)
    }

    private fun raw(c: Chains) = DspExpectation(c.off, c.ours, MeasureKind.RAW)
    private fun refine(c: Chains) = DspExpectation(c.on, c.ours, MeasureKind.REFINE)

    @Test fun aRawCaptureExpectsOursOffAndTheRestAsSaved() {
        val c = chains()
        val r = eval(queue(dsp = c.off), raw(c))
        assertEquals(StreamVerdict.OK, r.verdict, r.problems.toString())
        assertTrue(r.line().contains("DSP enabled with 2 filters"), r.line())
    }

    @Test fun aRawCaptureStopsIfMusicAssistantStillAppliesOurFilter() {
        val c = chains()
        val r = eval(queue(dsp = c.on), raw(c))
        assertEquals(StreamVerdict.STOP, r.verdict)
        assertTrue(r.problems.any { it.contains("still applying this app's fit") }, r.problems.toString())
    }

    @Test fun aRawCaptureStopsIfOurFilterIsOnInTheSavedConfig() {
        val c = chains()
        val r = eval(queue(dsp = c.on), DspExpectation(c.on, c.ours, MeasureKind.RAW))
        assertEquals(StreamVerdict.STOP, r.verdict)
        assertTrue(r.problems.any { it.contains("switched on in Living Room's DSP while a raw measurement runs") }, r.problems.toString())
    }

    @Test fun aRefineCaptureExpectsOursOn() {
        val c = chains()
        assertEquals(StreamVerdict.OK, eval(queue(dsp = c.on), refine(c)).verdict)
        val missing = eval(queue(dsp = c.off), refine(c))
        assertEquals(StreamVerdict.STOP, missing.verdict)
        assertTrue(missing.problems.any { it.contains("not applying this app's fit") }, missing.problems.toString())
        val off = eval(queue(dsp = c.off), DspExpectation(c.off, c.ours, MeasureKind.REFINE))
        assertEquals(StreamVerdict.STOP, off.verdict)
        assertTrue(off.problems.any { it.contains("not switched on in Living Room's DSP while a refine measurement runs") }, off.problems.toString())
    }

    @Test fun aDspPlanErrorThatMusicAssistantSwallowedStopsTheSession() {
        // MA plays without DSP: the plan it reports has no filters although the saved config has enabled ones
        val c = chains()
        val empty = """{"state":"enabled","input_gain":0.0,"filters":[],"output_gain":0.0,"preset_id":null}"""
        val r = eval(queue(dspJson = empty), raw(c))
        assertEquals(StreamVerdict.STOP, r.verdict)
        assertTrue(r.problems.any { it.contains("lacks the parametric_eq filter") }, r.problems.toString())
        assertTrue(r.problems.any { it.contains("lacks the safety_limiter filter") }, r.problems.toString())
        val msg = StreamCheck.stopMessage(r, "Living Room")
        assertTrue(msg.contains("Check Living Room's DSP in Music Assistant") && msg.contains("log for a DSP error"), msg)
    }

    @Test fun aDspStateThatDiffersFromTheSavedConfigStops() {
        val c = chains()
        val off = eval(queue(dspJson = """{"state":"disabled","input_gain":0.0,"filters":[],"output_gain":0.0,"preset_id":null}"""), raw(c))
        assertEquals(StreamVerdict.STOP, off.verdict)
        assertTrue(off.problems.single().contains("has DSP disabled on Living Room but the saved DSP config says enabled"), off.problems.toString())
        val grouped = eval(queue(dspJson = """{"state":"disabled_by_unsupported_group","input_gain":0.0,"filters":[],"output_gain":0.0,"preset_id":null}"""), raw(c))
        assertTrue(grouped.problems.single().contains("because it is grouped"), grouped.problems.toString())
        // and the other way: saved config says DSP off, MA reports it on
        val savedOff = FakeMaServer.obj(FakeMaServer.EMPTY_DSP)
        val on = eval(queue(dspJson = """{"state":"enabled","input_gain":0.0,"filters":[],"output_gain":0.0,"preset_id":null}"""), DspExpectation(savedOff, null, MeasureKind.RAW))
        assertEquals(StreamVerdict.STOP, on.verdict)
        // saved off and reported off: fine
        val both = eval(queue(dsp = savedOff), DspExpectation(savedOff, null, MeasureKind.RAW))
        assertEquals(StreamVerdict.OK, both.verdict)
        assertTrue(both.line().contains("DSP disabled with 0 filters"), both.line())
    }

    @Test fun theGainsOfThePlanAreComparedAsNumbers() {
        val c = chains()
        val withGain = """{"state":"enabled","input_gain":-2.0,"filters":[${c.off["filters"]!!.jsonArray.filter { it.jsonObject["enabled"]!!.jsonPrimitive.content == "true" }.joinToString(",")}],"output_gain":0.0,"preset_id":null}"""
        val r = eval(queue(dspJson = withGain), raw(c))
        assertEquals(StreamVerdict.STOP, r.verdict)
        assertTrue(r.problems.any { it.contains("input gain of -2.0 dB") }, r.problems.toString())
    }

    @Test fun theSamePlanInAnotherNumberTextFormIsStillTheSavedPlan() {
        val c = chains()
        val plan = QueueFixtures.dspDetails(c.off)
        val reformatted = plan.replace("30.0", "30").replace("0.7", "0.69999999999999996").replace("-3.0", "-3.0E0").replace("-1.0", "-1")
        assertTrue(reformatted != plan)
        assertEquals(StreamVerdict.OK, eval(queue(dspJson = reformatted), raw(c)).verdict)
    }

    @Test fun aRealDifferenceOfAHundredthOfADbInThePlanStops() {
        val c = chains()
        val plan = QueueFixtures.dspDetails(c.off)
        val changed = plan.replace("\"gain\":-2.0", "\"gain\":-2.01")
        assertTrue(changed != plan)
        val r = eval(queue(dspJson = changed), raw(c))
        assertEquals(StreamVerdict.STOP, r.verdict)
        assertTrue(r.problems.any { it.contains("lacks the parametric_eq filter") }, r.problems.toString())
    }

    @Test fun anExtraFilterInThePlanStops() {
        val c = chains()
        val extra = QueueFixtures.dspDetails(c.off).replace("\"filters\":[", "\"filters\":[{\"enabled\":true,\"type\":\"gain\",\"gain\":-6.0},")
        val r = eval(queue(dspJson = extra), raw(c))
        assertEquals(StreamVerdict.STOP, r.verdict)
        assertTrue(r.problems.isNotEmpty())
    }

    @Test fun aFilterMusicAssistantLeavesOutBecauseItIsNeutralIsNotAMismatch() {
        // enabled but neutral filters produce no ffmpeg parameters, so the plan does not list them (server helpers/dsp.py, audio.py:1141-1166)
        val withNeutral = FakeMaServer.obj(
            """{"enabled":true,"filters":[{"enabled":true,"type":"gain","gain":0.0},{"enabled":true,"type":"parametric_eq","preamp":0.0,"per_channel_preamp":{},"bands":[]},{"enabled":true,"type":"tone_control","bass_level":0.0,"mid_level":0.0,"treble_level":0.0},{"enabled":true,"type":"safety_limiter","ceiling":-1.0}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""",
        )
        val r = eval(queue(dsp = withNeutral), DspExpectation(withNeutral, null, MeasureKind.RAW))
        assertEquals(StreamVerdict.OK, r.verdict, r.problems.toString())
        assertTrue(r.line().contains("DSP enabled with 1 filter,"), r.line())
        // but a limiter (never neutral) missing from the plan is a mismatch
        val noLimiter = eval(queue(dspJson = """{"state":"enabled","input_gain":0.0,"filters":[],"output_gain":0.0,"preset_id":null}"""), DspExpectation(withNeutral, null, MeasureKind.RAW))
        assertEquals(StreamVerdict.STOP, noLimiter.verdict)
    }

    @Test fun aPlanThatCarriesOrOmitsKeysTheConfigDoesNotIsStillTheSavedPlan() {
        // two serialisations of the same models: a key only one side has is not a difference (values both have must still match)
        val c = chains()
        val plan = QueueFixtures.dspDetails(c.off)
        val trimmed = plan.replace(",\"per_channel_preamp\":{}", "").replace("\"channel\":\"ALL\",", "")
        val extra = plan.replace("\"type\":\"safety_limiter\"", "\"type\":\"safety_limiter\",\"future_key\":42")
        assertTrue(trimmed != plan && extra != plan)
        assertEquals(StreamVerdict.OK, eval(queue(dspJson = trimmed), raw(c)).verdict, eval(queue(dspJson = trimmed), raw(c)).problems.toString())
        assertEquals(StreamVerdict.OK, eval(queue(dspJson = extra), raw(c)).verdict, eval(queue(dspJson = extra), raw(c)).problems.toString())
        // but a value both carry must match
        val wrong = plan.replace("\"ceiling\":-1.0", "\"ceiling\":-3.0")
        assertTrue(wrong != plan)
        assertEquals(StreamVerdict.STOP, eval(queue(dspJson = wrong), raw(c)).verdict)
    }

    @Test fun aFilterOfATypeThisAppDoesNotKnowMayBeLeftOutOfThePlan() {
        val future = FakeMaServer.obj(
            """{"enabled":true,"filters":[{"enabled":true,"type":"some_future_filter","x":1.0},{"enabled":true,"type":"safety_limiter","ceiling":-1.0}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""",
        )
        val leftOut = """{"state":"enabled","input_gain":0.0,"filters":[{"enabled":true,"type":"safety_limiter","ceiling":-1.0}],"output_gain":0.0,"preset_id":null}"""
        assertEquals(StreamVerdict.OK, eval(queue(dspJson = leftOut), DspExpectation(future, null, MeasureKind.RAW)).verdict)
    }

    @Test fun withoutAnExpectationThePlanIsRecordedNotCompared() {
        val c = chains()
        val r = eval(queue(dsp = c.on), null)
        assertEquals(StreamVerdict.OK, r.verdict)
        assertEquals("3", r.toJson()["reported"]!!.jsonObject["dsp"]!!.jsonObject["filters"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------------ v0.2.2: which filters Music Assistant would certainly keep

    private fun cfg(enabled: Boolean, vararg filters: String) =
        FakeMaServer.obj("""{"enabled":$enabled,"filters":[${filters.joinToString(",")}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""")

    private fun kept(c: JsonObject) = StreamCheck.expectedKeptFilters(DspExpectation(c, null, MeasureKind.RAW))

    private val limiter = """{"enabled":true,"type":"safety_limiter","ceiling":-1.0}"""
    private val hpf = """{"enabled":true,"type":"high_low_pass","highpass_enabled":true,"highpass_freq":30.0}"""
    private fun peq(on: Boolean, gain: Double) =
        """{"enabled":true,"preamp":0.0,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":63.0,"q":4.0,"gain":$gain,"type":"peak","enabled":$on,"channel":"ALL"}]}"""

    @Test fun withTheSavedDspOffNothingIsKept() {
        assertEquals(0, kept(cfg(false, limiter, hpf, peq(true, -3.0))))
    }

    @Test fun onlyEnabledFiltersThatAlwaysGiveFfmpegParametersCount() {
        assertEquals(2, kept(cfg(true, limiter, hpf)))
        assertEquals(1, kept(cfg(true, peq(true, -3.0))), "a parametric eq with an enabled band")
        assertEquals(0, kept(cfg(true, peq(false, -3.0))), "all its bands are off: MA leaves it out of the plan")
        assertEquals(0, kept(cfg(true, """{"enabled":true,"type":"gain","gain":0.0}""")), "a neutral gain")
        assertEquals(1, kept(cfg(true, """{"enabled":true,"type":"gain","gain":-3.0}""")))
        assertEquals(0, kept(cfg(true, """{"enabled":false,"type":"safety_limiter","ceiling":-1.0}""")), "a filter that is switched off")
        assertEquals(0, kept(cfg(true, """{"enabled":true,"type":"some_future_filter","x":1.0}""")), "a type this app does not know may be neutral")
        assertEquals(0, kept(cfg(true)), "an empty chain")
    }

    @Test fun theDspPlanCountsAsReportedOnlyWhenTheOutputCarriesIt() {
        assertTrue(StreamCheck.dspPlanReported(queue(), PID))
        assertFalse(StreamCheck.dspPlanReported(queue(apPresent = false), PID), "audio_processing never attached")
        assertFalse(StreamCheck.dspPlanReported(queue(outputs = false), PID), "no outputs")
        assertFalse(StreamCheck.dspPlanReported(queue(streamdetails = false), PID))
        assertFalse(StreamCheck.dspPlanReported(queue(currentItem = false), PID))
        assertFalse(StreamCheck.dspPlanReported(null, PID), "a queue MA does not know")
    }

    @Test fun theQuestionNamesTheSpeakerWhatWouldBeMissingAndWhyItCouldNotBeSeen() {
        val raw = StreamCheck.unconfirmedMessage("Living Room", 2, MeasureKind.RAW, null)
        assertEquals(
            "Music Assistant didn't report how it processed the test sound, so I can't confirm Living Room's fit was applied. " +
                "When Music Assistant cannot build a speaker's DSP plan it plays without any DSP and says nothing (its log may show a DSP error), " +
                "and a raw measurement would then be of Living Room without its own filters (2 enabled filters would be missing). Nothing was measured.",
            raw,
        )
        val refine = StreamCheck.unconfirmedMessage("Living Room", 1, MeasureKind.REFINE, "could not read the queue: MaCommandException: queue broke")
        assertTrue(refine.startsWith("Music Assistant didn't report how it processed the test sound, so I can't confirm Living Room's fit was applied (could not read the queue: MaCommandException: queue broke). "), refine)
        assertTrue(refine.contains("a refine measurement would then be of Living Room without this app's fit (1 enabled filter would be missing)"), refine)
    }
}
