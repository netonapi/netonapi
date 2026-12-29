package logic

import kotlin.test.*

class MeterEvidenceTest {
    @Test fun hidesSplitUsageAndKeepsContentAndTerminal() {
        val filter = HideUsage()
        assertEquals("", filter.feed("data: {\"cho"))
        val result = filter.feed("ices\":[1],\"usage\":{}}\n\ndata: {\"choices\":[],\"usage\":{}}\n\ndata: [DONE]\n\n")
        assertEquals("data: {\"choices\":[1]}\n\ndata: [DONE]\n\n", result)
    }

    @Test fun rejectsUnsafeRequestIds() {
        val e = MeterEvidence("test")
        for (bad in listOf("sk-secret", "a\nb", "x".repeat(129), "Bearer abc")) {
            e.requestId = bad
            assertNull(e.requestId)
        }
        e.requestId = "req-123"
        assertEquals("req-123", e.requestId)
    }
}
