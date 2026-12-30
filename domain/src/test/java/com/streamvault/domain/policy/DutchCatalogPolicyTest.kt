package com.streamvault.domain.policy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DutchCatalogPolicyTest {
    @Test fun `Dutch provider tags match in standard and 4K categories`() {
        listOf("NLᴴᴰ", "NETHERLANDS - Movies", "NL - Films", "4K-NL | Films", "nl series", "NEDERLANDS", "Dutch Movies", "NL").forEach {
            assertTrue(it, isDutchCatalogCategory(it))
        }
    }
    @Test fun `unrelated country labels do not match`() {
        listOf("FINLAND", "ENGLISH", "ONLY 4K", "DE - Films", "WORLDWIDE").forEach {
            assertFalse(it, isDutchCatalogCategory(it))
        }
    }
    @Test fun `NL live filter excludes online in foreign category names`() {
        assertFalse(matchesCatalogRegionQuery("AT| CANAL+ ONLINE SPORT", "nl"))
        assertTrue(matchesCatalogRegionQuery("NL| CANAL+ ONLINE SPORT", "nl"))
        assertTrue(matchesCatalogRegionQuery("AT| CANAL+ ONLINE SPORT", "sport"))
        assertTrue(matchesCatalogRegionQuery("AT| CANAL+ ONLINE SPORT", ""))
    }
}
