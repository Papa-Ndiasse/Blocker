package com.blocker.app.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Live remote configuration fetched from `blocker_remote_config.json` on GitHub (`Papa-Ndiasse/Blocker`),
 * allowing policy adjustments, unblocking quarantined apps/sites, adding immune/blocked apps or domains,
 * and toggling progressive lockout or Settings anti-tamper WITHOUT recompiling or reinstalling the APK.
 */
data class RemoteConfig(
    val schemaVersion: Int = 1,
    val updatedAt: String = "",
    val enableProgressiveLockout: Boolean = false,
    val enableWeeklyQuarantine: Boolean = true,
    val weeklyQuarantineLimit: Int = 10,
    val enableSettingsAntiTamper: Boolean = true,
    val lockRedditEntirely: Boolean = false,
    val lockXEntirely: Boolean = false,
    val extraImmunePackages: Set<String> = emptySet(),
    val extraImmuneDomains: Set<String> = emptySet(),
    val forceBlockPackages: Set<String> = emptySet(),
    val forceBlockDomains: Set<String> = emptySet(),
    val unblockGrantsMs: Map<String, Long> = emptyMap()
) {
    fun isDomainRemotelyImmune(rawHostOrUrl: String?): Boolean {
        if (extraImmuneDomains.isEmpty() || rawHostOrUrl.isNullOrBlank()) return false
        val host = extractCleanHost(rawHostOrUrl) ?: return false
        return extraImmuneDomains.any { immune ->
            host == immune || host.endsWith(".$immune")
        }
    }

    fun isDomainRemotelyForceBlocked(rawHostOrUrl: String?): String? {
        if (forceBlockDomains.isEmpty() || rawHostOrUrl.isNullOrBlank()) return null
        val host = extractCleanHost(rawHostOrUrl) ?: return null
        return forceBlockDomains.firstOrNull { blocked ->
            host == blocked || host.endsWith(".$blocked")
        }
    }

    companion object {
        val DEFAULT = RemoteConfig()

        fun parseJson(rawJson: String?): RemoteConfig? {
            if (rawJson.isNullOrBlank()) return null
            return try {
                val root = JSONObject(rawJson)
                RemoteConfig(
                    schemaVersion = root.optInt("schemaVersion", 1),
                    updatedAt = root.optString("updatedAt", "").trim(),
                    enableProgressiveLockout = root.optBoolean("enableProgressiveLockout", false),
                    enableWeeklyQuarantine = root.optBoolean("enableWeeklyQuarantine", true),
                    weeklyQuarantineLimit = root.optInt("weeklyQuarantineLimit", 10).coerceIn(1, 500),
                    enableSettingsAntiTamper = root.optBoolean("enableSettingsAntiTamper", true),
                    lockRedditEntirely = root.optBoolean("lockRedditEntirely", false),
                    lockXEntirely = root.optBoolean("lockXEntirely", false),
                    extraImmunePackages = parseStringSet(root.optJSONArray("extraImmunePackages")),
                    extraImmuneDomains = parseDomainSet(root.optJSONArray("extraImmuneDomains")),
                    forceBlockPackages = parseStringSet(root.optJSONArray("forceBlockPackages")),
                    forceBlockDomains = parseDomainSet(root.optJSONArray("forceBlockDomains")),
                    unblockGrantsMs = parseGrantsMap(root.optJSONObject("unblockGrantsMs"))
                )
            } catch (_: Throwable) {
                null
            }
        }

        fun serialize(config: RemoteConfig): String {
            val root = JSONObject()
                .put("schemaVersion", config.schemaVersion)
                .put("updatedAt", config.updatedAt)
                .put("enableProgressiveLockout", config.enableProgressiveLockout)
                .put("enableWeeklyQuarantine", config.enableWeeklyQuarantine)
                .put("weeklyQuarantineLimit", config.weeklyQuarantineLimit)
                .put("enableSettingsAntiTamper", config.enableSettingsAntiTamper)
                .put("lockRedditEntirely", config.lockRedditEntirely)
                .put("lockXEntirely", config.lockXEntirely)
                .put("extraImmunePackages", JSONArray(config.extraImmunePackages.sorted()))
                .put("extraImmuneDomains", JSONArray(config.extraImmuneDomains.sorted()))
                .put("forceBlockPackages", JSONArray(config.forceBlockPackages.sorted()))
                .put("forceBlockDomains", JSONArray(config.forceBlockDomains.sorted()))

            val grantsObj = JSONObject()
            for ((key, ts) in config.unblockGrantsMs) {
                grantsObj.put(key, ts)
            }
            root.put("unblockGrantsMs", grantsObj)
            return root.toString()
        }

        private fun parseStringSet(arr: JSONArray?): Set<String> {
            if (arr == null) return emptySet()
            val out = LinkedHashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim().lowercase()
                if (s.isNotEmpty()) out.add(s)
            }
            return out
        }

        private fun parseDomainSet(arr: JSONArray?): Set<String> {
            if (arr == null) return emptySet()
            val out = LinkedHashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val host = extractCleanHost(arr.optString(i, ""))
                if (host != null) out.add(host)
            }
            return out
        }

        private fun parseGrantsMap(obj: JSONObject?): Map<String, Long> {
            if (obj == null) return emptyMap()
            val out = LinkedHashMap<String, Long>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next().trim().lowercase()
                val ts = obj.optLong(key, 0L)
                if (key.isNotEmpty() && ts > 0L) {
                    out[key] = ts
                }
            }
            return out
        }

        private fun extractCleanHost(raw: String): String? {
            var cleaned = raw.trim().lowercase()
            cleaned = cleaned.removePrefix("https://").removePrefix("http://")
            cleaned = cleaned.substringBefore('/').substringBefore('?').substringBefore('#')
            cleaned = cleaned.substringBefore(':')
            cleaned = cleaned.removePrefix("www.").trimEnd('.')
            if (cleaned.length < 3 || !cleaned.contains('.')) return null
            return cleaned
        }
    }
}
