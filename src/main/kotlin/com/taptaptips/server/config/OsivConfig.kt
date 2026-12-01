package com.taptaptips.server.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.orm.jpa.support.OpenEntityManagerInViewInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * "Open EntityManager in View" everywhere EXCEPT the endpoints that call Stripe.
 *
 * Spring Boot turns OSIV on by default for every request. With it on, the
 * first JPA query in a request takes a pooled DB connection and keeps it
 * until the response is sent, even outside any transaction. On the endpoints
 * below that meant the connection sat idle through the Stripe network call
 * (0.5–3 s), which is exactly what TipController's short-transaction rewrite
 * is meant to avoid. ~10 simultaneous tips could empty the pool.
 *
 * Declaring this bean makes Boot's own OSIV setup back off; we register the
 * same interceptor ourselves with those paths excluded. Every other endpoint
 * behaves exactly as before.
 *
 * Code on the excluded paths must not touch lazy associations outside a
 * transaction (it doesn't today: they read plain columns, eager
 * associations, or run inside TransactionTemplate blocks).
 */
@Configuration
class OsivConfig : WebMvcConfigurer {

    @Bean
    fun openEntityManagerInViewInterceptor(): OpenEntityManagerInViewInterceptor =
        OpenEntityManagerInViewInterceptor()   // finds the EntityManagerFactory itself

    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addWebRequestInterceptor(openEntityManagerInViewInterceptor())
            .excludePathPatterns(
                "/tips", "/tips/**",          // POST /tips charges the card
                "/stripe/**",                 // onboarding, customers, cards
                "/t/*/intent", "/t/*/complete" // guest tip page payments
            )
    }
}
