package eu.kanade.tachiyomi.extension.ko.wolfdotcomwfwf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WolfUrlTest {
    @Test
    fun completedUrlKeepsItsFiltersAndUsesRequestedPage() {
        val url = buildCompletedListUrl(
            "https://wfwf552.com",
            "https://wfwf552.com/end?genre=action&pg=7",
            2,
        )

        assertEquals("/end", url.encodedPath)
        assertEquals("action", url.queryParameter("genre"))
        assertEquals("2", url.queryParameter("pg"))
    }

    @Test
    fun completedUrlDefaultsToCurrentDomain() {
        val url = buildCompletedListUrl("https://wfwf553.com", "", 1)

        assertEquals("https://wfwf553.com/end?pg=1", url.toString())
    }

    @Test
    fun tabUrlsMustUseHttpsWfwfDomainAndExpectedPath() {
        assertTrue(isValidWfwfTabUrl("https://wfwf552.com/ing?o=f", "ing"))
        assertTrue(isValidWfwfTabUrl("https://wfwf552.com/end", "end"))
        assertFalse(isValidWfwfTabUrl("http://wfwf552.com/end", "end"))
        assertFalse(isValidWfwfTabUrl("https://other.example/end", "end"))
        assertFalse(isValidWfwfTabUrl("https://wfwf552.com/ing", "end"))
    }
}
