package com.fluia.shared;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

/** Persona autenticada actuando dentro de un hogar. */
public record Member(UUID householdId, UUID userId, Role role, String timeZone) {
    public enum Role { VIEWER, MEMBER, ADMIN, OWNER }

    public LocalDate today() { return LocalDate.now(ZoneId.of(timeZone)); }
}
