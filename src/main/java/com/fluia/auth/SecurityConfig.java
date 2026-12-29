package com.fluia.auth;

import com.fluia.shared.FluiaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
class SecurityConfig {
    @Bean
    SecurityFilterChain security(HttpSecurity http, AuthService auth, FluiaProperties props) throws Exception {
        return http
                // La sesión se valida en cada petición y Spring lo tomaría como una entrada nueva: cambiaría el token en cada
                // respuesta y rechazaría envíos simultáneos. AuthController lo renueva al entrar y al salir.
                .csrf(c -> c.spa().sessionAuthenticationStrategy((authentication, request, response) -> { }))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new SessionFilter(auth), UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(a -> {
                    // Un error interno conserva su código: como 401, la aplicación cerraría la sesión.
                    a.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ERROR).permitAll();
                    a.requestMatchers("/api/auth/csrf", "/api/auth/register", "/api/auth/login", "/api/auth/logout",
                            "/api/auth/forgot", "/api/auth/reset", "/actuator/health/**").permitAll();
                    if (props.apiDocs()) a.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll();
                    a.anyRequest().authenticated();
                })
                .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .formLogin(f -> f.disable()).httpBasic(b -> b.disable()).logout(l -> l.disable())
                .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() { return PasswordEncoderFactories.createDelegatingPasswordEncoder(); }

    /** Evita el usuario en memoria que Spring crearía por defecto. */
    @Bean
    UserDetailsService noUsers() { return name -> { throw new UsernameNotFoundException(name); }; }
}
