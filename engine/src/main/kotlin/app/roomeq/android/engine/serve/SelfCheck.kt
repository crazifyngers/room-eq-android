package app.roomeq.android.engine.serve

/** What the on-phone check found, in plain words. */
class CheckReport(val ok: Boolean, val text: String)

/**
 * The silent check of the test sounds on this phone: looks for a private network address and makes (or re-checks) the files. It
 * opens no server: the phone listens only while test sounds play. Never throws: every failure (any Throwable) becomes a report
 * with the class and message.
 */
object SelfCheck {
    /** [rate]: the rate of the test sounds to check (the app passes the last speaker's rate, or the mic's when none was read yet). */
    fun run(host: StimulusHost, rate: Int): CheckReport {
        var step = "starting"
        val t0 = System.nanoTime()
        return try {
            step = "making the test sounds"
            val (address, b) = host.checkFiles(rate)
            CheckReport(true, "Ready: the phone made the test sounds and can serve them from ${address.address.hostAddress} (private network). Nothing was opened or played. " +
                "Files: ${b.entries.joinToString(", ") { it.name.substringAfter("roomeq-").substringBefore("-v") + " " + it.sha256.take(8) }}. " +
                "First-run making took ${"%.1f".format(b.generationSeconds)}\u00A0s; this check ${"%.1f".format((System.nanoTime() - t0) / 1e9)}\u00A0s.")
        } catch (e: NoPrivateAddressException) {
            CheckReport(false, e.message ?: "No private network address.")
        } catch (e: Exception) {
            CheckReport(false, "Check failed while $step: ${describe(e)}")
        } catch (e: LinkageError) {
            CheckReport(false, "Check failed while $step: ${describe(e)}")
        }
    }

    fun describe(t: Throwable): String {
        val sb = StringBuilder("${t.javaClass.name}: ${t.message ?: "(no message)"}")
        var c = t.cause; var n = 0
        while (c != null && n < 3) { sb.append(" (caused by ${c.javaClass.name}: ${c.message ?: "(no message)"})"); c = c.cause; n++ }
        return sb.toString()
    }
}
