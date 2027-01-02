package com.abdullah.visionbridge
import com.abdullah.visionbridge.domain.model.*
import org.junit.Assert.*
import org.junit.Test
class AnalysisReadinessTest {
    @Test fun cloudTextWithoutKeyIsBlocked() {
        assertNotNull(AnalysisReadiness.error(AppSettings(onPhone=false), false))
    }
    @Test fun workOnThePhoneNeedsNoKeyInAnyMode() {
        for(mode in AnalysisMode.entries) assertNull(AnalysisReadiness.error(AppSettings(mode=mode,onPhone=true), false))
    }
    @Test fun theCompanionStartsWithoutAKeyOnThePhoneAndNotOverTheNetwork() {
        assertNull(AnalysisReadiness.error(AppSettings(onPhone=true), hasKey=false, companion=true))
        assertEquals(AnalysisReadiness.COMPANION_MISSING_KEY, AnalysisReadiness.error(AppSettings(onPhone=false), hasKey=false, companion=true))
        assertNull(AnalysisReadiness.error(AppSettings(onPhone=false), hasKey=true, companion=true))
    }
    @Test fun noStartAsksForAKeyByItself() {
        // A second rule beside the one above kept the companion on the phone from starting until build 103.
        val source = java.io.File("src/main/java/com/abdullah/visionbridge/ui/MainViewModel.kt").readText()
        assertFalse(source.contains(Regex("""!\s*hasKey""")))
    }
    @Test fun validKeyAllowsCloudModes() {
        for(mode in AnalysisMode.entries) assertNull(AnalysisReadiness.error(AppSettings(mode=mode), true))
    }
}
