package com.blocker.app

import com.blocker.app.data.RemoteConfig
import com.blocker.app.guard.WeeklyQuarantineEngine
import com.blocker.app.guard.WeeklyQuarantineState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteConfigTest {

    @Test
    fun parsesValidRemoteConfigJsonAndRoundTripsCleanly() {
        val json = """
            {
              "schemaVersion": 1,
              "updatedAt": "2026-12-25T18:50:00Z",
              "enableProgressiveLockout": false,
              "enableWeeklyQuarantine": true,
              "weeklyQuarantineLimit": 12,
              "enableSettingsAntiTamper": true,
              "lockRedditEntirely": false,
              "lockXEntirely": true,
              "extraImmunePackages": ["com.example.SafeApp"],
              "extraImmuneDomains": ["https://www.MySafeSite.org/page"],
              "forceBlockPackages": ["com.bad.app"],
              "forceBlockDomains": ["badsite.net"],
              "unblockGrantsMs": {
                "app:com.reddit.frontpage": 1798300000000
              }
            }
        """.trimIndent()

        val parsed = RemoteConfig.parseJson(json)
        assertNotNull(parsed)
        assertFalse(parsed!!.enableProgressiveLockout)
        assertTrue(parsed.enableWeeklyQuarantine)
        assertEquals(12, parsed.weeklyQuarantineLimit)
        assertTrue(parsed.lockXEntirely)
        assertTrue("com.example.safeapp" in parsed.extraImmunePackages)
        assertTrue(parsed.isDomainRemotelyImmune("https://sub.mysafesite.org/foo"))
        assertEquals("badsite.net", parsed.isDomainRemotelyForceBlocked("https://www.badsite.net/video"))
        assertEquals(1798300000000L, parsed.unblockGrantsMs["app:com.reddit.frontpage"])

        val roundTripped = RemoteConfig.parseJson(RemoteConfig.serialize(parsed))
        assertEquals(parsed, roundTripped)
    }

    @Test
    fun malformedJsonReturnsNullSafely() {
        assertNull(RemoteConfig.parseJson("{not valid json"))
        assertNull(RemoteConfig.parseJson(""))
    }

    @Test
    fun remoteUnblockGrantUnlocksQuarantinedAppWithoutRecompiling() {
        var state = WeeklyQuarantineState()
        val target = WeeklyQuarantineEngine.resolveTarget("com.reddit.frontpage", null, isBrowser = false)!!
        val base = 1_700_000_000_000L
        for (i in 1..11) {
            state = WeeklyQuarantineEngine.recordBlock(state, target, "nsfw", base + i * 10_000L).newState
        }
        assertNotNull(WeeklyQuarantineEngine.findQuarantinedApp(state, "com.reddit.frontpage"))

        val quarantinedAt = state.quarantined[target.key]!!.quarantinedAtMs
        val remote = RemoteConfig(unblockGrantsMs = mapOf(target.key to quarantinedAt + 5_000L))

        assertNull(
            WeeklyQuarantineEngine.findQuarantinedApp(state, "com.reddit.frontpage", remote.unblockGrantsMs)
        )
        val cleaned = WeeklyQuarantineEngine.applyUnblockGrants(state, remote.unblockGrantsMs)
        assertTrue(cleaned.quarantined.isEmpty())
    }
}
