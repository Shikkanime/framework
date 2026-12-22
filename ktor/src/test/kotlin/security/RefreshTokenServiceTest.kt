package fr.shikkanime.ktor.security

import com.auth0.jwt.algorithms.Algorithm
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

class RefreshTokenServiceTest {
    private class SpyRefreshTokenStore : RefreshTokenStore {
        private val delegate = InMemoryRefreshTokenStore()
        val storedRecords = mutableListOf<RefreshTokenRecord>()

        override suspend fun store(record: RefreshTokenRecord) {
            storedRecords.add(record)
            delegate.store(record)
        }

        override suspend fun consume(tokenHash: String, nowMillis: Long): RefreshTokenRecord? =
            delegate.consume(tokenHash, nowMillis)

        override suspend fun findFamilyId(tokenHash: String): String? =
            delegate.findFamilyId(tokenHash)

        override suspend fun revokeFamily(familyId: String) {
            delegate.revokeFamily(familyId)
        }

        override suspend fun revokeAllForSubject(subject: String) {
            delegate.revokeAllForSubject(subject)
        }
    }

    private fun createConfig(): JwtConfig =
        JwtConfig(
            algorithm = Algorithm.HMAC256("refresh-token-test-secret-key-at-least-32-bytes"),
            issuer = "https://auth.shikkanime.test",
            audience = "shikkanime-api",
            accessTtl = 10.minutes,
            refreshTtl = 30.days
        )

    private fun sha256Hex(raw: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Nested
    @DisplayName("tests for refresh token storage and rotation")
    inner class RotationTests {
        @Test
        @DisplayName("should store only SHA-256 digest and rotate into new token pair")
        suspend fun `should store only SHA-256 digest and rotate into new token pair`() {
            // Given
            var now = 1_700_000_000_000L
            val tokenService = JwtTokenService(createConfig()) { now }
            val store = SpyRefreshTokenStore()
            val refreshService = RefreshTokenService(tokenService, store) { now }
            val identity = JwtIdentity(
                subject = "user-7",
                roles = setOf("ADMIN"),
                scopes = setOf("read"),
                claims = mapOf("locale" to "fr")
            )

            // When
            val initial = refreshService.issueTokenPair(identity)
            now += 1_000L
            val rotated = refreshService.rotate(initial.refreshToken)

            // Then
            assertNotNull(rotated)
            assertNotEquals(initial.refreshToken, rotated!!.refreshToken)
            assertNotEquals(initial.accessToken, rotated.accessToken)

            assertEquals(2, store.storedRecords.size)
            assertFalse(store.storedRecords.any { it.tokenHash == initial.refreshToken })
            assertEquals(sha256Hex(initial.refreshToken), store.storedRecords[0].tokenHash)
            assertEquals(sha256Hex(rotated.refreshToken), store.storedRecords[1].tokenHash)
            assertEquals(store.storedRecords[0].familyId, store.storedRecords[1].familyId)

            val verifiedAccess = tokenService.verifyAccessToken(rotated.accessToken)
            assertNotNull(verifiedAccess)
            assertEquals("user-7", verifiedAccess!!.subject)
            assertEquals(setOf("ADMIN"), verifiedAccess.roles)
            assertEquals(setOf("read"), verifiedAccess.scopes)
            assertEquals("fr", verifiedAccess.claims["locale"])
        }

        @Test
        @DisplayName("should revoke entire token family on refresh token reuse per RFC 9700")
        suspend fun `should revoke entire token family on refresh token reuse per RFC 9700`() {
            // Given
            var now = 1_700_000_000_000L
            val tokenService = JwtTokenService(createConfig()) { now }
            val refreshService = RefreshTokenService(tokenService, InMemoryRefreshTokenStore()) { now }
            val initial = refreshService.issueTokenPair(JwtIdentity(subject = "user-9"))

            now += 1_000L
            val legitimateNext = refreshService.rotate(initial.refreshToken)!!

            // When: attacker replays already-consumed initial refresh token
            now += 1_000L
            val replayAttempt = refreshService.rotate(initial.refreshToken)

            // Then: replay fails AND legitimate successor is also revoked
            assertNull(replayAttempt)
            assertNull(refreshService.rotate(legitimateNext.refreshToken))
        }

        @Test
        @DisplayName("should reject expired unknown or access tokens during rotation")
        suspend fun `should reject expired unknown or access tokens during rotation`() {
            // Given
            var now = 1_700_000_000_000L
            val tokenService = JwtTokenService(createConfig()) { now }
            val refreshService = RefreshTokenService(tokenService, InMemoryRefreshTokenStore()) { now }
            val pair = refreshService.issueTokenPair(JwtIdentity(subject = "user-1"))

            // When / Then: access token or unknown token cannot rotate
            assertNull(refreshService.rotate(pair.accessToken))
            assertNull(refreshService.rotate("tampered.token.value"))

            // When: refresh token expires
            now += 31.days.inWholeMilliseconds

            // Then
            assertNull(refreshService.rotate(pair.refreshToken))
        }

        @Test
        @DisplayName("should revoke single family and all families for a subject")
        suspend fun `should revoke single family and all families for a subject`() {
            // Given
            val now = 1_700_000_000_000L
            val tokenService = JwtTokenService(createConfig()) { now }
            val refreshService = RefreshTokenService(tokenService, InMemoryRefreshTokenStore()) { now }
            val sessionA = refreshService.issueTokenPair(JwtIdentity(subject = "user-1"))
            val sessionB = refreshService.issueTokenPair(JwtIdentity(subject = "user-1"))
            val otherUser = refreshService.issueTokenPair(JwtIdentity(subject = "user-2"))

            // When: revoke only sessionA
            refreshService.revoke(sessionA.refreshToken)

            // Then: sessionA is invalid, sessionB and otherUser remain valid
            assertNull(refreshService.rotate(sessionA.refreshToken))
            val rotatedB = refreshService.rotate(sessionB.refreshToken)
            assertNotNull(rotatedB)

            // When: revoke all sessions for user-1
            refreshService.revokeAll("user-1")

            // Then: user-1's sessionB is invalidated while user-2 remains unaffected
            assertNull(refreshService.rotate(rotatedB!!.refreshToken))
            assertNotNull(refreshService.rotate(otherUser.refreshToken))
        }
    }
}
