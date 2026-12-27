package com.fluia.auth;

import com.fluia.household.HouseholdService;
import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.FluiaProperties;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {
    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final int MAX_FAILURES = 5;

    record Credentials(UUID id, String passwordHash, OffsetDateTime lockedUntil) {}

    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final HouseholdService households;
    private final JavaMailSender mail;
    private final FluiaProperties props;
    private final Audit audit;
    private final String dummyHash;

    AuthService(JdbcClient db, PasswordEncoder encoder, HouseholdService households, JavaMailSender mail,
                FluiaProperties props, Audit audit) {
        this.db = db; this.encoder = encoder; this.households = households;
        this.mail = mail; this.props = props; this.audit = audit;
        this.dummyHash = encoder.encode("sin-usuario");
    }

    @Transactional
    public UUID register(String email, String password, String name) {
        checkPassword(password);
        UUID id;
        try {
            id = db.sql("INSERT INTO app_user (email,password_hash,full_name,privacy_accepted_at) VALUES (?,?,?,now()) RETURNING id")
                    .params(email.trim().toLowerCase(), encoder.encode(password), name.trim()).query(UUID.class).single();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("No pudimos crear la cuenta con ese correo. Si ya tienes una, inicia sesión.");
        }
        households.create(id, "Mis finanzas");
        audit.log(null, id, "USER_REGISTERED", "user", id);
        return id;
    }

    /** No es transaccional a propósito: el intento fallido debe quedar guardado aunque se responda con error. */
    public UUID login(String email, String password) {
        var found = db.sql("SELECT id,password_hash,locked_until FROM app_user WHERE lower(email)=lower(?)")
                .param(email.trim()).query(Credentials.class).optional();
        // Se verifica siempre un hash para que el tiempo de respuesta no revele si el correo existe.
        boolean matches = encoder.matches(password, found.map(Credentials::passwordHash).orElse(dummyHash));
        if (found.isPresent() && found.get().lockedUntil() != null && found.get().lockedUntil().isAfter(OffsetDateTime.now()))
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "Demasiados intentos. Espera 15 minutos o recupera tu contraseña.");
        if (found.isEmpty() || !matches) {
            found.ifPresent(u -> db.sql("""
                    UPDATE app_user SET
                      locked_until = CASE WHEN failed_logins + 1 >= :max THEN now() + interval '15 minutes' ELSE locked_until END,
                      failed_logins = CASE WHEN failed_logins + 1 >= :max THEN 0 ELSE failed_logins + 1 END
                    WHERE id = :id""").param("max", MAX_FAILURES).param("id", u.id()).update());
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Correo o contraseña incorrectos");
        }
        UUID id = found.get().id();
        db.sql("UPDATE app_user SET failed_logins=0, locked_until=NULL WHERE id=?").param(id).update();
        return id;
    }

    public String openSession(UUID userId) {
        String token = Tokens.create();
        db.sql("INSERT INTO user_session (token_hash,user_id,expires_at) VALUES (?,?,?)")
                .params(Tokens.hash(token), userId, OffsetDateTime.now().plus(props.sessionMax())).update();
        return token;
    }

    Optional<UUID> resolve(String token) {
        String hash = Tokens.hash(token);
        OffsetDateTime idle = OffsetDateTime.now().minus(props.sessionIdle());
        var user = db.sql("SELECT user_id FROM user_session WHERE token_hash=? AND expires_at>now() AND last_seen_at>?")
                .params(hash, idle).query(UUID.class).optional();
        // Se actualiza como máximo una vez por minuto para no escribir en cada petición.
        user.ifPresent(u -> db.sql("UPDATE user_session SET last_seen_at=now() WHERE token_hash=? AND last_seen_at < now() - interval '1 minute'")
                .param(hash).update());
        return user;
    }

    void closeSession(String token) { db.sql("DELETE FROM user_session WHERE token_hash=?").param(Tokens.hash(token)).update(); }

    @Transactional
    public void changePassword(UUID userId, String current, String next, String keepToken) {
        String hash = db.sql("SELECT password_hash FROM app_user WHERE id=?").param(userId).query(String.class).single();
        if (!encoder.matches(current, hash)) throw ApiException.invalid("La contraseña actual no es correcta");
        setPassword(userId, next);
        db.sql("DELETE FROM user_session WHERE user_id=? AND token_hash<>?").params(userId, Tokens.hash(keepToken)).update();
    }

    /** Responde igual exista o no el correo. */
    public void forgot(String email) {
        db.sql("SELECT id FROM app_user WHERE lower(email)=lower(?)").param(email.trim()).query(UUID.class).optional().ifPresent(id -> {
            String token = Tokens.create();
            db.sql("INSERT INTO password_reset (token_hash,user_id,expires_at) VALUES (?,?,now() + interval '30 minutes')")
                    .params(Tokens.hash(token), id).update();
            var message = new SimpleMailMessage();
            message.setFrom(props.mailFrom());
            message.setTo(email.trim());
            message.setSubject("Recupera tu contraseña de FLUIA");
            message.setText("Abre este enlace para crear una contraseña nueva. Vence en 30 minutos.\n\n"
                    + props.publicUrl() + "/restablecer#token=" + token + "\n\nSi no lo pediste, ignora este mensaje.");
            try { mail.send(message); } catch (MailException e) { log.error("No se pudo enviar el correo de recuperación", e); }
        });
    }

    @Transactional
    public void reset(String token, String password) {
        UUID id = db.sql("UPDATE password_reset SET used_at=now() WHERE token_hash=? AND used_at IS NULL AND expires_at>now() RETURNING user_id")
                .param(Tokens.hash(token)).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.invalid("El enlace venció o ya se usó. Pide uno nuevo."));
        setPassword(id, password);
        db.sql("DELETE FROM user_session WHERE user_id=?").param(id).update();
        db.sql("UPDATE password_reset SET used_at=now() WHERE user_id=? AND used_at IS NULL").param(id).update();
    }

    private void setPassword(UUID id, String password) {
        checkPassword(password);
        db.sql("UPDATE app_user SET password_hash=?, failed_logins=0, locked_until=NULL WHERE id=?").params(encoder.encode(password), id).update();
        audit.log(null, id, "PASSWORD_CHANGED", "user", id);
    }

    private static void checkPassword(String password) {
        if (password.length() < 10) throw ApiException.invalid("La contraseña debe tener al menos 10 caracteres");
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) throw ApiException.invalid("La contraseña es demasiado larga");
    }

    @Scheduled(cron = "0 17 3 * * *")
    void purge() {
        db.sql("DELETE FROM user_session WHERE expires_at < now()").update();
        db.sql("DELETE FROM password_reset WHERE expires_at < now() - interval '7 days'").update();
    }
}
