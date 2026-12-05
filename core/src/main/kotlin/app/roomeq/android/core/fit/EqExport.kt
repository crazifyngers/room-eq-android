package app.roomeq.android.core.fit

import java.util.Locale

/**
 * Equalizer APO text export/import.
 *
 * Syntax from the Equalizer APO "Configuration reference" wiki (sourceforge.net/p/equalizerapo/wiki/Configuration reference/,
 * read from a live speaker): `Preamp: <x> dB` and `Filter <n>: ON <Type> Fc <f> Hz Gain <g> dB Q <q>`. The plain APO types
 * LS/HS (fixed slope) and HP/LP (no Q) cannot carry MA's Q, so the Q-carrying variants are written:
 * PK, LSC, HSC (Q optional since APO 1.2.1), HPQ, LPQ, NO. The parser also reads LS/HS/HP/LP/PEQ forms
 * with a Q, and uses Q 0.7071 when a shelf/pass line has none.
 */
object ApoExport {
    data class ApoConfig(val preampDb: Double, val bands: List<Band>)

    fun format(bands: List<Band>, preampDb: Double = 0.0): String {
        val sb = StringBuilder()
        sb.append("Preamp: ").append(num(preampDb, 2)).append(" dB\n")
        bands.forEachIndexed { i, b ->
            val on = if (b.enabled) "ON" else "OFF"
            val fc = "Fc ${num(b.frequency, 1)} Hz"
            val q = "Q ${num(b.q, 3)}"
            val gain = "Gain ${num(b.gain, 2)} dB"
            val body = when (b.type) {
                BandType.PEAK -> "PK $fc $gain $q"
                BandType.LOW_SHELF -> "LSC $fc $gain $q"
                BandType.HIGH_SHELF -> "HSC $fc $gain $q"
                BandType.HIGH_PASS -> "HPQ $fc $q"
                BandType.LOW_PASS -> "LPQ $fc $q"
                BandType.NOTCH -> "NO $fc $q"
            }
            sb.append("Filter ${i + 1}: $on $body\n")
        }
        return sb.toString()
    }

    fun parse(text: String): ApoConfig {
        var preamp = 0.0
        val bands = mutableListOf<Band>()
        for (raw in text.lines()) {
            val line = raw.substringBefore('#').trim()
            if (line.startsWith("Preamp:", ignoreCase = true)) {
                preamp += Regex("""Preamp:\s*([-+]?[\d.]+)\s*dB""", RegexOption.IGNORE_CASE).find(line)
                    ?.groupValues?.get(1)?.toDouble() ?: throw IllegalArgumentException("Bad preamp line: $raw")
                continue
            }
            if (!line.startsWith("Filter", ignoreCase = true)) continue
            val rest = line.substringAfter(':').trim().split(Regex("\\s+"))
            if (rest.size < 2) throw IllegalArgumentException("Bad filter line: $raw")
            val enabled = rest[0].equals("ON", ignoreCase = true)
            val typeTok = rest[1].uppercase(Locale.ROOT)
            fun valueAfter(key: String): Double? {
                val i = rest.indexOfFirst { it.equals(key, ignoreCase = true) }
                return if (i >= 0 && i + 1 < rest.size) rest[i + 1].toDouble() else null
            }
            val type = when (typeTok) {
                "PK", "PEQ", "MODAL" -> BandType.PEAK
                "LS", "LSC" -> BandType.LOW_SHELF
                "HS", "HSC" -> BandType.HIGH_SHELF
                "HP", "HPQ" -> BandType.HIGH_PASS
                "LP", "LPQ" -> BandType.LOW_PASS
                "NO" -> BandType.NOTCH
                else -> throw IllegalArgumentException("Unsupported APO filter type '$typeTok' in: $raw")
            }
            val fc = valueAfter("Fc") ?: throw IllegalArgumentException("No Fc in: $raw")
            val gain = if (type.hasGain) valueAfter("Gain") ?: 0.0 else 0.0
            val q = valueAfter("Q") ?: if (type == BandType.PEAK) throw IllegalArgumentException("No Q in: $raw") else 0.7071
            bands += Band(type, fc, gain, q, enabled)
        }
        return ApoConfig(preamp, bands)
    }

    private fun num(v: Double, decimals: Int) = String.format(Locale.ROOT, "%.${decimals}f", v)
}

/**
 * Music Assistant `parametric_eq` filter JSON, field names from music-assistant-models 1.1.205
 * (music_assistant_models/dsp.py:72-98, pinned by MA server 2.10.8): {type, enabled, preamp, per_channel_preamp,
 * bands[{frequency, q, gain, type, enabled, channel}]}. Channel is always "ALL"; preamp 0.
 */
object MaExport {
    fun parametricEqJson(bands: List<Band>, preampDb: Double = 0.0, enabled: Boolean = true): String {
        val sb = StringBuilder()
        sb.append("{\"type\":\"parametric_eq\",\"enabled\":").append(enabled)
            .append(",\"preamp\":").append(num(preampDb))
            .append(",\"per_channel_preamp\":{},\"bands\":[")
        bands.forEachIndexed { i, b ->
            if (i > 0) sb.append(',')
            sb.append("{\"frequency\":").append(num(b.frequency))
                .append(",\"q\":").append(num(b.q))
                .append(",\"gain\":").append(num(b.gain))
                .append(",\"type\":\"").append(b.type.maName).append('"')
                .append(",\"enabled\":").append(b.enabled)
                .append(",\"channel\":\"ALL\"}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun num(v: Double): String {
        require(v.isFinite())
        return java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString().let { if (it.contains('.') || it.contains('E')) it else "$it.0" }
    }
}
