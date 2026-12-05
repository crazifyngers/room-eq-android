package app.roomeq.android.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SessionSummaryTextTest {
    private fun s(kind: MeasureKind = MeasureKind.RAW, applied: Boolean = false, option: String? = null, label: String? = null) =
        SessionSummary("id", 0, 0, "Speaker 1", "p", kind, SessionStatus.ENDED, 3, "Harman", applied, 2, "0.2.7", option, label)

    @Test fun `type and applied lines are consistent`() {
        assertEquals("New measurement", s().typeText)
        assertEquals("Refine", s(MeasureKind.REFINE).typeText)
        assertEquals("No", s().appliedText)
        assertEquals("Yes (Most accurate)", s(applied = true, label = "Most accurate (9 filters)").appliedText)
        assertEquals("Yes (Fewest filters, peaks within 1.0 dB)", s(applied = true, option = SessionMath.OPTION_TIGHT).appliedText)
        assertEquals("Yes", s(applied = true).appliedText)
    }

    @Test fun `a fit name loses its filter count where the count is shown elsewhere`() {
        assertEquals("Fewest filters, peaks within 1.5 dB", SessionMath.withoutCount("Fewest filters, peaks within 1.5 dB (5 filters)"))
        assertEquals("Most accurate", SessionMath.withoutCount("Most accurate (1 filter)"))
        assertEquals("5 filters (picked)", SessionMath.withoutCount("5 filters (picked)"))
    }
}
