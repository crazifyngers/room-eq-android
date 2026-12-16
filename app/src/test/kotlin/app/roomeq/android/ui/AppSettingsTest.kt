package app.roomeq.android.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.HeapEvidence
import app.roomeq.android.HomeActivity
import app.roomeq.android.MainActivity
import app.roomeq.android.MeterCalActivity
import app.roomeq.android.SettingsActivity
import app.roomeq.android.core.analysis.SplCalibration
import app.roomeq.android.ui.kit.AppScreen
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.Snackbar
import app.roomeq.android.ui.kit.ValueRow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * Settings and the screens under it (redesign 2026-12, mockup screen 3): Settings with its Music Assistant, microphone, test-sound and
 * Diagnostics sheets, the mic check and live meter, and Calibrate dB SPL. Light and dark screenshots 30-59 go to
 * build/screenshots-redesign/app/<light|dark>/; the behaviour tests check what each row opens and what each button does. Neutral fixtures
 * (Speaker A, "USB Measurement Mic"); nothing reaches Music Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class AppSettingsTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private val ctx get() = RuntimeEnvironment.getApplication()
    /** A failed test-sound check as the check itself reports it (the step, then the Java exception and its cause). */
    private val RAW_CHECK_FAILURE = "Check failed while TLS handshake to 192.0.2.10:8443: javax.net.ssl.SSLHandshakeException: Handshake failed (caused by java.io.EOFException: (no message))"
    private val controllers = ArrayList<ActivityController<*>>()
    private val oldZone: TimeZone = TimeZone.getDefault()
    private val zone: TimeZone = TimeZone.getTimeZone("America/New_York")
    private val nb = "\u00A0"
    private val dot = " \u00B7 "
    private fun at(h: Int, m: Int, day: Int = 5): Long = Calendar.getInstance(zone).apply { clear(); set(2026, Calendar.DECEMBER, day, h, m, 0) }.timeInMillis

    private val keyUsb = "USB Measurement Mic|USB_DEVICE"
    private val labelUsb = "USB Measurement Mic (USB)"
    private val keyPhone = "Phone microphone|BUILTIN_MIC"
    private val labelPhone = "Phone microphone"
    private val speakerId = "up_speaker_a"
    private val speakerName = "Speaker A"
    private val micId: String get() = MeterCalActivity.micIdOfKey(Fake.cal, keyUsb)!!

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun <T : Activity> build(cls: Class<T>, i: Intent): T {
        val c = Robolectric.buildActivity(cls, i); controllers += c
        return c.setup().get().also { settle() }
    }

    private fun preview(cls: Class<*>) = Intent(ctx, cls).putExtra(HomeActivity.EXTRA_PREVIEW, true)

    @After fun cleanUp() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()
        TimeZone.setDefault(oldZone)
        runCatching { AppState.crashes(ctx).dismiss(); HeapEvidence.clear(ctx) }
        runCatching { ctx.getSharedPreferences("cal", Context.MODE_PRIVATE).edit().clear().commit() }
        runCatching { AppState.splCalibrations.clear(micId); AppState.splCalibrations.clear("7001234") }
        runCatching { AppState.lastPlayer = null; AppState.useHostedFallback = false; AppState.stimulusBase = ""; AppState.maUrl = "" }
        runCatching { unreadableToken(false) }
    }

    /** A token is "stored" that cannot be decrypted (the store only looks for its ciphertext), as HeapDumpSaveUiTest does. */
    private fun unreadableToken(on: Boolean) {
        val f = app.roomeq.android.SecureStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val prefs = f.get(AppState.secure) as android.content.SharedPreferences
        prefs.edit().apply { if (on) putString("iv", "bm90LWFuLWl2").putString("ct", "bm90LWEtdG9rZW4=") else clear() }.commit()
    }

    // ------------------------------------------------------------------------------------------------ fixtures and helpers

    private fun storeMicFile() {
        ctx.getSharedPreferences("cal", Context.MODE_PRIVATE).edit().putString("text.$keyUsb", Fake.CAL_TEXT).putString("name.$keyUsb", "calibration.txt").commit()
    }

    private fun storeSplCal() { AppState.splCalibrations.put(SplCalibration.of(micId, 74.0, -38.5, at(9, 12))) }

    private fun settings(): SettingsActivity {
        TimeZone.setDefault(zone)
        return build(SettingsActivity::class.java, preview(SettingsActivity::class.java)).also { it.nowMs = { at(9, 41) } }
    }

    /** Settings with a calibrated USB mic and the phone's own mic. */
    private fun settingsWithMics(): SettingsActivity {
        AppState.init(ctx); storeMicFile(); storeSplCal()
        return settings().also { it.previewMics(listOf(labelUsb to keyUsb, labelPhone to keyPhone)) }
    }

    private fun mic(): MainActivity = build(MainActivity::class.java, preview(MainActivity::class.java))

    private fun meterCal(cal: SplCalibration? = null): MeterCalActivity {
        val i = preview(MeterCalActivity::class.java).putExtra(MeterCalActivity.EXTRA_PLAYER, speakerId).putExtra(MeterCalActivity.EXTRA_NAME, speakerName)
        return build(MeterCalActivity::class.java, i).also { it.previewState(labelUsb, "7001234", -25.014, cal, "35$nb%") }
    }

    private fun lay(a: Activity, v: View) = AppShots.lay(a, v)
    private fun tap(a: Activity, s: AppScreen, tag: String) { lay(a, s.root); ShotKit.tagged(s.root, tag).performClick(); settle() }
    private fun has(root: View, tag: String) = ShotKit.find(root) { it.tag == tag } != null
    private fun text(v: View) = AppShots.text(v)
    private fun valueOf(root: View, tag: String): String = (ShotKit.tagged(root, tag) as ValueRow).valueView.text.toString()

    private fun rawTexts(v: View, out: MutableList<String> = ArrayList()): List<String> {
        if (v is TextView && v.text.isNotEmpty()) out += v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) rawTexts(v.getChildAt(i), out)
        return out
    }

    private val unitGap = Regex("\\d (Hz|kHz|dB|dBFS|ms|%|MB)(?![A-Za-z])")
    private val gaps = ArrayList<String>()

    /** The screen as the phone shows it, with any sheet over it; its text is checked for a number and its unit on two lines. */
    private fun shot(a: Activity, s: AppScreen, name: String, tag: String) {
        rawTexts(s.root).forEach { if (unitGap.containsMatchIn(it)) gaps += "$name: $it" }
        AppShots.screen(a, s, name, tag)
    }

    /** The screen scrolled to its end (what is below the fold). */
    private fun shotEnd(a: Activity, s: AppScreen, name: String, tag: String) {
        lay(a, s.root); s.scroll.scrollTo(0, 100_000)
        shot(a, s, name, tag)
        s.scroll.scrollTo(0, 0)
    }

    /** The sheet scrolled to its end. */
    private fun shotSheetEnd(a: Activity, s: AppScreen, sh: BottomSheetView, name: String, tag: String) {
        lay(a, s.root); sh.scroll.scrollTo(0, 100_000)
        shot(a, s, name, tag)
        sh.scroll.scrollTo(0, 0)
    }

    /** A dialog over the dimmed screen, as the phone shows it. */
    private fun dialogShot(a: Activity, s: AppScreen, d: AlertDialog?, name: String, tag: String) = AppShots.dialog(a, s, d, name, tag)

    private fun latestDialog(): AlertDialog = ShadowDialog.getLatestDialog() as AlertDialog

    // ------------------------------------------------------------------------------------------------ screenshots

    private fun shots(tag: String) {
        TimeZone.setDefault(zone)
        AppState.init(ctx)

        // Settings, connected: a calibrated USB mic, the phone's mic, test sounds checked
        val st = settingsWithMics()
        st.previewMa(true, "2.7.0")
        st.previewSounds("Ready: the phone made the test sounds, started its https server on the private network, made a real TLS handshake to itself and fetched the first 1024 bytes of the pink noise file (206 Partial Content, bytes identical).", at(9, 12))
        shot(st, st.screenView, "30-settings", tag)
        shotEnd(st, st.screenView, "31-settings-end", tag)
        // the Music Assistant sheet with a token stored (Forget token shows)
        st.maSheet(); shot(st, st.screenView, "32-settings-music-assistant", tag); st.lastSheet!!.dismiss()
        // the USB mic: its file and its dB SPL calibration; the phone's mic: neither
        st.micSheet(st.micNamed(labelUsb)); shot(st, st.screenView, "34-settings-mic", tag); st.lastSheet!!.dismiss()
        st.micSheet(st.micNamed(labelPhone)); shot(st, st.screenView, "35-settings-mic-no-file", tag); st.lastSheet!!.dismiss()
        // a file that is not a calibration file: the dialog, over the mic's sheet
        st.micSheet(st.micNamed(labelUsb)); st.previewCalImportError(); dialogShot(st, st.screenView, latestDialog(), "36-settings-cal-import-error", tag); st.lastSheet!!.dismiss()
        // test sounds: served by the phone, checked
        st.soundsSheet(); shot(st, st.screenView, "37-settings-test-sounds", tag); st.lastSheet!!.dismiss()
        // the hosted folder chosen, and a failed check
        AppState.useHostedFallback = true; AppState.stimulusBase = "https://hosted.example/room-eq/"
        st.previewSounds(RAW_CHECK_FAILURE, at(9, 14), ok = false)
        st.soundsSheet(); shot(st, st.screenView, "38-settings-test-sounds-hosted-failed", tag); st.lastSheet!!.dismiss()
        AppState.useHostedFallback = false; AppState.stimulusBase = ""

        // Diagnostics: a crash report and a heap dump
        AppState.crashes(ctx).write("main", IllegalStateException("a crash made for the screenshot"))
        HeapEvidence.dumpFile(ctx).writeBytes(ByteArray(3 * 1_048_576) { 0x41 })
        AppState.connLog.add("Connected to Music Assistant 2.7.0")
        AppState.connLog.add("Test sounds check: ready")
        st.render()
        shot(st, st.screenView, "39-settings-crashed", tag)
        val diag = st.diagnosticsSheet()
        shot(st, st.screenView, "40-settings-diagnostics", tag)
        shotSheetEnd(st, st.screenView, diag, "41-settings-diagnostics-end", tag)
        dialogShot(st, st.screenView, askSave(st), "42-settings-heap-dump-dialog", tag)
        diag.dismiss()
        dialogShot(st, st.screenView, st.askForgetToken(), "43-settings-forget-token-dialog", tag)
        // nothing to report
        AppState.crashes(ctx).dismiss(); HeapEvidence.clear(ctx)
        st.diagnosticsSheet(); shot(st, st.screenView, "44-settings-diagnostics-clean", tag); st.lastSheet!!.dismiss()

        // Settings, not set up: no token, no calibration file, no check yet
        val fresh = settings()
        fresh.previewMa(false, null, tokenStored = false)
        fresh.previewMics(listOf(labelPhone to keyPhone))
        shot(fresh, fresh.screenView, "45-settings-not-set-up", tag)
        fresh.maSheet(); shot(fresh, fresh.screenView, "46-settings-music-assistant-not-set-up", tag); fresh.lastSheet!!.dismiss()

        // the mic check: idle, the input list, capturing, clipping, details, permission refused
        val m = mic()
        m.previewCal(Fake.CAL_TEXT, "calibration.txt")
        shot(m, m.screenView, "50-mic-check-idle", tag)
        m.inputSheet(); shot(m, m.screenView, "51-mic-check-input", tag); BottomSheetView.handleBack(m.screenView.root)
        val centers = DoubleArray(31) { Math.pow(10.0, (it + 13) / 10.0) }
        val levels = DoubleArray(31) { i -> -62.0 + 8 * Math.sin(i * 0.7) - i * 0.6 }
        m.showMeter(-38.2, -21.5, 0L, -39.1 to -37.6, levels, centers)
        m.previewCapturing("Dayton UMM-6 (USB)")
        shot(m, m.screenView, "52-mic-check-capturing", tag)
        tap(m, m.screenView, "row-input-details")
        shotEnd(m, m.screenView, "53-mic-check-capturing-end", tag)
        m.showMeter(-12.0, -0.1, 4L, -13.0 to -11.0, levels, centers)
        shot(m, m.screenView, "54-mic-check-clipping", tag)
        val denied = mic()
        denied.previewPermissionDenied()
        shot(denied, denied.screenView, "55-mic-check-permission-denied", tag)

        // Calibrate dB SPL: not ready (box not ticked), ready, calibrated, permission refused
        val c0 = meterCal()
        shot(c0, c0.screenView, "56-spl-calibration", tag)
        c0.previewConfirm(true)
        shotEnd(c0, c0.screenView, "57-spl-calibration-ready", tag)
        val c1 = meterCal(SplCalibration.of("7001234", 74.0, -38.5, at(9, 12)))
        c1.previewConfirm(true)
        shot(c1, c1.screenView, "58-spl-calibrated", tag)
        val c2 = meterCal()
        c2.previewPermissionDenied()
        shot(c2, c2.screenView, "59-spl-permission-denied", tag)

        assertTrue("a number and its unit are split by a plain space:\n" + gaps.joinToString("\n"), gaps.isEmpty())
    }

    private fun askSave(a: SettingsActivity): AlertDialog? {
        SettingsActivity::class.java.getDeclaredMethod("askSaveDump").apply { isAccessible = true }.invoke(a); settle()
        return a.heapDialog
    }

    // ------------------------------------------------------------------------------------------------ Settings: what each row says and opens

    @Test fun `Settings has a back arrow that says where it goes and finishes the screen`() {
        val s = settings()
        assertEquals("Back to the speakers", ShotKit.tagged(s.screenView.root, "header-back").contentDescription.toString())
        assertEquals("Settings", (ShotKit.tagged(s.screenView.root, "header-title") as TextView).text.toString())
        tap(s, s.screenView, "header-back")
        assertTrue(s.isFinishing)
    }

    @Test fun `Back closes the open sheet first and leaves the screen open`() {
        val s = settings()
        s.maSheet(); settle()
        assertTrue(s.lastSheet!!.isShowing)
        @Suppress("DEPRECATION") s.onBackPressed()
        assertFalse(s.lastSheet!!.isShowing)
        assertFalse(s.isFinishing)
    }

    @Test fun `every row says its value and the groups are in the mockup's order`() {
        val s = settingsWithMics()
        s.previewMa(true, "2.7.0")
        s.previewSounds("Ready", at(9, 12))
        val root = s.screenView.root
        assertEquals("Connected" + dot + "version 2.7.0" + dot + "token stored", valueOf(root, "row-ma"))
        assertEquals("Calibration calibration.txt" + dot + Fmt.hzRange(Fake.cal.minHz, Fake.cal.maxHz) + dot + "dB${nb}SPL calibrated", valueOf(root, "mic-0"))
        assertEquals("No calibration file", valueOf(root, "mic-1"))
        assertEquals("Level, RTA and input details", valueOf(root, "row-mic-check"))
        assertEquals("Served by this phone over HTTPS", valueOf(root, "row-sounds-source"))
        assertEquals("Last check 9:12${nb}AM" + dot + "passed", valueOf(root, "row-sounds-check"))
        assertEquals(DefaultsEntry.FIT_DEFAULTS_LINE, valueOf(root, "row-fit-defaults"))
        assertEquals(DefaultsEntry.DISTORTION_LIMITS_LINE, valueOf(root, "row-distortion-limits"))
        assertEquals("Connection log, crash report, heap dump", valueOf(root, "row-diagnostics"))
        val t = text(root)
        val order = listOf("CONNECTION", "MICROPHONES", "TEST SOUNDS", "NEW CURVES START WITH", "HELP").map { t.indexOf(it) }
        assertTrue(order.toString(), order.all { it >= 0 } && order == order.sorted())
        // the mic with a file is a teal tile, the one without a neutral one
        assertTrue(has((ShotKit.tagged(root, "mic-0") as ViewGroup), "lead-ok"))
        assertTrue(has((ShotKit.tagged(root, "mic-1") as ViewGroup), "lead-neutral"))
    }

    @Test fun `not set up, not connected and a failed check read plainly`() {
        val s = settings()
        s.previewMa(false, null, tokenStored = false)
        assertEquals("Not set up", valueOf(s.screenView.root, "row-ma"))
        s.previewMa(false, null, tokenStored = true)
        assertEquals("Not connected" + dot + "token stored", valueOf(s.screenView.root, "row-ma"))
        assertEquals("Not checked yet", valueOf(s.screenView.root, "row-sounds-check"))
        s.previewSounds("The check failed", at(18, 5), ok = false)
        assertEquals("Last check 6:05${nb}PM" + dot + "failed", valueOf(s.screenView.root, "row-sounds-check"))
        assertEquals("No microphone found", (ShotKit.tagged(s.screenView.root, "no-mic") as ValueRow).labelView.text.toString())
    }

    @Test fun `the rows open their sheets and the mic check`() {
        val s = settingsWithMics()
        val root = s.screenView.root
        tap(s, s.screenView, "row-ma")
        assertTrue(s.lastSheet!!.isShowing); assertTrue(text(s.lastSheet!!).contains("Save and connect")); s.lastSheet!!.dismiss()
        tap(s, s.screenView, "mic-0")
        assertTrue(text(s.lastSheet!!).contains(labelUsb)); assertTrue(text(s.lastSheet!!).contains("dB SPL calibration")); s.lastSheet!!.dismiss()
        tap(s, s.screenView, "row-sounds-source")
        // section 7: the hosted https folder fallback and Check test sounds are one tap from Settings
        assertTrue(text(s.lastSheet!!).contains("Hosted https folder fallback")); assertTrue(has(s.lastSheet!!, "sounds-check")); s.lastSheet!!.dismiss()
        tap(s, s.screenView, "row-diagnostics")
        assertTrue(text(s.lastSheet!!).contains("CONNECTION EVENTS")); s.lastSheet!!.dismiss()   // a section label is upper case
        tap(s, s.screenView, "row-mic-check")
        assertEquals(MainActivity::class.java.name, shadowOf(s).nextStartedActivity.component!!.className)
        assertTrue(has(root, "row-ma"))
    }

    @Test fun `the new-curve defaults rows open their sheets`() {
        val s = settings()
        val content = s.findViewById<FrameLayout>(android.R.id.content)
        tap(s, s.screenView, "row-fit-defaults")
        assertNotNull("the fit defaults sheet", ShotKit.find(content) { it.tag == "sheet-fit-settings" })
        assertNotNull("saved with its own button", ShotKit.find(content) { it.tag == "defaults-save" })
        (ShotKit.tagged(content, "sheet-fit-settings") as BottomSheetView).dismiss(); settle()
        tap(s, s.screenView, "row-distortion-limits")
        assertNotNull("the distortion limits sheet", ShotKit.find(content) { it.tag == "sheet-distortion-defaults" })
        (ShotKit.tagged(content, "sheet-distortion-defaults") as BottomSheetView).dismiss(); settle()
    }

    @Test fun `the new-curve defaults rows show the saved values, and a save redraws them`() {
        val s = settings()
        val content = s.findViewById<FrameLayout>(android.R.id.content)
        val root = s.screenView.root
        assertEquals(DefaultsEntry.FIT_DEFAULTS_LINE, valueOf(root, "row-fit-defaults"))
        assertEquals(DefaultsEntry.DISTORTION_LIMITS_LINE, valueOf(root, "row-distortion-limits"))
        // a save from the sheet: the row's second line is no longer "The built-in values" without reopening Settings
        tap(s, s.screenView, "row-distortion-limits")
        (ShotKit.tagged(content, "dist-0") as EditText).setText("4")
        ShotKit.tagged(content, "dist-save").performClick(); settle()
        assertEquals(DefaultsEntry.distortionLimitsLine(s), valueOf(s.screenView.root, "row-distortion-limits"))
        assertNotEquals(DefaultsEntry.DISTORTION_LIMITS_LINE, valueOf(s.screenView.root, "row-distortion-limits"))
        assertTrue(valueOf(s.screenView.root, "row-distortion-limits"), valueOf(s.screenView.root, "row-distortion-limits").startsWith("H2 4"))
        // a save of the fit defaults: the row shows the saved set in one line
        tap(s, s.screenView, "row-fit-defaults")
        ShotKit.find(content) { it.contentDescription?.toString() == "Increase Max filters" }!!.performClick()
        ShotKit.tagged(content, "defaults-save").performClick(); settle()
        assertEquals(DefaultsEntry.fitDefaultsLine(s), valueOf(s.screenView.root, "row-fit-defaults"))
        assertNotEquals(DefaultsEntry.FIT_DEFAULTS_LINE, valueOf(s.screenView.root, "row-fit-defaults"))
        // set from outside and re-rendered (the way Settings comes back from another screen)
        DefaultsStore.of(s).clear(); s.render()
        assertEquals(DefaultsEntry.FIT_DEFAULTS_LINE, valueOf(s.screenView.root, "row-fit-defaults"))
        assertEquals(DefaultsEntry.DISTORTION_LIMITS_LINE, valueOf(s.screenView.root, "row-distortion-limits"))
    }

    // ------------------------------------------------------------------------------------------------ Music Assistant

    @Test fun `Forget token in the sheet asks with a red outline and a quiet Keep, then removes the token`() {
        AppState.init(ctx)
        unreadableToken(true)
        assertTrue(AppState.secure.hasToken())
        val s = settings()
        val sheet = s.maSheet(); settle()
        val before = AppState.credentialsVersion
        (ShotKit.tagged(sheet, "forget-token") as KitButton).also { assertEquals(KitButton.Kind.DESTRUCTIVE, it.kind) }.performClick(); settle()
        val d = latestDialog()
        assertEquals("Forget token", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals(DialogRole.DESTRUCTIVE, d.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        assertEquals("Keep", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        assertEquals(DialogRole.CANCEL, d.getButton(AlertDialog.BUTTON_NEGATIVE).tag)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertTrue("Keep keeps it", AppState.secure.hasToken())
        assertTrue(sheet.isShowing)
        val d2 = s.askForgetToken()!!; settle()
        d2.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertFalse(AppState.secure.hasToken())
        assertEquals(before + 1, AppState.credentialsVersion)
        assertFalse("the sheet closes", sheet.isShowing)
        assertNotNull("a note says it was removed", ShotKit.find(s.screenView.root) { it is Snackbar })
        assertEquals("Not set up", valueOf(s.screenView.root, "row-ma"))
    }

    @Test fun `Forget token is only in the sheet while a token is stored`() {
        val s = settings()
        s.previewMa(false, null, tokenStored = false)
        assertFalse(has(s.maSheet(), "forget-token"))
        s.lastSheet!!.dismiss()
        s.previewMa(true, "2.7.0", tokenStored = true)
        assertTrue(has(s.maSheet(), "forget-token"))
    }

    @Test fun `Save and connect wants an https address, and a good one is stored`() {
        AppState.init(ctx)
        val s = settings()
        val sheet = s.maSheet(); settle()
        val before = AppState.credentialsVersion
        (ShotKit.tagged(sheet, "ma-url") as EditText).setText("http://music-assistant.example")
        ShotKit.tagged(sheet, "ma-save").performClick(); settle()
        assertEquals("The address must start with https:// (TLS only).", ShadowToast.getTextOfLatestToast())
        assertEquals(before, AppState.credentialsVersion); assertTrue(sheet.isShowing)
        (ShotKit.tagged(sheet, "ma-url") as EditText).setText("https://music-assistant.example")
        ShotKit.tagged(sheet, "ma-save").performClick(); settle()
        assertEquals(before + 1, AppState.credentialsVersion)
        assertEquals("https://music-assistant.example", AppState.maUrl)
        assertFalse(sheet.isShowing)
    }

    @Test fun `the sheet's fields are styled with the kit and Cancel closes it`() {
        val s = settings()
        val sheet = s.maSheet(); settle()
        val url = ShotKit.tagged(sheet, "ma-url") as EditText
        assertEquals(16f, url.textSize / ctx.resources.displayMetrics.scaledDensity, 0.6f)
        assertTrue(url.minHeight >= (48 * ctx.resources.displayMetrics.density).toInt())
        assertTrue(text(sheet).contains("Server address (https only)"))
        assertTrue(text(sheet).contains("Admin long-lived token"))
        ShotKit.tagged(sheet, "close").performClick(); settle()
        assertFalse(sheet.isShowing)
    }

    // ------------------------------------------------------------------------------------------------ microphones

    @Test fun `the mic sheet names its file and its dB SPL calibration and opens the file picker and the calibration`() {
        val s = settingsWithMics()
        val sheet = s.micSheet(s.micNamed(labelUsb)); settle()
        assertEquals("Calibration file", (ShotKit.tagged(sheet, "mic-load-cal") as ValueRow).labelView.text.toString())
        assertTrue(valueOf(sheet, "mic-load-cal").startsWith("calibration.txt"))
        assertTrue(valueOf(sheet, "mic-spl-cal").startsWith("Calibrated with a meter, Dec 5, 2026, 9:12${nb}AM"))
        assertTrue(has(sheet, "mic-cal-facts"))
        // tap = pick a file
        ShotKit.tagged(sheet, "mic-load-cal").performClick(); settle()
        val pick = shadowOf(s).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, pick.intent.action)
        assertEquals(SettingsActivity.REQ_CAL, pick.requestCode)
        assertFalse(sheet.isShowing)
    }

    @Test fun `the dB SPL row opens the calibration of the speaker opened last, with the mic's key`() {
        val s = settingsWithMics()
        AppState.lastPlayer = speakerId to speakerName
        val sheet = s.micSheet(s.micNamed(labelUsb)); settle()
        ShotKit.tagged(sheet, "mic-spl-cal").performClick(); settle()
        val i = shadowOf(s).nextStartedActivity
        assertEquals(MeterCalActivity::class.java.name, i.component!!.className)
        assertEquals(speakerId, i.getStringExtra(MeterCalActivity.EXTRA_PLAYER))
        assertEquals(speakerName, i.getStringExtra(MeterCalActivity.EXTRA_NAME))
        assertEquals(keyUsb, i.getStringExtra(MeterCalActivity.EXTRA_INPUT_KEY))
    }

    @Test fun `the dB SPL row asks to open a speaker first when none was opened`() {
        val s = settingsWithMics()
        AppState.lastPlayer = null
        val sheet = s.micSheet(s.micNamed(labelUsb)); settle()
        ShadowToast.reset()
        ShotKit.tagged(sheet, "mic-spl-cal").performClick(); settle()
        assertTrue(ShadowToast.getTextOfLatestToast(), ShadowToast.getTextOfLatestToast().startsWith("Open a speaker first"))
        assertNull(shadowOf(s).nextStartedActivity)
    }

    @Test fun `a calibration file that cannot be read says so in plain words with the raw reason under Details`() {
        val s = settingsWithMics()
        s.micSheet(s.micNamed(labelUsb)); settle()
        s.previewCalImportError(); settle()
        val dv = latestDialog().window!!.decorView
        val t = text(dv)
        assertTrue(t, t.contains("Not a calibration file"))
        assertTrue(t, t.contains("has no readable calibration lines"))
        val details = ShotKit.tagged(dv, "details-text") as TextView
        assertTrue(details.text.toString().contains("IllegalArgumentException"))
        assertFalse("the class name is not in the plain text", t.substringBefore("Details").contains("IllegalArgumentException"))
        assertEquals("Close", latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals(DialogRole.EXPECTED, latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).tag)
    }

    @Test fun `a good calibration file is stored for the mic and a bad one is refused with the dialog`() {
        val s = settingsWithMics()
        val sheet = s.micSheet(s.micNamed(labelPhone)); settle()
        ShotKit.tagged(sheet, "mic-load-cal").performClick(); settle()
        val good = File.createTempFile("cal", ".txt").apply { writeText(Fake.CAL_TEXT); deleteOnExit() }
        s.onActivityResult(SettingsActivity.REQ_CAL, Activity.RESULT_OK, Intent().setData(Uri.fromFile(good))); settle()
        val stored = ctx.getSharedPreferences("cal", Context.MODE_PRIVATE)
        assertEquals(Fake.CAL_TEXT, stored.getString("text.$keyPhone", null))
        assertTrue(valueOf(s.screenView.root, "mic-1").startsWith("Calibration "))
        // a bad file
        s.micSheet(s.micNamed(labelUsb)); settle()
        ShotKit.tagged(s.lastSheet!!, "mic-load-cal").performClick(); settle()
        val bad = File.createTempFile("notcal", ".txt").apply { writeText("this is not a calibration file"); deleteOnExit() }
        s.onActivityResult(SettingsActivity.REQ_CAL, Activity.RESULT_OK, Intent().setData(Uri.fromFile(bad))); settle()
        assertTrue(text(latestDialog().window!!.decorView).contains("Not a calibration file"))
        assertEquals("the stored file of the USB mic is untouched", Fake.CAL_TEXT, stored.getString("text.$keyUsb", null))
    }

    // ------------------------------------------------------------------------------------------------ test sounds

    @Test fun `the test sounds sheet saves the hosted folder fallback and the row follows`() {
        val s = settings()
        val sheet = s.soundsSheet(); settle()
        assertTrue(has(sheet, "sounds-phone")); assertTrue(has(sheet, "hosted-base")); assertTrue(has(sheet, "sounds-check"))
        assertEquals(KitButton.Kind.TONAL, (ShotKit.tagged(sheet, "sounds-check") as KitButton).kind)
        ShotKit.tagged(sheet, "sounds-hosted").performClick()
        (ShotKit.tagged(sheet, "hosted-base") as EditText).setText("http://not-https.example/")
        ShotKit.tagged(sheet, "save-fallback").performClick(); settle()
        assertEquals("The hosted folder must start with https://", ShadowToast.getTextOfLatestToast())
        assertFalse(AppState.useHostedFallback); assertTrue(sheet.isShowing)
        (ShotKit.tagged(sheet, "hosted-base") as EditText).setText("https://hosted.example/room-eq/")
        ShotKit.tagged(sheet, "save-fallback").performClick(); settle()
        assertTrue(AppState.useHostedFallback)
        assertEquals("https://hosted.example/room-eq/", AppState.stimulusBase)
        assertFalse(sheet.isShowing)
        assertEquals("Hosted https folder fallback" + dot + "hosted.example/room-eq/", valueOf(s.screenView.root, "row-sounds-source"))
    }

    @Test fun `the sheet shows the last check as a green line, or an amber card when it failed`() {
        val s = settings()
        s.previewSounds("Ready: all fine", at(9, 12))
        val ok = s.soundsSheet(); settle()
        assertTrue(has(ok, "sounds-ok")); assertFalse(has(ok, "sounds-failed"))
        ok.dismiss()
        s.previewSounds("No private network address.", at(9, 14), ok = false)
        val bad = s.soundsSheet(); settle()
        assertTrue(has(bad, "sounds-failed")); assertTrue(text(bad).contains("No private network address."))
    }

    // ------------------------------------------------------------------------------------------------ diagnostics

    @Test fun `Diagnostics shows the crash report with Copy report and Clear, and the heap dump with its Save`() {
        AppState.init(ctx)
        AppState.crashes(ctx).write("main", IllegalStateException("made for the test"))
        HeapEvidence.dumpFile(ctx).writeBytes(ByteArray(2 * 1_048_576) { 0x41 })
        val s = settings()
        assertEquals("Crash report, connection log, heap dump", valueOf(s.screenView.root, "row-diagnostics"))
        val sheet = s.diagnosticsSheet(); settle()
        assertTrue(text(sheet).contains("The app closed unexpectedly last time"))
        assertFalse("the report's own text stays off the card", text(sheet).contains("IllegalStateException"))
        assertTrue(has(sheet, "heap-dump")); assertTrue(text(sheet).contains("2 MB before compression"))
        ShotKit.tagged(sheet, "crash-copy").performClick(); settle()
        val clip = (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!.getItemAt(0).text.toString()
        assertTrue(clip, clip.startsWith("Crash at"))
        // the heap dump dialog: the include-token tick is off, Save is the filled button
        ShotKit.tagged(sheet, "heap-dump-save").performClick(); settle()
        val dlg = s.heapDialog!!
        assertEquals("Save", dlg.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals(DialogRole.EXPECTED, dlg.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        assertEquals(DialogRole.CANCEL, dlg.getButton(AlertDialog.BUTTON_NEGATIVE).tag)
        val tick = ShotKit.tagged(dlg.window!!.decorView, "heap-dump-include") as CheckBox
        assertFalse(tick.isChecked)
        dlg.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        // Clear removes the report (and the dump with it) and the sheet comes back without them
        ShotKit.tagged(s.lastSheet!!, "crash-dismiss").performClick(); settle()
        assertNull(AppState.crashes(ctx).last())
        assertFalse(HeapEvidence.dumpFile(ctx).isFile)
        assertTrue(has(s.lastSheet!!, "crash-none")); assertFalse(has(s.lastSheet!!, "crash"))
        s.lastSheet!!.dismiss()
        assertEquals("Connection log, crash report, heap dump", valueOf(s.screenView.root, "row-diagnostics"))
    }

    @Test fun `the connection log shows the latest events newest first, selectable, with no copy button, and a new line updates it in place`() {
        AppState.init(ctx)
        AppState.connLog.add("Test sounds check: ready")
        val s = settings()
        val sheet = s.diagnosticsSheet(); settle()
        val events = ShotKit.tagged(sheet, "details-events") as TextView
        assertTrue(events.text.toString(), events.text.contains("Test sounds check: ready"))
        assertTrue(events.isTextSelectable)
        assertNull("the log is not cleaned, so it has no copy button", ShotKit.find(sheet) { it.tag == "events-copy" })
        assertFalse(text(sheet), text(sheet).contains("Copy log"))
        // a new line arrives while the sheet is open: the same sheet and the same view, with the line on top
        AppState.connLog.add("Reconnected to Music Assistant"); settle()
        assertTrue("the sheet was not rebuilt", sheet.isShowing); assertTrue(s.lastSheet === sheet)
        assertTrue(ShotKit.tagged(sheet, "details-events") === events)
        val now = events.text.toString()
        assertTrue(now, now.contains("Reconnected to Music Assistant") && now.indexOf("Reconnected to Music Assistant") < now.indexOf("Test sounds check: ready"))
    }

    @Test fun `a failed test-sound check says it in plain words on the card, with the check's own report only under Details`() {
        val s = settings()
        s.previewSounds(RAW_CHECK_FAILURE, at(9, 14), ok = false)
        val sheet = s.soundsSheet(); settle()
        val card = text(ShotKit.tagged(sheet, "sounds-failed"))
        assertTrue(card, card.contains("The check stopped while connecting to this phone's https server") && card.contains("Nothing was played."))
        for (raw in listOf("SSLHandshakeException", "javax.", "EOFException", "caused by", "192.0.2.10")) assertFalse("'$raw' on the card: $card", card.contains(raw))
        val details = ShotKit.tagged(sheet, "details-text") as TextView
        assertEquals(View.GONE, details.visibility)
        assertEquals(RAW_CHECK_FAILURE, details.text.toString())
        ShotKit.tagged(sheet, "details-toggle").performClick(); settle()
        assertEquals(View.VISIBLE, details.visibility)
        // a report that is already plain (no private address) has no Details
        assertEquals(PlainError.Say("No private network address: connect the phone to Wi-Fi.", null), SettingsText.soundsFailure("No private network address: connect the phone to Wi-Fi."))
        assertEquals("The check stopped while making the test sounds, so Music Assistant may not be able to fetch the test sounds. Nothing was played.",
            SettingsText.soundsFailure("Check failed while making the test sounds: java.lang.OutOfMemoryError: (no message)").plain)
    }

    // ------------------------------------------------------------------------------------------------ the mic check

    @Test fun `the mic check has a back arrow, the input picker and a filled Start that becomes an outline Stop`() {
        val a = mic()
        val root = a.screenView.root
        assertEquals("Mic check and live meter", (ShotKit.tagged(root, "header-title") as TextView).text.toString())
        tap(a, a.screenView, "header-back")
        assertTrue(a.isFinishing)
        val b = mic()
        val start = ShotKit.tagged(b.screenView.root, "start-stop") as KitButton
        assertEquals("Start", start.text.toString()); assertEquals(KitButton.Kind.FILLED, start.kind)
        b.previewCapturing("Dayton UMM-6 (USB)")
        assertEquals("Stop", start.text.toString())
        assertEquals("Stop is not red and not filled", KitButton.Kind.OUTLINE, start.kind)
        assertTrue(text(b.screenView.root).contains("Capturing from Dayton UMM-6 (USB)."))
    }

    @Test fun `the input row opens a list of the inputs and picking one closes it`() {
        val a = mic()
        a.previewCal(Fake.CAL_TEXT, "calibration.txt")
        assertEquals("Dayton UMM-6 (USB)", valueOf(a.screenView.root, "mic-input"))
        tap(a, a.screenView, "mic-input")
        assertTrue(text(a.screenView.root).contains("Dayton UMM-6 (USB)"))
        tap(a, a.screenView, "input-0")
        assertFalse(has(a.screenView.root, "input-0"))
    }

    @Test fun `the meter shows peak, RMS, clips and the range, and turns to clips when a sample clipped`() {
        val a = mic()
        a.previewCal(Fake.CAL_TEXT, "calibration.txt")
        a.showMeter(-38.2, -21.5, 0L, -39.1 to -37.6, DoubleArray(31) { -60.0 }, DoubleArray(31) { Math.pow(10.0, (it + 13) / 10.0) })
        val t = text(a.screenView.root)
        assertTrue(t, t.contains("RMS level\n-38.2 dBFS")); assertTrue(t, t.contains("Peak level\n-21.5 dBFS"))
        assertTrue(t, t.contains("Clipped samples\n0")); assertTrue(t, t.contains("spread 1.5 dB"))
        assertTrue(t, t.contains("peak -21.5 dBFS"))
        assertTrue(valueOf(a.screenView.root, "mic-cal").startsWith("calibration.txt"))
    }

    @Test fun `the input details open under their row and Copy diagnostics copies them`() {
        val a = mic()
        assertEquals(View.GONE, ShotKit.tagged(a.screenView.root, "input-details").visibility)
        tap(a, a.screenView, "row-input-details")
        assertEquals(View.VISIBLE, ShotKit.tagged(a.screenView.root, "input-details").visibility)
        ShadowToast.reset()
        tap(a, a.screenView, "copy-diagnostics")
        assertEquals("Diagnostics copied.", ShadowToast.getTextOfLatestToast())
        val clip = (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!.getItemAt(0).text.toString()
        assertTrue(clip, clip.contains("diagnostics"))
    }

    @Test fun `a refused microphone permission shows a card with the reason, Open app settings and Try again`() {
        val a = mic()
        a.onRequestPermissionsResult(1, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_DENIED))
        val t = text(a.screenView.root)
        assertTrue(t, t.contains(MicPermission.TITLE)); assertTrue(t, t.contains("Allow it in the phone's app settings"))
        assertTrue(has(a.screenView.root, "mic-try-again"))
        tap(a, a.screenView, "mic-open-settings")
        val i = shadowOf(a).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, i.action)
        assertEquals("package:" + ctx.packageName, i.data.toString())
    }

    // ------------------------------------------------------------------------------------------------ Calibrate dB SPL

    @Test fun `Calibrate dB SPL names the speaker, starts only after the box is ticked and says what it does`() {
        val m = meterCal()
        val root = m.screenView.root
        assertEquals("Calibrate dB SPL", (ShotKit.tagged(root, "header-title") as TextView).text.toString())
        assertEquals(speakerName, (ShotKit.tagged(root, "header-sub") as TextView).text.toString())
        val start = ShotKit.tagged(root, "start-spl-cal") as KitButton
        assertEquals(KitButton.Kind.FILLED, start.kind); assertEquals("Start", start.text.toString())
        assertFalse("Start waits for the tick", start.isEnabled)
        tap(m, m.screenView, "confirm-spl-cal")
        assertTrue(start.isEnabled)
        tap(m, m.screenView, "confirm-spl-cal")
        assertFalse(start.isEnabled)
        val t = text(root)
        assertTrue(t, t.contains("estimate")); assertTrue(t, t.contains("plays only after you press Start"))
        assertTrue(t, t.contains("Estimate: dBFS + 119.0 dB"))
        tap(m, m.screenView, "header-back")
        assertTrue(m.isFinishing)
    }

    @Test fun `a stored calibration is shown with its meter reading and Clear asks first, with a red Clear and a quiet Keep it`() {
        val m = meterCal(SplCalibration.of("7001234", 74.0, -38.5, at(9, 12)))
        val root = m.screenView.root
        assertTrue(text(root).contains("Calibrated Dec"))
        assertTrue(text(root).contains("Meter read 74.0 dB when the mic recorded -38.5 dBFS."))
        assertEquals(KitButton.Kind.DESTRUCTIVE, (ShotKit.tagged(root, "clear-spl-cal") as KitButton).kind)
        tap(m, m.screenView, "clear-spl-cal")
        val d = m.dialog!!; settle()
        assertEquals("Clear", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals(DialogRole.DESTRUCTIVE, d.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        assertEquals("Keep it", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertTrue("Keep it keeps it", has(root, "clear-spl-cal"))
        tap(m, m.screenView, "clear-spl-cal")
        m.dialog!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertFalse(has(root, "clear-spl-cal"))
        assertNotNull(ShotKit.find(root) { it is Snackbar })
    }

    @Test fun `the meter reading dialog keeps its roles`() {
        val m = meterCal()
        m.askReading(app.roomeq.android.engine.MeterCalMeasurement(-38.5, -70.0, -20.0, 0.4, 15.0)); settle()
        val d = m.dialog!!
        assertEquals("Save", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals(DialogRole.EXPECTED, d.getButton(AlertDialog.BUTTON_POSITIVE).tag)
        assertEquals("Discard", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        assertEquals(DialogRole.CANCEL, d.getButton(AlertDialog.BUTTON_NEGATIVE).tag)
    }

    @Test fun `a refused microphone permission on the calibration shows the same card`() {
        val m = meterCal()
        m.onRequestPermissionsResult(1, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_DENIED))
        assertTrue(has(m.screenView.root, "mic-denied")); assertTrue(has(m.screenView.root, "mic-open-settings"))
        m.onRequestPermissionsResult(1, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_GRANTED))
        assertFalse(has(m.screenView.root, "mic-denied"))
    }

    @Test fun `the calibration's entry points keep their shape`() {
        val i = MeterCalActivity.intent(ctx, speakerId, speakerName, keyUsb)
        assertEquals(MeterCalActivity::class.java.name, i.component!!.className)
        assertEquals(speakerId, i.getStringExtra(MeterCalActivity.EXTRA_PLAYER)); assertEquals(speakerName, i.getStringExtra(MeterCalActivity.EXTRA_NAME))
        assertEquals(keyUsb, i.getStringExtra(MeterCalActivity.EXTRA_INPUT_KEY))
        assertFalse(MeterCalActivity.intent(ctx, speakerId, speakerName, null).hasExtra(MeterCalActivity.EXTRA_INPUT_KEY))
        assertEquals("input:$keyUsb", MeterCalActivity.micIdOfKey(null, keyUsb))
        assertNull(MeterCalActivity.micIdOf(null, null))
        assertEquals(Fake.cal.serial, MeterCalActivity.micIdOfKey(Fake.cal, keyUsb))
    }

    // ------------------------------------------------------------------------------------------------ words, and the notification

    @Test fun `the rows' words come from what the screen knows`() {
        assertEquals("Connecting\u2026", SettingsText.maValue(false, true, true, null))
        assertEquals("Not set up", SettingsText.maValue(false, false, false, null))
        assertEquals("Not set up", SettingsText.maValue(true, false, false, "2.7.0"))
        assertEquals("Connected" + dot + "token stored", SettingsText.maValue(true, false, true, null))
        assertEquals("Not connected" + dot + "token stored", SettingsText.maValue(false, false, true, "2.7.0"))
        assertEquals("No calibration file", SettingsText.micValue(null, null, false, false))
        assertEquals("The stored calibration file cannot be read", SettingsText.micValue(null, null, true, false))
        assertEquals("Calibration a.txt" + dot + "10${nb}Hz to 20${nb}kHz" + dot + "dB${nb}SPL calibrated", SettingsText.micValue("a.txt", "10${nb}Hz to 20${nb}kHz", false, true))
        assertEquals("Served by this phone over HTTPS", SettingsText.soundsSource(false, "https://ignored.example/"))
        assertEquals("Hosted https folder fallback", SettingsText.soundsSource(true, ""))
        assertEquals("Not checked yet", SettingsText.soundsCheck(null, null))
        assertEquals("Last check 6:12${nb}PM" + dot + "passed", SettingsText.soundsCheck(true, "6:12${nb}PM"))
        assertEquals("Checking\u2026", SettingsText.soundsCheck(true, "6:12${nb}PM", running = true))
        assertEquals("No events yet.", SettingsText.events(emptyList(), 3))
        assertEquals("b\na", SettingsText.events(listOf("a", "b"), 3))
    }

    /** The foreground notification of the test-sound server: what the user reads in the shade is plain words. */
    @Test fun `the test-sound notification text is plain user text`() {
        val src = File("src/main/kotlin/app/roomeq/android/serve/StimulusService.kt").readText()
        val titleOrNull = Regex("""setContentTitle\("([^"]*)"\)""").find(src)?.groupValues?.get(1)
        val bodyOrNull = Regex("""setContentText\("([^"]*)"\)""").find(src)?.groupValues?.get(1)
        assertNotNull("no setContentTitle in StimulusService", titleOrNull); assertNotNull("no setContentText in StimulusService", bodyOrNull)
        val title: String = titleOrNull!!; val body: String = bodyOrNull!!
        val british = Regex("favour|\\bgrey|colour|behaviour|\\banalys(e|ed|es|ing)\\b|centre|cancelled|optimis|organis|summaris|licence|whilst", RegexOption.IGNORE_CASE)
        val retired = Regex("\\bMLP\\b|main seat|listening (position|spot)|\\bon speaker\\b|plays now", RegexOption.IGNORE_CASE)
        for (t in listOf(title, body)) {
            assertFalse("no exception text: $t", Regex("Exception|Error:|\\bjava\\.|\\bkotlin\\.|\\\$\\{|\\bat \\w+\\.\\w+\\(").containsMatchIn(t))
            assertFalse("US spelling: $t", british.containsMatchIn(t))
            assertFalse("glossary: $t", retired.containsMatchIn(t))
            assertFalse("a number and its unit are joined by a non-breaking space: $t", unitGap.containsMatchIn(t))
            assertTrue("a sentence: $t", t.first().isUpperCase())
            assertFalse("no trailing space: $t", t != t.trim())
        }
        assertTrue(body.endsWith(".")); assertEquals("Room EQ is serving test sounds", title)
    }
}
