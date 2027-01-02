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
    @Test fun validKeyAllowsCloudModes() {
        for(mode in AnalysisMode.entries) assertNull(AnalysisReadiness.error(AppSettings(mode=mode), true))
    }
}
