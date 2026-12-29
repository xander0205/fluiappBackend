package com.fluia.auth;

import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.FluiaProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.time.ZoneId;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
class AuthController {
    static final String COOKIE = "FLUIA_SESSION";

    record Register(@NotBlank @Email(message = "Escribe un correo válido") @Size(max = 254) String email,
                    @NotBlank @Size(max = 200) String password, @NotBlank(message = "Escribe tu nombre") @Size(max = 100) String fullName,
                    @AssertTrue(message = "Debes autorizar el tratamiento de tus datos") boolean acceptPrivacy) {}
    record Login(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 200) String password) {}
    record Forgot(@NotBlank @Email @Size(max = 254) String email) {}
    record Reset(@NotBlank @Size(max = 100) String token, @NotBlank @Size(max = 200) String password) {}
    record ChangePassword(@NotBlank @Size(max = 200) String current, @NotBlank @Size(max = 200) String password) {}
    record Profile(@NotBlank @Size(max = 100) String fullName, @Pattern(regexp = "[a-z]{2}-[A-Z]{2}") @NotBlank String locale,
                   @NotBlank String timeZone) {}
    record Me(UUID id, String email, String fullName, String currency, String locale, String timeZone, boolean mfaEnabled) {}

    private final AuthService auth;
    private final Access access;
    private final JdbcClient db;
    private final FluiaProperties props;

    AuthController(AuthService auth, Access access, JdbcClient db, FluiaProperties props) {
        this.auth = auth; this.access = access; this.db = db; this.props = props;
    }

    /** Entrega la cookie XSRF-TOKEN antes del primer formulario. */
    @GetMapping("/csrf") ResponseEntity<Void> csrf() { return ResponseEntity.noContent().build(); }

    @PostMapping("/register") ResponseEntity<Me> register(@Valid @RequestBody Register r) { return open(auth.register(r.email(), r.password(), r.fullName())); }

    @PostMapping("/login") ResponseEntity<Me> login(@Valid @RequestBody Login r) { return open(auth.login(r.email(), r.password())); }

    @PostMapping("/logout") ResponseEntity<Void> logout(HttpServletRequest request) {
        String token = SessionFilter.token(request);
        if (token != null) auth.closeSession(token);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO), renewCsrf()).build();
    }

    @PostMapping("/forgot") ResponseEntity<Void> forgot(@Valid @RequestBody Forgot r) { auth.forgot(r.email()); return ResponseEntity.accepted().build(); }

    @PostMapping("/reset") ResponseEntity<Void> reset(@Valid @RequestBody Reset r) { auth.reset(r.token(), r.password()); return ResponseEntity.noContent().build(); }

    @GetMapping("/me") Me me() { return me(access.userId()); }

    @PutMapping("/me") Me update(@Valid @RequestBody Profile p) {
        if (!ZoneId.getAvailableZoneIds().contains(p.timeZone())) throw ApiException.invalid("Zona horaria desconocida");
        db.sql("UPDATE app_user SET full_name=?, locale=?, time_zone=? WHERE id=?").params(p.fullName().trim(), p.locale(), p.timeZone(), access.userId()).update();
        return me();
    }

    @PostMapping("/password") ResponseEntity<Void> password(@Valid @RequestBody ChangePassword r, HttpServletRequest request) {
        auth.changePassword(access.userId(), r.current(), r.password(), SessionFilter.token(request));
        return ResponseEntity.noContent().build();
    }

    private ResponseEntity<Me> open(UUID userId) {
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(auth.openSession(userId), props.sessionMax()), renewCsrf()).body(me(userId));
    }

    private Me me(UUID id) {
        return db.sql("SELECT id,email,full_name,currency,locale,time_zone,mfa_enabled FROM app_user WHERE id=?").param(id).query(Me.class).single();
    }

    /** Descarta el token anterior; la siguiente respuesta entrega uno nuevo. */
    private static String renewCsrf() { return ResponseCookie.from("XSRF-TOKEN", "").path("/").maxAge(Duration.ZERO).build().toString(); }

    private String cookie(String value, Duration age) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(props.secureCookie()).sameSite("Strict").path("/api").maxAge(age).build().toString();
    }
}
