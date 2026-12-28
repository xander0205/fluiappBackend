package com.fluia.ledger;

import com.fluia.shared.Access;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/households/{hid}/categories")
class CategoryController {
    record Archive(boolean archived) {}

    private final Access access;
    private final CategoryService service;

    CategoryController(Access access, CategoryService service) { this.access = access; this.service = service; }

    @GetMapping List<CategoryService.Category> list(@PathVariable UUID hid) { access.view(hid); return service.list(hid); }
    @PostMapping @ResponseStatus(HttpStatus.CREATED) UUID create(@PathVariable UUID hid, @Valid @RequestBody CategoryService.Request r) { return service.create(access.edit(hid), r); }
    @PutMapping("/{id}") void update(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody CategoryService.Change r) { service.update(access.edit(hid), id, r); }
    @PostMapping("/{id}/archive") void archive(@PathVariable UUID hid, @PathVariable UUID id, @RequestBody Archive r) { service.archive(access.edit(hid), id, r.archived()); }
    @DeleteMapping("/{id}") void delete(@PathVariable UUID hid, @PathVariable UUID id) { service.delete(access.edit(hid), id); }
}
