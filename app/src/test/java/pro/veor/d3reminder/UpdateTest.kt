package pro.veor.d3reminder

import org.junit.Assert.*
import org.junit.Test
import java.net.URL
import java.io.ByteArrayOutputStream

class UpdateTest {
    @Test fun compareFullVersion() {
        assertTrue(newerVersion("1.0.10","1.0.9"))
        assertFalse(newerVersion("1.0.1","1.0.1"))
        assertFalse(newerVersion("1.0.9","1.1.0"))
        listOf("1.0", "1.0.2-beta", "01.3.2", "../2.0.0").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { newerVersion(invalid,"1.0.0") }
        }
    }
    @Test fun requireBoundedFileAndExactChecksum() {
        val hex="ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val output=ByteArrayOutputStream()
        copyChecked("abc".byteInputStream(),output,3L,hex) {}
        assertEquals("abc",output.toString("UTF-8"))
        listOf("ab","abcd","abd").forEach { bad ->
            assertThrows(Exception::class.java) { copyChecked(bad.byteInputStream(),null,3L,hex) {} }
        }
        assertThrows(IllegalArgumentException::class.java) { copyChecked("".byteInputStream(),null,2_000_000_001L,hex) {} }
    }
    @Test fun allowOnlySecureGithubAssets() {
        val host="release-assets.githubusercontent.com"
        assertTrue(validAssetUrl(URL("https://$host/test")))
        for(url in listOf("http://$host","https://$host.invalid","https://$host:444","https://x@$host")) {
            assertFalse(validAssetUrl(URL(url)))
        }
    }
}
