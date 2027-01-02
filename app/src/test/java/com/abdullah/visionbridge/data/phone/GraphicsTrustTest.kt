package com.abdullah.visionbridge.data.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphicsTrustTest {
    private val store = object : GraphicsTrust.Store { override var text = "" }
    /** The app as it starts anew. */
    private fun start(crashed: Boolean = false, setup: String = "phone/0.21.0/model") = GraphicsTrust(store, setup) { crashed }

    @Test fun aCrashAtTheFirstPictureEndsItThoughTheModelHadLoaded() {
        start().run { assertTrue(allowed()); trying() }
        assertFalse(start(crashed = true).allowed())
        assertFalse("and stays so", start().allowed())
    }

    @Test fun beingClosedWhileItLoadsIsNoCrash() {
        start().trying()
        assertTrue(start(crashed = false).allowed())
    }

    @Test fun aPictureAnsweredProvesItAndALaterCrashIsNotHeldAgainstIt() {
        start().run { trying(); proven(); trying() }
        assertTrue(start(crashed = true).allowed())
    }

    @Test fun anUpdateOfSystemLibraryOrModelGivesItAnotherChance() {
        start().refused()
        assertFalse(start().allowed()); assertTrue(start(setup = "phone/0.22.0/model").allowed())
    }

    @Test fun whatWasBrokenOffTellsNothing() {
        start().run { trying(); undecided() }
        assertTrue(start(crashed = true).allowed())
    }
}
