package dev.androidfly.engine.live

import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Action
import dev.androidfly.engine.Resolution
import dev.androidfly.engine.findApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAppsTest {
    private val chrome = AppInfo("Chrome", "com.android.chrome")
    private val wechat = AppInfo("微信", "com.tencent.mm")
    private val clock = AppInfo("Clock", "com.google.android.deskclock")

    @Test fun aliasesRemainAvailableToLocalCommands() {
        assertEquals(Resolution.Ready(Action.Open(wechat)), findApp("We Chat", listOf(chrome, wechat, clock)))
    }

    @Test fun catalogIncludesAllDistinctPackagesEvenWithTheSameLabel() {
        val other = AppInfo("微信", "example.second")
        val apps = (1..200).map { AppInfo("App $it", "example.app$it") } + listOf(wechat, chrome, other)
        assertEquals(apps, availableLiveApps(apps + listOf(wechat, chrome)))
    }

    @Test fun onlyEligibleAppLabelsAreShared() {
        val invalid = listOf(
            AppInfo("AndroidFly", "dev.androidfly"),
            AppInfo("System UI", "com.android.systemui"),
            AppInfo("example.unlabelled", "example.unlabelled"),
            AppInfo("", "example.blank"),
            AppInfo("...", "example.punctuation"),
            AppInfo("Bad\nName", "example.control"),
            AppInfo("Invisible\u202eApp", "example.format"),
            AppInfo("Long".repeat(26), "example.long"),
        )
        assertEquals(listOf(clock), availableLiveApps(invalid + clock))
    }

    @Test fun manualSearchUsesPartialLabelsPackagesAndAliases() {
        for (query in listOf("", "微", "wechat", "WE CHAT", "we c", "tencent", "com.tencent.mm")) {
            assertTrue(query, matchesLiveAppSearch(wechat, query))
        }
        assertTrue(matchesLiveAppSearch(chrome, "谷歌浏览"))
        assertTrue(matchesLiveAppSearch(chrome, "android.chrome"))
        assertTrue(matchesLiveAppSearch(clock, "时钟"))
        assertFalse(matchesLiveAppSearch(wechat, "chrome"))
        assertFalse(matchesLiveAppSearch(chrome, "we chat"))
    }
}
