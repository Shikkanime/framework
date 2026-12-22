package fr.shikkanime.ktor.security

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Date
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

class JwtTokenServiceTest {
    private val hmacConfig = JwtConfig(
        algorithm = Algorithm.HMAC256("test-hmac-secret-key-with-at-least-32-bytes"),
        issuer = "https://auth.shikkanime.test",
        audience = "shikkanime-api",
        accessTtl = 15.minutes,
        refreshTtl = 7.days
    )

    private fun generateRsaAlgorithm(): Algorithm {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val pair = generator.generateKeyPair()
        return Algorithm.RSA256(pair.public as RSAPublicKey, pair.private as RSAPrivateKey)
    }

    @Nested
    @DisplayName("tests for JwtConfig and JwtIdentity validation")
    inner class ConfigurationValidationTests {
        @Test
        @DisplayName("should reject algorithm none per RFC 8725")
        fun `should reject algorithm none per RFC 8725`() {
            // Given / When / Then
            assertThrows<IllegalArgumentException> {
                JwtConfig(
                    algorithm = Algorithm.none(),
                    issuer = "https://auth.shikkanime.test",
                    audience = "shikkanime-api"
                )
            }
        }

        @Test
        @DisplayName("should reject blank issuer or audience")
        fun `should reject blank issuer or audience`() {
            // Given / When / Then
            assertThrows<IllegalArgumentException> {
                JwtConfig(
                    algorithm = hmacConfig.algorithm,
                    issuer = "  ",
                    audience = "shikkanime-api"
                )
            }
            assertThrows<IllegalArgumentException> {
                JwtConfig(
                    algorithm = hmacConfig.algorithm,
                    issuer = "https://auth.shikkanime.test",
                    audience = ""
                )
            }
        }

        @Test
        @DisplayName("should reject custom claims colliding with reserved claims")
        fun `should reject custom claims colliding with reserved claims`() {
            // Given / When / Then
            assertThrows<IllegalArgumentException> {
                JwtIdentity(
                    subject = "user-1",
                    claims = mapOf("token_type" to "access")
                )
            }
            assertThrows<IllegalArgumentException> {
                JwtIdentity(
                    subject = "user-1",
                    claims = mapOf("roles" to "ADMIN")
                )
            }
        }
    }

    @Nested
    @DisplayName("tests for JWT issuance and verification")
    inner class IssuanceAndVerificationTests {
        @Test
        @DisplayName("should issue and verify HMAC256 access token with roles scopes and custom claims")
        fun `should issue and verify HMAC256 access token with roles scopes and custom claims`() {
            // Given
            var now = 1_700_000_000_000L
            val service = JwtTokenService(hmacConfig) { now }
            val identity = JwtIdentity(
                subject = "user-42",
                roles = setOf("ADMIN", "MODERATOR"),
                scopes = setOf("anime:write", "episode:read"),
                claims = mapOf("tenant" to "fr")
            )

            // When
            val token = service.createAccessToken(identity)
            val verified = service.verifyAccessToken(token)

            // Then
            assertNotNull(verified)
            assertEquals("user-42", verified!!.subject)
            assertEquals(setOf("ADMIN", "MODERATOR"), verified.roles)
            assertEquals(setOf("anime:write", "episode:read"), verified.scopes)
            assertEquals("fr", verified.claims["tenant"])
            assertNotNull(verified.tokenId)
            assertEquals(now + 15.minutes.inWholeMilliseconds, verified.expiresAt)
        }

        @Test
        @DisplayName("should issue and verify RSA256 access and refresh tokens")
        fun `should issue and verify RSA256 access and refresh tokens`() {
            // Given
            val rsaConfig = hmacConfig.copy(algorithm = generateRsaAlgorithm())
            val service = JwtTokenService(rsaConfig)
            val identity = JwtIdentity(subject = "rsa-user", roles = setOf("USER"))

            // When
            val access = service.createAccessToken(identity)
            val refresh = service.createRefreshToken(identity)

            // Then
            assertEquals("rsa-user", service.verifyAccessToken(access)?.subject)
            assertEquals("rsa-user", service.verifyRefreshToken(refresh)?.subject)
        }

        @Test
        @DisplayName("should keep access and refresh tokens mutually exclusive")
        fun `should keep access and refresh tokens mutually exclusive`() {
            // Given
            val service = JwtTokenService(hmacConfig)
            val identity = JwtIdentity(subject = "user-1")
            val access = service.createAccessToken(identity)
            val refresh = service.createRefreshToken(identity)

            // When / Then
            assertNull(service.verifyRefreshToken(access))
            assertNull(service.verifyAccessToken(refresh))
        }

        @Test
        @DisplayName("should reject expired token according to clock")
        fun `should reject expired token according to clock`() {
            // Given
            var now = 1_700_000_000_000L
            val service = JwtTokenService(hmacConfig) { now }
            val token = service.createAccessToken(JwtIdentity(subject = "user-1"))

            // When
            now += 16.minutes.inWholeMilliseconds

            // Then
            assertNull(service.verifyAccessToken(token))
        }

        @Test
        @DisplayName("should reject token signed with different key or algorithm")
        fun `should reject token signed with different key or algorithm`() {
            // Given
            val service = JwtTokenService(hmacConfig)
            val otherService = JwtTokenService(
                hmacConfig.copy(algorithm = Algorithm.HMAC256("another-secret-key-at-least-32-bytes"))
            )
            val rsaToken = JwtTokenService(hmacConfig.copy(algorithm = generateRsaAlgorithm()))
                .createAccessToken(JwtIdentity(subject = "user-1"))
            val wrongSecretToken = otherService.createAccessToken(JwtIdentity(subject = "user-1"))
            val forgedNoneToken = JWT.create()
                .withIssuer(hmacConfig.issuer)
                .withAudience(hmacConfig.audience)
                .withSubject("user-1")
                .withJWTId("jti-1")
                .withExpiresAt(Date(System.currentTimeMillis() + 60_000))
                .withClaim(JwtConfig.CLAIM_TOKEN_TYPE, JwtConfig.TOKEN_TYPE_ACCESS)
                .sign(Algorithm.none())

            // When / Then
            assertNull(service.verifyAccessToken(wrongSecretToken))
            assertNull(service.verifyAccessToken(rsaToken))
            assertNull(service.verifyAccessToken(forgedNoneToken))
            assertNull(service.verifyAccessToken("not-a-jwt"))
            assertNull(service.verifyAccessToken("   "))
        }

        @Test
        @DisplayName("should reject token with wrong issuer or audience")
        fun `should reject token with wrong issuer or audience`() {
            // Given
            val service = JwtTokenService(hmacConfig)
            val wrongIssuerToken = JwtTokenService(hmacConfig.copy(issuer = "https://other.test"))
                .createAccessToken(JwtIdentity(subject = "user-1"))
            val wrongAudienceToken = JwtTokenService(hmacConfig.copy(audience = "other-api"))
                .createAccessToken(JwtIdentity(subject = "user-1"))

            // When / Then
            assertNull(service.verifyAccessToken(wrongIssuerToken))
            assertNull(service.verifyAccessToken(wrongAudienceToken))
        }
    }
}
