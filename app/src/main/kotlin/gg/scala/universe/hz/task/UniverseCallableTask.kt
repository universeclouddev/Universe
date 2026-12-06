package gg.scala.universe.hz.task

import gg.scala.universe.app.UniverseApplication
import gg.scala.universe.config.UniverseMainConfiguration
import gg.scala.universe.console.LogLevel
import gg.scala.universe.console.log
import java.io.Serializable
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Hazelcast task envelope carrying a Gson-serialized [gg.scala.universe.task.Task] payload.
 *
 * Instances must be created through [signed], which stamps the payload with an
 * issue timestamp, a random nonce and an HMAC-SHA256 MAC computed with the
 * cluster secret. The receiving node verifies the MAC, rejects stale envelopes
 * and refuses replayed nonces before routing the task.
 *
 * All fields are Java-serializable so Hazelcast can transport the callable.
 */
class UniverseCallableTask private constructor(
    private val payload: String,
    private val issuedAt: Long,
    private val nonce: String,
    private val mac: String
) : Callable<String>, Serializable {

    override fun call(): String {
        val rejection = verify()
        if (rejection != null) {
            log("Rejected Hazelcast task: $rejection", LogLevel.WARNING)
            return REJECTED
        }

        log("Received task payload: ${payload.take(500)}", LogLevel.DEBUG)
        val task = TaskDeserializer.deserialize(payload)
        val taskRouter = UniverseApplication.instance.injector.getInstance(TaskRouter::class.java)
        taskRouter.route(task)
        return "ack"
    }

    /**
     * Returns `null` when the envelope is accepted, otherwise a short rejection
     * reason that never contains secret material.
     */
    private fun verify(): String? {
        val secret = UniverseApplication.instance.injector
            .getInstance(UniverseMainConfiguration::class.java)
            .clusterSecret

        if (secret.isBlank()) {
            log(
                "Hazelcast task authentication is disabled (clusterSecret is empty). " +
                    "Accepting unauthenticated task payload.",
                LogLevel.WARNING
            )
            return null
        }

        val now = System.currentTimeMillis()
        if (issuedAt <= 0L || abs(now - issuedAt) > MAX_CLOCK_SKEW_MS) {
            return "timestamp outside the allowed 60s window"
        }

        val expectedMac = computeMac(payload, issuedAt, nonce, secret)
        if (!MessageDigest.isEqual(
                expectedMac.toByteArray(StandardCharsets.UTF_8),
                mac.toByteArray(StandardCharsets.UTF_8)
            )
        ) {
            return "signature mismatch"
        }

        if (!REPLAY_CACHE.register(nonce, now)) {
            return "replayed or stale nonce"
        }

        return null
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val REJECTED = "rejected"
        private const val MAX_CLOCK_SKEW_MS = 60_000L
        private const val NONCE_BYTES = 16
        private const val HEX = "0123456789abcdef"

        private val secureRandom = SecureRandom()
        private val REPLAY_CACHE = NonceCache(maxEntries = 10_000, ttlMs = 120_000L)

        /**
         * Creates a signed envelope for [payload] using the configured cluster secret.
         *
         * When the secret is blank the envelope is left unsigned so insecure
         * clusters (loopback or `allowInsecureCluster`) keep working.
         */
        fun signed(payload: String): UniverseCallableTask {
            val secret = UniverseApplication.instance.injector
                .getInstance(UniverseMainConfiguration::class.java)
                .clusterSecret
            val issuedAt = System.currentTimeMillis()
            val nonce = randomNonce()
            val mac = if (secret.isBlank()) "" else computeMac(payload, issuedAt, nonce, secret)
            return UniverseCallableTask(payload, issuedAt, nonce, mac)
        }

        private fun randomNonce(): String {
            val bytes = ByteArray(NONCE_BYTES)
            secureRandom.nextBytes(bytes)
            return toHex(bytes)
        }

        private fun computeMac(payload: String, issuedAt: Long, nonce: String, secret: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            mac.update(payload.toByteArray(StandardCharsets.UTF_8))
            mac.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(issuedAt).array())
            mac.update(nonce.toByteArray(StandardCharsets.UTF_8))
            return toHex(mac.doFinal())
        }

        private fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 0x0f])
            }
        }
    }
}

/**
 * Bounded, self-expiring nonce cache used to reject replayed task envelopes.
 *
 * Purges entries older than [ttlMs] on every registration and fails closed
 * when the cache is full, which can only happen with MAC-valid traffic.
 */
private class NonceCache(private val maxEntries: Int, private val ttlMs: Long) {
    private val seen = ConcurrentHashMap<String, Long>()

    fun register(nonce: String, now: Long): Boolean {
        if (nonce.isEmpty()) return false

        seen.entries.removeIf { now - it.value > ttlMs }
        if (seen.size >= maxEntries) return false

        return seen.putIfAbsent(nonce, now) == null
    }
}
