package com.knowledge.collector;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * CORS configuration for the bookmarklet endpoint.
 *
 * The bookmarklet runs inside third-party pages (douban.com, zhihu.com, etc.)
 * and needs to POST to http://localhost:8080/import-page.
 * Browsers treat this as cross-origin and send an OPTIONS preflight first.
 * Without this config Spring rejects the preflight and the bookmarklet silently fails.
 *
 * allowedOrigins("*") is safe here because:
 *   1. The server is localhost-only; it is never exposed to the internet.
 *   2. We want to accept imports from any site the user happens to be browsing.
 */
@Configuration
public class CorsConfig {

    @Bean
    public WebMvcConfigurer corsConfigurer() {
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/import-page")
                        .allowedOriginPatterns("*")
                        .allowedMethods("POST", "OPTIONS")
                        .allowedHeaders("*")
                        .maxAge(3600);
            }
        };
    }
}
