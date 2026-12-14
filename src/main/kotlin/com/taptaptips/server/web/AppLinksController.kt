package com.taptaptips.server.web

import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.ClassPathResource
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Duration

/**
 * Verification files that let links open the apps instead of the browser.
 *
 *   GET /.well-known/assetlinks.json              Android App Links
 *   GET /.well-known/apple-app-site-association   iOS Universal Links
 *
 * This server answers for both taptaptips.com (password reset) and
 * tip.taptaptips.com (tip links), so these files cover both:
 *  - Android: assetlinks.json is per app, not per path — one file covers
 *    the reset-password and tip-link filters.
 *  - iOS: /reset-password* AND /t/CODE open the app. /t/CODE/... (photo,
 *    intent, complete, return) stays in the browser, so a guest who is
 *    mid-payment on the web page isn't pulled into the app by the 3-D
 *    Secure redirect.
 *
 * NOT BREAKING BY DEFAULT: until a setting below is filled in, the endpoint
 * serves whatever static file was there before
 * (classpath:static/.well-known/...), or 404 if there was none. So deploying
 * this without config changes nothing.
 *
 * Config:
 *   applinks.android.package   com.app.taptaptips
 *   applinks.android.sha256    comma-separated SHA-256 cert fingerprints, "AA:BB:..."
 *                              Play Console → App signing → App signing key
 *                              (plus any fingerprints your current file lists).
 *   applinks.ios.appIds        comma-separated "TEAMID.bundle.id", e.g.
 *                              UAZ47F5VB6.com.taptaptips.ios
 *
 * Everything under /.well-known/ is already permitAll in SecurityConfig and skipped by
 * RateLimitFilter.
 */
@RestController
class AppLinksController(
    @Value("\${applinks.android.package:com.app.taptaptips}") private val androidPackage: String,
    @Value("\${applinks.android.sha256:}") private val androidFingerprints: String,
    @Value("\${applinks.ios.appIds:}") private val iosAppIds: String
) {
    private val fingerprintRegex = Regex("^([0-9A-F]{2}:){31}[0-9A-F]{2}$")
    private val iosIdRegex = Regex("^[A-Z0-9]{10}\\.[A-Za-z0-9.-]+$")
    private val packageRegex = Regex("^[A-Za-z0-9_.]+$")

    private fun list(raw: String, valid: Regex, upper: Boolean = false) =
        raw.split(',').map { it.trim().trim('"', '\'').let { s -> if (upper) s.uppercase() else s } }
            .filter { valid.matches(it) }

    private fun json(body: String): ResponseEntity<String> = ResponseEntity.ok()
        .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePublic())
        .contentType(MediaType.APPLICATION_JSON)
        .body(body)

    /** The file that was served before this controller existed, if any. */
    private fun staticFallback(name: String): ResponseEntity<String> {
        val res = ClassPathResource("static/.well-known/$name")
        if (!res.exists()) return ResponseEntity.notFound().build()
        return json(res.inputStream.use { String(it.readAllBytes(), Charsets.UTF_8) })
    }

    @GetMapping("/.well-known/assetlinks.json")
    fun assetLinks(): ResponseEntity<String> {
        val prints = list(androidFingerprints, fingerprintRegex, upper = true)
        if (prints.isEmpty() || !packageRegex.matches(androidPackage)) return staticFallback("assetlinks.json")
        val printsJson = prints.joinToString(",") { "\"$it\"" }
        return json(
            """[{"relation":["delegate_permission/common.handle_all_urls"],""" +
            """"target":{"namespace":"android_app","package_name":"$androidPackage",""" +
            """"sha256_cert_fingerprints":[$printsJson]}}]"""
        )
    }

    @GetMapping("/.well-known/apple-app-site-association")
    fun appleAppSiteAssociation(): ResponseEntity<String> {
        val ids = list(iosAppIds, iosIdRegex)
        if (ids.isEmpty()) return staticFallback("apple-app-site-association")
        val idsJson = ids.joinToString(",") { "\"$it\"" }
        // Order matters: the exclude rule must come before the /t/* match.
        return json(
            """{"applinks":{"details":[{"appIDs":[$idsJson],"components":[""" +
            """{"/":"/reset-password*","comment":"Password reset email link"},""" +
            """{"/":"/t/*/*","exclude":true},""" +
            """{"/":"/t/*","comment":"Tip link: open the app to tip"}""" +
            """]}]}}"""
        )
    }
}