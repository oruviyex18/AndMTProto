package io.github.oruviyex18.andmtproto

import org.junit.Assert.assertEquals
import org.junit.Test

/** The update card opens only links into this project on GitHub. */
class UpdateLinkTest {
    private fun ok(url: String) = assertEquals(url, UpdateCheck.ownLink(url))
    private fun refused(url: String) = assertEquals(url, "", UpdateCheck.ownLink(url))

    @Test
    fun releasePageAndApkAreKept() {
        ok("https://github.com/oruviyex18/AndMTProto/releases/tag/android-v1.12.0-android.7")
        ok("https://github.com/oruviyex18/AndMTProto/releases/download/android-v1.12.0-android.7/AndMTProto-android-v1.12.0-android.7.apk")
    }

    @Test
    fun anythingElseIsRefused() {
        refused("")
        refused("not a url")
        refused("http://github.com/oruviyex18/AndMTProto/releases/latest")
        refused("https://github.com.evil.example/oruviyex18/AndMTProto/x.apk")
        refused("https://github.com@evil.example/oruviyex18/AndMTProto/x.apk")
        refused("https://user@github.com/oruviyex18/AndMTProto/x.apk")
        refused("https://github.com:8443/oruviyex18/AndMTProto/x.apk")
        refused("https://github.com/someone/AndMTProto/releases/x.apk")
        refused("https://github.com/oruviyex18/AndMTProto/../../someone/app/x.apk")
        refused("javascript:alert(1)")
        refused("https://github.com/oruviyex18/AndMTProto/%2e%2e/%2E%2E/someone/app/x.apk")
    }
}
