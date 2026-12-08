package com.bareum.server.global.config;

import java.util.List;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.bareum.server.domain.auth.config.GoogleLoginProperties;
import com.bareum.server.domain.auth.config.LoginProperties;
import com.bareum.server.domain.auth.service.LoginSessionService;
import com.bareum.server.global.security.BearerTokenFilter;
import com.bareum.server.global.security.handler.CustomAccessDeniedHandler;
import com.bareum.server.global.security.handler.CustomAuthenticationEntryPoint;
import com.bareum.server.global.security.handler.SecurityProblemWriter;

/** API 인증과 접근 권한, CORS와 CSRF 정책을 설정한다. */
@Configuration
@EnableConfigurationProperties({
	LoginProperties.class, com.bareum.server.domain.auth.config.LoginJwtProperties.class,
	com.bareum.server.domain.auth.config.TokenRenewProperties.class, GoogleLoginProperties.class
})
public class SecurityConfig {
	@Bean
	public UrlBasedCorsConfigurationSource corsConfigurationSource(LoginProperties properties) {
		var cors = new CorsConfiguration();
		cors.setAllowedOrigins(properties.allowedOrigins());
		cors.setAllowedMethods(List.of("GET", "POST", "PATCH", "PUT", "DELETE", "OPTIONS"));
		cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-CSRF-TOKEN", "Idempotency-Key"));
		cors.setExposedHeaders(List.of("Location"));
		cors.setAllowCredentials(true);
		cors.setMaxAge(600L);
		var source = new UrlBasedCorsConfigurationSource();
		source.registerCorsConfiguration("/**", cors);
		return source;
	}

	@Bean
	public CookieCsrfTokenRepository csrfTokenRepository(LoginProperties properties) {
		var repository = new CookieCsrfTokenRepository();
		repository.setHeaderName("X-CSRF-TOKEN");
		repository.setCookieCustomizer(cookie -> cookie.secure(properties.cookieSecure())
				.sameSite(properties.cookieSameSite())
				.path("/api/v1/auth"));
		return repository;
	}

	@Bean
	public SecurityFilterChain securityFilterChain(
		HttpSecurity http,
		LoginSessionService sessions,
		SecurityProblemWriter problems,
		CustomAuthenticationEntryPoint entry,
		CustomAccessDeniedHandler denied,
		UrlBasedCorsConfigurationSource cors,
		CookieCsrfTokenRepository csrfRepository
	)
			throws Exception {
		http.cors(c -> c.configurationSource(cors))
				.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.requestCache(c -> c.disable())
				.formLogin(c -> c.disable())
				.httpBasic(c -> c.disable())
				.logout(c -> c.disable())
				.csrf(
						c -> c.csrfTokenRepository(csrfRepository)
								.csrfTokenRequestHandler(
										new com.bareum.server.global.security.HeaderOnlyCsrfTokenRequestHandler())
								.ignoringRequestMatchers(
										"/api/v1/reports",
										"/api/v1/analyses",
										"/api/v1/analyses/*/retry",
										"/api/v1/analyses/*/cancel",
										"/api/v1/reports/*/source",
										"/api/v1/auth/login/email",
										"/api/v1/auth/signup",
										"/api/v1/auth/password/reset",
										"/api/v1/auth/email-verification",
										"/api/v1/auth/email-verification/code",
										"/api/v1/auth/email-verification/resend")
								.ignoringRequestMatchers(
										PathPatternRequestMatcher.pathPattern(HttpMethod.DELETE,
												"/api/v1/reports/{reportId}"),
										request -> {
											String authorization =
													request.getHeader("Authorization");
											String path = request.getServletPath();
											return authorization != null
													&& authorization.regionMatches(
															true, 0, "Bearer ", 0, 7)
													&& !path.equals(
															"/api/v1/auth/token/renew")
													&& !path.equals("/api/v1/auth/logout")
													&& !path.equals("/api/v1/auth/login/google")
													&& !path.equals("/api/v1/auth/signup/google");
										}))
				.exceptionHandling(
						c -> c.authenticationEntryPoint(entry).accessDeniedHandler(denied))
				.authorizeHttpRequests(
						c -> c.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ERROR)
								.permitAll()
								.requestMatchers(HttpMethod.PATCH, "/api/v1/auth/password/reset")
								.permitAll()
								.requestMatchers(
										HttpMethod.POST,
										"/api/v1/auth/token/renew",
										"/api/v1/auth/logout",
										"/api/v1/auth/login/google",
										"/api/v1/auth/signup/google",
										"/api/v1/auth/login/email",
										"/api/v1/auth/signup",
										"/api/v1/auth/email-verification",
										"/api/v1/auth/email-verification/code",
										"/api/v1/auth/email-verification/resend")
								.permitAll()
								.requestMatchers(
										HttpMethod.GET,
										"/health",
										"/api/v1/auth/csrf",
										"/api/v1/auth/email/availability",
										"/api/v1/terms",
										"/api/v1/auth/email-verification/deliveries/*",
										"/v3/api-docs",
										"/v3/api-docs/**",
										"/scalar",
										"/scalar/**")
								.permitAll()
								.anyRequest()
								.authenticated())
				.addFilterBefore(
						new BearerTokenFilter(sessions, problems),
						UsernamePasswordAuthenticationFilter.class);
		return http.build();
	}
}
