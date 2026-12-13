package com.taptaptips.server.web

import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Duration

/**
 * Verification files that let tip links open the app instead of the browser.
 *
 *   GET /.well-known/assetlinks.json              Android App Links
 *   GET /.well-known/apple-app-site-association   iOS Universal Links
 *
 * They must be served from the SAME host as the tip links
 * (tip.taptaptips.com), over HTTPS, with no redirect, as application/json.
 * /.well-known/** is already permitAll in SecurityConfig and skipped by
 * RateLimitFilter.
 *
 * Only /t/CODE opens the app. /t/CODE/... (photo, intent, complete, return)
 * stays in the browser, so a guest who is mid-payment on the web page
 * isn't pulled into the app by the 3-D Secure redirect.
 *
 * Config:
 *   applinks.android.package   com.app.taptaptips
 *   applinks.android.sha256    comma-separated SHA-256 cert fingerprints, "AA:BB:..."
 *                              Use the Play App Signing key from Play Console →
 *                              Setup → App signing (NOT just your upload key).
 *                              Add the debug key too if you want links to work
 *                              on debug builds.
 *   applinks.ios.appIds        comma-separated "TEAMID.bundle.id" (optional)
 *
 * Until a fingerprint / app id is set, the matching file returns 404, so a
 * half-configured deploy never publishes a broken file.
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

    @GetMapping("/.well-known/assetlinks.json")
    fun assetLinks(): ResponseEntity<String> {
        val prints = list(androidFingerprints, fingerprintRegex, upper = true)
        if (prints.isEmpty() || !packageRegex.matches(androidPackage)) return ResponseEntity.notFound().build()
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
        if (ids.isEmpty()) return ResponseEntity.notFound().build()
        val idsJson = ids.joinToString(",") { "\"$it\"" }
        // Order matters: the exclude rule must come before the match rule.
        return json(
            """{"applinks":{"details":[{"appIDs":[$idsJson],"components":[""" +
            """{"/":"/t/*/*","exclude":true},""" +
            """{"/":"/t/*","comment":"Tip link: open the app to tip"}""" +
            """]}]}}"""
        )
    }
}
