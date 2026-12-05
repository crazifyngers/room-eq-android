package app.roomeq.android.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DecibelsTest {
    @Test
    fun `known reference points convert both ways`() {
        assertEquals(0.0, Decibels.amplitudeToDb(1.0), EPS)
        assertEquals(20.0, Decibels.amplitudeToDb(10.0), EPS)
        assertEquals(-20.0, Decibels.amplitudeToDb(0.1), EPS)
        assertEquals(6.0206, Decibels.amplitudeToDb(2.0), 1e-4)
        assertEquals(10.0, Decibels.powerToDb(10.0), EPS)
        assertEquals(3.0103, Decibels.powerToDb(2.0), 1e-4)

        assertEquals(1.0, Decibels.dbToAmplitude(0.0), EPS)
        assertEquals(10.0, Decibels.dbToAmplitude(20.0), EPS)
        assertEquals(0.5, Decibels.dbToAmplitude(-6.0206), 1e-4)
        assertEquals(100.0, Decibels.dbToPower(20.0), EPS)
    }

    @Test
    fun `round trip over a typical EQ gain range`() {
        for (db in listOf(-60.0, -12.0, -3.0, 0.0, 3.0, 12.0)) {
            assertEquals(db, Decibels.amplitudeToDb(Decibels.dbToAmplitude(db)), EPS)
            assertEquals(db, Decibels.powerToDb(Decibels.dbToPower(db)), EPS)
        }
    }

    @Test
    fun `zero maps to negative infinity`() {
        assertEquals(Double.NEGATIVE_INFINITY, Decibels.amplitudeToDb(0.0))
        assertEquals(Double.NEGATIVE_INFINITY, Decibels.powerToDb(0.0))
    }

    private companion object {
        const val EPS = 1e-9
    }
}
