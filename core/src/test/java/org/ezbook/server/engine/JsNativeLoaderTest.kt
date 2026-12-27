package org.ezbook.server.engine

import com.dokar.quickjs.quickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class JsNativeLoaderTest {
    @Test fun oneNativeDependency() {
        assertEquals(listOf("quickjs"), JsNativeLoader.LIBS)
    }

    @Test fun eagerInitAndRuntimeCreationUseTheSameLibrary() = runBlocking {
        repeat(2) {
            JsNativeLoader.load()
            quickJs(Dispatchers.Default) {
                assertEquals("42", evaluate<String>("String(40 + 2)"))
            }
        }
    }
}
