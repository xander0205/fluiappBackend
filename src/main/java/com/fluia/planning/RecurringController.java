package com.fluia.planning;

import com.fluia.ledger.TxnService;
import com.fluia.shared.Access;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/households/{hid}/recurring")
class RecurringController {
    private final Access access;
    private final RecurringService service;

    RecurringController(Access access, RecurringService service) { this.access = access; this.service = service; }

    @GetMapping List<RecurringService.Item> list(@PathVariable UUID hid) { return service.list(access.view(hid)); }
    @PostMapping @ResponseStatus(HttpStatus.CREATED) UUID create(@PathVariable UUID hid, @Valid @RequestBody RecurringService.Request r) {
        Member m = access.edit(hid);
        UUID id = service.create(m, r);
        service.postDue(m); // si se cobra hoy, queda registrado de una vez
        return id;
    }
    @PutMapping("/{id}") void update(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody RecurringService.Request r) {
        Member m = access.edit(hid);
        service.update(m, id, r);
        service.postDue(m);
    }
    @DeleteMapping("/{id}") void remove(@PathVariable UUID hid, @PathVariable UUID id) { service.remove(access.edit(hid), id); }

    @GetMapping("/due") List<RecurringService.Due> due(@PathVariable UUID hid, @RequestParam(defaultValue = "45") int days) {
        Member m = access.view(hid);
        return service.dues(m, m.today().plusDays(Math.clamp(days, 0, 366)));
    }

    @PostMapping("/{id}/occurrences/{date}/confirm") TxnService.Result confirm(@PathVariable UUID hid, @PathVariable UUID id, @PathVariable LocalDate date, @Valid @RequestBody RecurringService.Confirm r) { return service.confirm(access.edit(hid), id, date, r); }
    @PostMapping("/{id}/occurrences/{date}/skip") void skip(@PathVariable UUID hid, @PathVariable UUID id, @PathVariable LocalDate date) { service.skip(access.edit(hid), id, date); }
}
