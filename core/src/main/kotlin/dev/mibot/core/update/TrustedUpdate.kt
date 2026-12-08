package dev.mibot.core.update

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.security.PublicKey
import java.security.Signature

/** Offline updater foundation. No installer, root shell, channel credential or automatic promotion. */
data class UpdateManifest internal constructor(val sourceCommit: String, val versionCode: Long, val buildId: String,
    val apkSha256: String, val signerSha256: String, val apkBytes: Long, val minSdk: Int, val dataSchema: Int,
    val channel: String = "staging", val expiresAt: Long? = null)
class VerifiedUpdate internal constructor(val manifest: UpdateManifest)

object UpdateManifestVerifier {
    /** Trust anchor is explicitly provisioned once; never derived from the downloaded manifest. */
    fun verify(bytes: ByteArray, signature: ByteArray, pinnedKey: PublicKey,
        channel: String = "staging", nowSeconds: Long = System.currentTimeMillis() / 1000): VerifiedUpdate {
        require(channel in setOf("staging", "stable"))
        require(bytes.size in 1..8192 && signature.size in 128..512 && pinnedKey.algorithm == "RSA")
        require(Signature.getInstance("SHA256withRSA").run { initVerify(pinnedKey); update(bytes); verify(signature) }) { "SIGNATURE_INVALID" }
        val values = linkedMapOf<String, String>()
        val numbers = setOf("versionCode", "apkBytes", "minSdk", "dataSchema", "issuedAt", "expiresAt")
        JsonReader(StringReader(bytes.toString(Charsets.UTF_8))).use { reader ->
            reader.strictness = Strictness.STRICT
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                require(name !in values) { "DUPLICATE_FIELD" }
                require(reader.peek() == if (name in numbers) JsonToken.NUMBER else JsonToken.STRING)
                values[name] = reader.nextString()
            }
            reader.endObject(); require(reader.peek() == JsonToken.END_DOCUMENT)
        }
        val fields = setOf("package", "channel", "branch", "sourceCommit", "versionCode", "buildId", "apkSha256", "signerSha256", "apkBytes", "minSdk", "dataSchema")
        require(values.keys == fields + if(channel == "stable") setOf("level", "issuedAt", "expiresAt") else emptySet())
        require(values["package"] == "dev.mibot.runtime" && values["channel"] == channel && values["branch"] == "main") { "UNTRUSTED_CHANNEL" }
        fun number(name: String) = values.getValue(name).toBigDecimal().longValueExact()
        val expiry = if(channel == "stable") number("expiresAt") else null
        if(expiry != null) {
            val issued = number("issuedAt")
            require(values["level"] == "leader-reviewed" && issued in 1..nowSeconds &&
                expiry > nowSeconds && expiry - issued in 1..604800) { "EXPIRED_OR_NOT_PROMOTED" }
        }
        val sha = values.getValue("sourceCommit"); val hash = values.getValue("apkSha256"); val signer = values.getValue("signerSha256")
        require(sha.matches(Regex("[0-9a-f]{40}")) && hash.matches(Regex("[0-9a-f]{64}")) && signer.matches(Regex("[0-9a-f]{64}")))
        val version = number("versionCode"); val size = number("apkBytes"); val sdk = number("minSdk"); val schema = number("dataSchema")
        require(version in 1..Int.MAX_VALUE && size in 1..150_000_000 && sdk in 28..100 && schema in 1..100)
        val build = values.getValue("buildId"); require(build.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        return VerifiedUpdate(UpdateManifest(sha, version, build, hash, signer, size, sdk.toInt(), schema.toInt(), channel, expiry))
    }
}
data class InstalledUpdateState(val versionCode: Long, val signerSha256: String, val sdk: Int,
    val supportedDataSchema: Int, val freeBytes: Long, val batteryPercent: Int?, val temperatureC: Double?,
    val foregroundTaskActive: Boolean, val stopConfirmed: Boolean, val leaseRevoked: Boolean)
data class UpdateLedger(val highestSeenVersion: Long, val blockedVersions: Set<Long> = emptySet(), val lastKnownGoodVersion: Long? = null)
data class UpdatePlan(val phase: String, val reason: String)

/** Separate download eligibility from install eligibility; never treats Artifact/debug/main-push as promotion. */
object TrustedUpdatePlanner {
    fun evaluate(update: VerifiedUpdate, installed: InstalledUpdateState, ledger: UpdateLedger, apkVerified: Boolean): UpdatePlan {
        val m = update.manifest
        fun reject(reason: String) = UpdatePlan("REJECTED", reason)
        if (m.versionCode in ledger.blockedVersions) return reject("VERSION_FROZEN")
        if (m.versionCode <= installed.versionCode || m.versionCode < ledger.highestSeenVersion) return reject("REPLAY_OR_DOWNGRADE")
        if (m.signerSha256 != installed.signerSha256) return reject("SIGNER_MISMATCH_PRESERVE_DATA")
        if (m.minSdk > installed.sdk || m.dataSchema != installed.supportedDataSchema) return reject("INCOMPATIBLE")
        if (installed.freeBytes < m.apkBytes * 3) return UpdatePlan("PAUSED", "SPACE_LOW")
        if (!apkVerified) return UpdatePlan("DOWNLOAD_ALLOWED", "VERIFY_APK_HASH_SIZE_AND_ANDROID_SIGNER_BEFORE_INSTALL")
        if (installed.batteryPercent == null || installed.batteryPercent < 30 || installed.temperatureC == null ||
            !installed.temperatureC.isFinite() || installed.temperatureC >= 42) return UpdatePlan("PAUSED", "POWER_OR_THERMAL_UNKNOWN_UNSAFE")
        if (installed.foregroundTaskActive || !installed.stopConfirmed || !installed.leaseRevoked) return UpdatePlan("PAUSED", "STOP_LEASE_REQUIRED")
        return UpdatePlan("INSTALL_ELIGIBLE_NOT_EXECUTED", "INDEPENDENT_AGENT_AND_VERIFIED_RESTRICTED_BRIDGE_REQUIRED")
    }
    fun afterUnhealthyVersion(ledger: UpdateLedger, failedVersion: Long): UpdateLedger =
        ledger.copy(highestSeenVersion = maxOf(ledger.highestSeenVersion, failedVersion), blockedVersions = ledger.blockedVersions + failedVersion)
}
