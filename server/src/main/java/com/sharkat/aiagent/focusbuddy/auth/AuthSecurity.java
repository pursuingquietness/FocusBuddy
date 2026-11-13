package com.sharkat.aiagent.focusbuddy.auth;

import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.AuthRepository;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.header.HeaderWriterFilter;

@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class AuthSecurity {
    public static final String PROFILE = "focusbuddy & (!focusbuddy-dev | prod)";
    public static final String API = "/focusbuddy/auth";

    @Bean
    @Order(1)
    @Profile(PROFILE)
    SecurityFilterChain focusBuddySecurity(HttpSecurity http, HttpSessionSecurityContextRepository contexts,
            HttpSessionCsrfTokenRepository csrfTokens, AuthRepository repository) throws Exception {
        return http.securityMatcher("/focusbuddy/**")
                .securityContext(context -> context.securityContextRepository(contexts))
                .headers(headers -> headers.withObjectPostProcessor(new ObjectPostProcessor<HeaderWriterFilter>() {
                    @Override
                    public <O extends HeaderWriterFilter> O postProcess(O filter) {
                        // Spring Security 6.4 workaround for CVE-2026-22732.
                        filter.setShouldWriteHeadersEagerly(true);
                        return filter;
                    }
                }))
                .csrf(csrf -> csrf.csrfTokenRepository(csrfTokens)
                        .ignoringRequestMatchers(API + "/wechat/scan", API + "/wechat/decision"))
                .requestCache(AbstractHttpConfigurer::disable)
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, failure) -> response.sendError(401))
                        .accessDeniedHandler((request, response, failure) -> response.sendError(403)))
                .logout(logout -> logout.logoutUrl(API + "/logout")
                        .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)))
                .addFilterAfter(new ActiveSessionFilter(repository), HeaderWriterFilter.class)
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(HttpMethod.GET, API + "/csrf").permitAll()
                        .requestMatchers(HttpMethod.POST, API + "/register", API + "/login").permitAll()
                        .requestMatchers(HttpMethod.POST, API + "/wechat/tickets", API + "/wechat/tickets/*/consume",
                                API + "/wechat/scan", API + "/wechat/decision").permitAll()
                        .requestMatchers(HttpMethod.GET, API + "/wechat/tickets/*").permitAll()
                        .requestMatchers(HttpMethod.DELETE, API + "/wechat/tickets/*").permitAll()
                        .anyRequest().authenticated())
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain fallbackSecurity(HttpSecurity http, Environment environment) throws Exception {
        return http.csrf(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(routes -> {
                    routes.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                            .requestMatchers(HttpMethod.GET, "/health").permitAll()
                            .requestMatchers(HttpMethod.HEAD, "/health").permitAll();
                    if (environment.acceptsProfiles(Profiles.of("focusbuddy-dev & !prod"))) {
                        routes.requestMatchers("/focusbuddy/**").permitAll();
                    }
                    routes.anyRequest().denyAll();
                })
                .build();
    }

    @Bean
    @Profile(PROFILE)
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    @Profile(PROFILE)
    HttpSessionSecurityContextRepository securityContexts() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    @Profile(PROFILE)
    HttpSessionCsrfTokenRepository csrfTokens() {
        return new HttpSessionCsrfTokenRepository();
    }

    @Bean
    @Profile(PROFILE)
    CurrentUserProvider authenticatedUser(AppUserRepository users) {
        return () -> users.findById(AuthSession.requirePrincipal().userId())
                .filter(user -> user.status() == UserStatus.ACTIVE)
                .orElseThrow(AuthSession::unauthorized);
    }
}
