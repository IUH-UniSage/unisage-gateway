package com.unisage.gateway.route;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import javax.crypto.SecretKey;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import okhttp3.mockwebserver.MockWebServer;

/** Shared helpers for the route integration tests (gateway in front of MockWebServer backends). */
final class RouteTestSupport {

    /** The application.yml default, which tests run with. */
    private static final String SECRET = "Unisage_Enterprise_Assistant_Authentication_Secret_Key";
    private static final SecretKey KEY = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));

    private RouteTestSupport() {
    }

    /** "http://host:port" without the trailing slash MockWebServer.url("/") has. */
    static String baseUrl(MockWebServer server) {
        String url = server.url("/").toString();
        return url.substring(0, url.length() - 1);
    }

    static String validAccessToken() {
        return Jwts.builder()
                .setSubject("user-123")
                .claim("role", "ADMIN")
                .claim("type", "access")
                .setExpiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(KEY)
                .compact();
    }
}
