package app.roomeq.android.core.fit

/**
 * v0.2.8: the order every EQ is shown, stored and written in: centre frequency ascending (a shelf by its corner frequency).
 * Equal frequencies tie-break on gain, Q, type so the order is deterministic. Cascaded biquads add in dB, so order never
 * changes the response; [PeqFitter] sorts once, where a fit result is built, and loaders/writers apply it again to old data.
 */
object BandOrder : Comparator<Band> {
    override fun compare(a: Band, b: Band): Int {
        var c = a.frequency.compareTo(b.frequency)
        if (c == 0) c = a.gain.compareTo(b.gain)
        if (c == 0) c = a.q.compareTo(b.q)
        if (c == 0) c = a.type.ordinal.compareTo(b.type.ordinal)
        if (c == 0) c = a.enabled.compareTo(b.enabled)
        return c
    }
}

fun List<Band>.sortedByFrequency(): List<Band> = sortedWith(BandOrder)
