package app.roomeq.android.engine.serve

import app.roomeq.android.engine.serve.ForegroundGate.Stop
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ForegroundGateTest {
    @Test fun `a stop before the service ran startForeground is deferred and the service stops itself afterwards`() {
        val g = ForegroundGate()
        g.starting()
        assertEquals(Stop.DEFERRED, g.stopping())          // the check's immediate stop: must NOT call stopService
        assertTrue(g.commandRan())                           // onStartCommand: startForeground done, now stopSelf()
        assertFalse(g.isRunning); assertFalse(g.isPending)
    }

    @Test fun `a normal serving window stops with stopService after the service is running`() {
        val g = ForegroundGate()
        g.starting(); assertFalse(g.commandRan()); assertTrue(g.isRunning)
        assertEquals(Stop.STOP_NOW, g.stopping())
        assertEquals(Stop.NOTHING_TO_STOP, g.stopping())
        g.destroyed()
    }

    @Test fun `a start after a deferred stop cancels the stop`() {
        val g = ForegroundGate()
        g.starting(); assertEquals(Stop.DEFERRED, g.stopping())
        g.starting()                                          // serving again before the first command ran
        assertFalse(g.commandRan())                           // first command: still one start pending, no stop
        assertFalse(g.commandRan()); assertTrue(g.isRunning)  // second command: the wish was cancelled, keeps running
    }

    @Test fun `two pending starts and a stop stop only after both commands ran`() {
        val g = ForegroundGate()
        g.starting(); g.starting(); assertEquals(Stop.DEFERRED, g.stopping())
        assertFalse(g.commandRan()); assertTrue(g.commandRan())
    }

    @Test fun `a refused start leaves nothing pending, so a stop is a no-op`() {
        val g = ForegroundGate()
        g.starting(); g.startRefused()
        assertEquals(Stop.NOTHING_TO_STOP, g.stopping())
        assertFalse(g.isPending)
    }

    @Test fun `stop with nothing started does nothing and the system destroying the service resets running`() {
        val g = ForegroundGate()
        assertEquals(Stop.NOTHING_TO_STOP, g.stopping())
        g.starting(); g.commandRan(); g.destroyed()
        assertEquals(Stop.NOTHING_TO_STOP, g.stopping())
    }

    /** The whole chain the app had: host serving with real hooks built on the gate, stopped at once (the old crash). */
    @Test fun `a very short serving never stops the service before startForeground`() {
        val g = ForegroundGate(); val calls = ArrayList<String>()
        val hooks = object : ServingHooks {
            override fun started() { g.starting(); calls += "startForegroundService" }
            override fun stopped() { if (g.stopping() == Stop.STOP_NOW) calls += "stopService" else calls += "stop deferred" }
        }
        hooks.started(); hooks.stopped()
        assertEquals(listOf("startForegroundService", "stop deferred"), calls)
        assertTrue(g.commandRan())   // service: startForeground(); stopSelf()
    }
}
