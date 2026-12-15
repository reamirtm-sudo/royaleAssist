package com.macle.royaleassist.lookup

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VerifyCheckTest {
    @Test
    fun detectsClearanceCookieAmongOtherCookies() {
        assertTrue(VerifyCheck.hasClearanceCookie("cf_clearance=token; other=value"))
        assertTrue(VerifyCheck.hasClearanceCookie("other=value; cf_clearance=token"))
    }

    @Test
    fun rejectsMissingEmptyOrSimilarlyNamedCookies() {
        assertFalse(VerifyCheck.hasClearanceCookie(null))
        assertFalse(VerifyCheck.hasClearanceCookie(""))
        assertFalse(VerifyCheck.hasClearanceCookie("other=value"))
        assertFalse(VerifyCheck.hasClearanceCookie("not_cf_clearance=token"))
        assertFalse(VerifyCheck.hasClearanceCookie("cf_clearance="))
    }
}
