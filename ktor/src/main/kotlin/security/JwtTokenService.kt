package fr.shikkanime.ktor.security

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.exceptions.JWTVerificationException
import com.auth0.jwt.interfaces.DecodedJWT
import fr.shikkanime.core.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.UUID
import kotlin.time.Duration

/**
 * Issues and verifies signed JWT access and refresh tokens.
 *
 * Security invariants (RFC 8725):
 * - The signing algorithm is pinned in [config]; tokens whose header announces a different
 *   algorithm are rejected.
 * - `iss`, `aud`, `sub`, `exp`, `jti`, and `token_type` are mandatory on every verified token.
 * - Access and refresh tokens carry distinct `token_type` values so they can never be used
 *   interchangeably.
 * - Verification failures collapse into `null` without distinguishing expired, malformed, or
 *   tampered tokens, and token values are never logged.
 *
 * @property config static signing and validation configuration.
 * @param clock epoch-millisecond clock source, injectable for deterministic testing.
 */
class JwtTokenService(
    val config: JwtConfig,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val logger = LoggerFactory.getLogger()

    private val javaClock: Clock = object : Clock() {
        override fun getZone(): ZoneId =
            ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock =
            this

        override fun instant(): Instant =
            Instant.ofEpochMilli(clock())
    }

    private val accessVerifier: JWTVerifier = buildVerifier(JwtConfig.TOKEN_TYPE_ACCESS)
    private val refreshVerifier: JWTVerifier = buildVerifier(JwtConfig.TOKEN_TYPE_REFRESH)

    /**
     * Issues a signed short-lived access token carrying [identity].
     *
     * @param identity subject, roles, scopes, and custom claims to embed.
     * @return compact signed JWT access token.
     */
    fun createAccessToken(identity: JwtIdentity): String =
        createToken(identity, JwtConfig.TOKEN_TYPE_ACCESS, config.accessTtl)

    /**
     * Issues a signed long-lived refresh token carrying [identity].
     *
     * @param identity subject, roles, scopes, and custom claims to embed.
     * @return compact signed JWT refresh token.
     */
    fun createRefreshToken(identity: JwtIdentity): String =
        createToken(identity, JwtConfig.TOKEN_TYPE_REFRESH, config.refreshTtl)

    /**
     * Verifies [rawToken] as an access token.
     *
     * @param rawToken compact JWT received from the client.
     * @return the [VerifiedJwt] claims, or `null` when verification fails for any reason.
     */
    fun verifyAccessToken(rawToken: String): VerifiedJwt? =
        verify(rawToken, accessVerifier)

    /**
     * Verifies [rawToken] as a refresh token.
     *
     * @param rawToken compact JWT received from the client.
     * @return the [VerifiedJwt] claims, or `null` when verification fails for any reason.
     */
    fun verifyRefreshToken(rawToken: String): VerifiedJwt? =
        verify(rawToken, refreshVerifier)

    /**
     * Signs a JWT with the specified [tokenType] and [ttl].
     *
     * @param identity subject, roles, scopes, and custom claims to embed.
     * @param tokenType `access` or `refresh` marker written into `token_type`.
     * @param ttl token validity window from the current clock instant.
     * @return compact signed JWT string.
     */
    private fun createToken(
        identity: JwtIdentity,
        tokenType: String,
        ttl: Duration
    ): String {
        val nowMillis = clock()
        val tokenId = UUID.randomUUID()
            .toString()
        val builder = JWT.create()
            .withIssuer(config.issuer)
            .withAudience(config.audience)
            .withSubject(identity.subject)
            .withJWTId(tokenId)
            .withIssuedAt(Date(nowMillis))
            .withExpiresAt(Date(nowMillis + ttl.inWholeMilliseconds))
            .withClaim(JwtConfig.CLAIM_TOKEN_TYPE, tokenType)
            .withClaim(JwtConfig.CLAIM_ROLES, identity.roles.toList())
            .withClaim(JwtConfig.CLAIM_SCOPES, identity.scopes.toList())

        identity.claims
            .forEach { (name, value) -> builder.withClaim(name, value) }

        return builder.sign(config.algorithm)
    }

    /**
     * Verifies [rawToken] against [verifier] and collapses any error into `null`.
     *
     * @param rawToken compact JWT string received from the caller.
     * @param verifier pinned verifier configured for the expected token type.
     * @return the verified token claims, or `null` when invalid.
     */
    private fun verify(rawToken: String, verifier: JWTVerifier): VerifiedJwt? {
        if (rawToken.isBlank())
            return null

        return try {
            val decoded = verifier.verify(rawToken)
            if (decoded.algorithm != config.algorithm.name) {
                logger.warning("JWT rejected: algorithm mismatch")
                return null
            }

            val subject = decoded.subject?.takeIf(String::isNotBlank) ?: return null
            decoded.toVerifiedJwt(subject)
        } catch (_: JWTVerificationException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    /**
     * Builds a pinned `JWTVerifier` enforcing [expectedTokenType] and `config.algorithm`.
     *
     * @param expectedTokenType required `token_type` claim (`access` or `refresh`).
     * @return configured `JWTVerifier` backed by [javaClock].
     */
    private fun buildVerifier(expectedTokenType: String): JWTVerifier {
        val verification = JWT.require(config.algorithm)
            .withIssuer(config.issuer)
            .withAudience(config.audience)
            .withClaimPresence("sub")
            .withClaimPresence("exp")
            .withClaimPresence("jti")
            .withClaim(JwtConfig.CLAIM_TOKEN_TYPE, expectedTokenType)
            .acceptLeeway(config.leewaySeconds)

        return (verification as? JWTVerifier.BaseVerification)?.build(javaClock)
            ?: verification.build()
    }

    /**
     * Maps a verified [DecodedJWT] into a library-independent [VerifiedJwt].
     *
     * @param subject verified non-blank `sub` claim.
     * @return mapped [VerifiedJwt] instance.
     */
    private fun DecodedJWT.toVerifiedJwt(subject: String): VerifiedJwt {
        val roles = getClaim(JwtConfig.CLAIM_ROLES)
            .asList(String::class.java)
            ?.toSet()
            ?: emptySet()
        val scopes = getClaim(JwtConfig.CLAIM_SCOPES)
            .asList(String::class.java)
            ?.toSet()
            ?: emptySet()
        val customClaims = claims.keys
            .filter { it !in JwtConfig.RESERVED_CLAIMS }
            .mapNotNull { key ->
                val value = getClaim(key)
                    .asString()
                    ?: return@mapNotNull null
                key to value
            }
            .toMap()

        return VerifiedJwt(
            subject = subject,
            roles = roles,
            scopes = scopes,
            claims = customClaims,
            tokenId = id,
            issuedAt = issuedAt?.time,
            expiresAt = expiresAt.time
        )
    }
}
