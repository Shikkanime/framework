package fr.shikkanime.ktor.security

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.UUID

/**
 * Persistence record representing one hashed refresh token inside a rotation family.
 *
 * @property tokenHash SHA-256 hex digest of the raw refresh token (never the raw token).
 * @property familyId rotation lineage identifier shared across consecutive rotations.
 * @property subject authenticated subject identifier owning this token family.
 * @property expiresAt expiration timestamp in epoch milliseconds.
 * @property usedAt epoch-millisecond timestamp when this token was consumed, or `null` if unused.
 * @property revoked whether this token or its family has been revoked.
 */
data class RefreshTokenRecord(
    val tokenHash: String,
    val familyId: String,
    val subject: String,
    val expiresAt: Long,
    val usedAt: Long? = null,
    val revoked: Boolean = false
)

/**
 * Storage SPI for refresh token rotation and reuse detection (RFC 9700).
 *
 * Consumers implement this interface over durable storage (such as Valkey or SQL) so token
 * state survives restarts and spans horizontally scaled instances. Only SHA-256 digests ever cross
 * this boundary.
 */
interface RefreshTokenStore {
    /**
     * Persists a newly issued refresh token record.
     *
     * @param record hashed refresh token metadata to store.
     */
    @Suppress("KDoc") suspend fun store(record: RefreshTokenRecord)

    /**
     * Atomically consumes the token identified by [tokenHash] at [nowMillis].
     *
     * - If the token exists, is not revoked, is not expired, and has not been used yet, marks it
     *   used (`usedAt = nowMillis`) and returns the pre-consumption record (`usedAt == null`).
     * - If the token exists and is not revoked, but was already consumed (`usedAt != null`),
     *   returns that record with non-null `usedAt` so the caller can revoke its entire family.
     * - If the token is missing, revoked, or expired, returns `null`.
     *
     * @param tokenHash SHA-256 hex digest of the presented refresh token.
     * @param nowMillis current epoch-millisecond timestamp.
     * @return the pre-consumption or already-consumed record, or `null` when invalid/revoked/expired.
     */
    suspend fun consume(tokenHash: String, nowMillis: Long): RefreshTokenRecord?

    /**
     * Looks up the family identifier associated with [tokenHash], if present.
     *
     * @param tokenHash SHA-256 hex digest of a refresh token.
     * @return the family identifier, or `null` when unknown.
     */
    suspend fun findFamilyId(tokenHash: String): String?

    /**
     * Revokes every refresh token belonging to [familyId].
     *
     * @param familyId rotation lineage identifier to invalidate.
     */
    suspend fun revokeFamily(familyId: String)

    /**
     * Revokes every refresh token belonging to [subject].
     *
     * @param subject authenticated subject identifier whose sessions should be terminated.
     */
    suspend fun revokeAllForSubject(subject: String)
}

/**
 * Thread-safe, in-memory [RefreshTokenStore] suitable for single-node deployments and tests.
 */
class InMemoryRefreshTokenStore : RefreshTokenStore {
    private val mutex = Mutex()
    private val records = LinkedHashMap<String, RefreshTokenRecord>()

    override suspend fun store(record: RefreshTokenRecord) {
        mutex.withLock {
            records[record.tokenHash] = record
        }
    }

    override suspend fun consume(tokenHash: String, nowMillis: Long): RefreshTokenRecord? =
        mutex.withLock {
            val existing = records[tokenHash] ?: return@withLock null
            if (existing.revoked || existing.expiresAt <= nowMillis)
                return@withLock null

            if (existing.usedAt != null)
                return@withLock existing

            records[tokenHash] = existing.copy(usedAt = nowMillis)
            existing
        }

    override suspend fun findFamilyId(tokenHash: String): String? =
        mutex.withLock {
            records[tokenHash]?.familyId
        }

    override suspend fun revokeFamily(familyId: String) {
        mutex.withLock {
            records.entries.forEach { entry ->
                if (entry.value.familyId == familyId)
                    entry.setValue(entry.value.copy(revoked = true))
            }
        }
    }

    override suspend fun revokeAllForSubject(subject: String) {
        mutex.withLock {
            records.entries.forEach { entry ->
                if (entry.value.subject == subject)
                    entry.setValue(entry.value.copy(revoked = true))
            }
        }
    }
}

/**
 * Coordinates JWT refresh token issuance, single-use rotation, and reuse detection (RFC 9700).
 *
 * Raw refresh tokens are never persisted: only their SHA-256 hex digests are passed to [store].
 * Presenting an already-consumed refresh token triggers immediate revocation of its entire
 * rotation family.
 *
 * @param tokenService JWT issuance and verification service.
 * @param store persistence backend tracking hashed refresh tokens and families.
 * @param clock epoch-millisecond clock source, injectable for deterministic testing.
 */
class RefreshTokenService(
    private val tokenService: JwtTokenService,
    private val store: RefreshTokenStore,
    private val clock: () -> Long = System::currentTimeMillis
) {
    /**
     * Mints an initial access/refresh [TokenPair] and registers a fresh token family.
     *
     * @param identity authenticated subject and claims.
     * @return the issued [TokenPair].
     */
    suspend fun issueTokenPair(identity: JwtIdentity): TokenPair {
        val refreshToken = tokenService.createRefreshToken(identity)
        val familyId = UUID.randomUUID()
            .toString()
        storeRefreshToken(refreshToken, familyId, identity.subject)

        return TokenPair(
            accessToken = tokenService.createAccessToken(identity),
            refreshToken = refreshToken
        )
    }

    /**
     * Exchanges a valid, unused [rawRefreshToken] for a fresh [TokenPair] in the same family.
     *
     * If [rawRefreshToken] was already consumed, the entire family is revoked and `null` is
     * returned so stolen token replays cannot survive.
     *
     * @param rawRefreshToken compact refresh token presented by the client.
     * @return a fresh [TokenPair], or `null` when verification, expiry, or rotation fails.
     */
    suspend fun rotate(rawRefreshToken: String): TokenPair? {
        val verified = tokenService.verifyRefreshToken(rawRefreshToken) ?: return null
        val tokenHash = sha256Hex(rawRefreshToken)
        val record = store.consume(tokenHash, clock()) ?: return null

        if (record.usedAt != null) {
            // RFC 9700 reuse detection: invalidate every descendant and sibling in the family.
            store.revokeFamily(record.familyId)
            return null
        }

        val identity = JwtIdentity(
            subject = verified.subject,
            roles = verified.roles,
            scopes = verified.scopes,
            claims = verified.claims
        )
        val rotatedRefreshToken = tokenService.createRefreshToken(identity)
        storeRefreshToken(rotatedRefreshToken, record.familyId, verified.subject)

        return TokenPair(
            accessToken = tokenService.createAccessToken(identity),
            refreshToken = rotatedRefreshToken
        )
    }

    /**
     * Revokes the rotation family associated with [rawRefreshToken], if present.
     *
     * @param rawRefreshToken compact refresh token to revoke.
     */
    suspend fun revoke(rawRefreshToken: String) {
        val familyId = store.findFamilyId(sha256Hex(rawRefreshToken)) ?: return
        store.revokeFamily(familyId)
    }

    /**
     * Revokes every refresh token family owned by [subject].
     *
     * @param subject authenticated subject identifier.
     */
    suspend fun revokeAll(subject: String) {
        store.revokeAllForSubject(subject)
    }

    /**
     * Persists a hashed refresh token record in [store].
     *
     * @param rawToken compact refresh token to hash and persist.
     * @param familyId lineage identifier shared by the rotation family.
     * @param subject authenticated subject owning the token.
     */
    private suspend fun storeRefreshToken(
        rawToken: String,
        familyId: String,
        subject: String
    ) {
        store.store(
            RefreshTokenRecord(
                tokenHash = sha256Hex(rawToken),
                familyId = familyId,
                subject = subject,
                expiresAt = clock() + tokenService.config.refreshTtl.inWholeMilliseconds
            )
        )
    }

    /**
     * Computes the lowercase SHA-256 hex digest of [raw].
     *
     * @param raw input string to hash.
     * @return 64-character lowercase hexadecimal SHA-256 digest.
     */
    private fun sha256Hex(raw: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
