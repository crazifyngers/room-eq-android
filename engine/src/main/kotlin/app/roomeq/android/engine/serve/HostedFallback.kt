package app.roomeq.android.engine.serve

import app.roomeq.android.engine.StimulusSet
import app.roomeq.android.engine.StimulusSpec
import app.roomeq.android.engine.StimulusUrls
import app.roomeq.android.engine.UrlSource

/**
 * Optional fallback (off by default): the test sounds from a hosted https folder instead of the phone. The analysis uses the samples
 * this phone made, so a hosted file is only used when its sha256 is the one the phone's file has; otherwise reading that URL
 * throws a message saying so, instead of measuring against a file the analysis does not match.
 */
class HostedFallback(private val baseUrl: String, private val bundle: (Int) -> StimulusStore.Bundle, private val known: () -> Map<String, String>, private val hostedSha: Map<String, String> = StimulusSpec.HOSTED_SHA256) : UrlSource {
    /** v0.3.1: the hosted folder holds 48 kHz mono files only; any other rate or a left/right file is refused with a message. */
    override fun urls(rate: Int, layout: app.roomeq.android.engine.StimulusLayout): StimulusUrls {
        StimulusSet.hostedRefusal(rate, layout)?.let { why ->
            return StimulusUrls("", "", "", listOf(StimulusUrls.SWEEP, StimulusUrls.SWEEP_M6, StimulusUrls.PINK).associateWith { why }).also { last = it }
        }
        val mine = bundle(rate).hashes()
        val u = StimulusSet.hosted(baseUrl, hostedSha[StimulusSpec.SWEEP_FILE]!!, hostedSha[StimulusSpec.PINK_FILE]!!, hostedSha[StimulusSpec.SWEEP_M6_FILE]!!).urls(rate, layout)
        val role = mapOf(StimulusSpec.SWEEP_FILE to StimulusUrls.SWEEP, StimulusSpec.SWEEP_M6_FILE to StimulusUrls.SWEEP_M6, StimulusSpec.PINK_FILE to StimulusUrls.PINK)
        val refused = hostedSha.filter { (n, sha) -> mine[n] != sha }.entries.associate { (n, _) ->
            role.getValue(n) to "The hosted copy of $n is not the same samples this phone made, so measuring with it would not match the analysis. Turn the hosted fallback off in Advanced."
        }
        return StimulusUrls(u.sweep, u.sweepM6, u.pink, refused).also { last = it }
    }
    private var last: StimulusUrls? = null
    override fun lastUrls(): StimulusUrls? = last
    override fun hashes(): Map<String, String> = known()
}
