package pro.veor.d3reminder

import android.content.pm.PackageManager
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

@Suppress("DEPRECATION")
class UpdateArchiveTest {
    @Test fun onlyRequestLegacyCollectionWhereNeeded() {
        val old = PackageManager.GET_SIGNATURES
        val current = PackageManager.GET_SIGNING_CERTIFICATES
        for (api in 26..37) {
            val expected = when (api) {
                26, 27 -> old
                28, 29, 33 -> current or old
                else -> current
            }
            assertEquals("API $api", expected, archiveFlags(api))
        }
    }

    @Test fun readCurrentSignerButNeverTrustTheDebugKey() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager
        val path = context.applicationInfo.sourceDir
        val sdk = Build.VERSION.SDK_INT
        val candidate = requireNotNull(pm.getPackageArchiveInfo(path, archiveFlags(sdk)))
        assertEquals(context.packageName, candidate.packageName)
        if (sdk >= 28) {
            val current = PackageManager.GET_SIGNING_CERTIFICATES
            val installed = pm.getPackageInfo(context.packageName, current)
            val actual = requireNotNull(candidate.signingInfo).apkContentsSigners.single()
            assertEquals(requireNotNull(installed.signingInfo).apkContentsSigners.single(), actual)
            val before = pm.getPackageArchiveInfo(path, current)?.signingInfo?.apkContentsSigners
            android.util.Log.i("ArchiveProof", "api=$sdk modernOnly=${before?.size ?: 0} current=1")
        }
        assertFalse(candidate.trusted())
    }
}
