package no.nav.transkriberit.auth

import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest

typealias Claims = Map<String, Any?>

const val CLAIMS_ATTRIBUTE = "transkriberit.claims"

val HttpServletRequest.claims: Claims?
    @Suppress("UNCHECKED_CAST")
    get() = getAttribute(CLAIMS_ATTRIBUTE) as Claims?

/**
 * A stable, tenant-scoped owner ID, identical to the Python API's so job ownership carries over.
 * The local fallback is allowed only without authentication; malformed identities fail closed.
 */
fun ownerId(claims: Claims?, authRequired: Boolean, localOwner: String = "local"): String? {
    if (claims == null) return if (authRequired) null else localOwner
    val principal = claims["oid"].takeUnless { it == null || it == "" } ?: claims["sub"]
    if (principal !is String || principal.isEmpty()) return null
    val tenant = claims["tid"] as? String ?: ""
    return MessageDigest.getInstance("SHA-256").digest("$tenant:$principal".toByteArray())
        .joinToString("") { "%02x".format(it) }
}
