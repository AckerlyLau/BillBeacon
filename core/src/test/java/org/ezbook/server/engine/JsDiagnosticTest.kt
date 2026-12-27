package org.ezbook.server.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JsDiagnosticTest {
    @Test fun diagnosticsPreserveKindAndLineWithoutSourceOrBillText() {
        val message = jsDiagnostic(IllegalArgumentException("SyntaxError: private-input at bill.js:32:7"))
        assertTrue("SyntaxError" in message && "bill.js:32:7" in message)
        assertFalse("private-input" in message)
        assertTrue("3 秒" in jsDiagnostic(Exception("InternalError: interrupted")))
        assertTrue("1 MiB" in jsDiagnostic(Exception("JS output limit")))
    }
}
