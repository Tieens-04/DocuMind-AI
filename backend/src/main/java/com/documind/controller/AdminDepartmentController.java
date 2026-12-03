package com.documind.controller;

import com.documind.controller.dto.PageResponse;
import com.documind.controller.dto.admin.AdminDepartmentResponse;
import com.documind.controller.dto.admin.CreateDepartmentRequest;
import com.documind.controller.dto.admin.UpdateDepartmentRequest;
import com.documind.infrastructure.security.CustomUserDetails;
import com.documind.service.admin.AdminDepartmentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;
import java.util.UUID;

/**
 * Administrative REST endpoints for enterprise department CRUD (strictly {@code SYSTEM_ADMIN}).
 */
@RestController
@RequestMapping("/api/v1/admin/departments")
@PreAuthorize("hasRole('SYSTEM_ADMIN')")
@Tag(name = "Admin Departments", description = "Department CRUD management restricted to SYSTEM_ADMIN")
public class AdminDepartmentController {

    private final AdminDepartmentService adminDepartmentService;

    public AdminDepartmentController(AdminDepartmentService adminDepartmentService) {
        this.adminDepartmentService = Objects.requireNonNull(
            adminDepartmentService,
            "adminDepartmentService must not be null"
        );
    }

    @PostMapping
    @Operation(summary = "Create department", description = "Creates a new department with a unique normalized code")
    @ApiResponse(responseCode = "201", description = "Department created")
    public ResponseEntity<AdminDepartmentResponse> createDepartment(
        @Valid @RequestBody CreateDepartmentRequest request,
        @Parameter(hidden = true) @AuthenticationPrincipal CustomUserDetails principal
    ) {
        AdminDepartmentResponse created = adminDepartmentService.createDepartment(request, CustomUserDetails.requireUserId(principal));
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping
    @Operation(summary = "List departments", description = "Returns paginated departments with optional keyword search")
    public PageResponse<AdminDepartmentResponse> listDepartments(
        @Parameter(description = "Case-insensitive search keyword across department code and name", example = "HR") @RequestParam(name = "q", required = false) String query,
        @Parameter(description = "Zero-based page index", example = "0") @RequestParam(name = "page", defaultValue = "0") int page,
        @Parameter(description = "Page size (1..100)", example = "20") @RequestParam(name = "size", defaultValue = "20") int size,
        @Parameter(hidden = true) @AuthenticationPrincipal CustomUserDetails principal
    ) {
        return adminDepartmentService.listDepartments(query, page, size, CustomUserDetails.requireUserId(principal));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get department by ID", description = "Returns metadata and cache version for a single department")
    public AdminDepartmentResponse getDepartment(
        @Parameter(description = "Department UUID") @PathVariable("id") UUID id,
        @Parameter(hidden = true) @AuthenticationPrincipal CustomUserDetails principal
    ) {
        return adminDepartmentService.getDepartment(id, CustomUserDetails.requireUserId(principal));
    }

    @PatchMapping("/{id}")
    @Operation(summary = "Update department", description = "Partially updates department code, name, or description")
    public AdminDepartmentResponse updateDepartment(
        @Parameter(description = "Department UUID") @PathVariable("id") UUID id,
        @Valid @RequestBody UpdateDepartmentRequest request,
        @Parameter(hidden = true) @AuthenticationPrincipal CustomUserDetails principal
    ) {
        return adminDepartmentService.updateDepartment(id, request, CustomUserDetails.requireUserId(principal));
    }

    @DeleteMapping("/{id}")
    @Operation(
        summary = "Delete unused department",
        description = "Hard-deletes a department only when zero users and zero documents reference it; otherwise returns 409"
    )
    @ApiResponse(responseCode = "204", description = "Unused department deleted")
    public ResponseEntity<Void> deleteDepartment(
        @Parameter(description = "Department UUID") @PathVariable("id") UUID id,
        @Parameter(hidden = true) @AuthenticationPrincipal CustomUserDetails principal
    ) {
        adminDepartmentService.deleteDepartment(id, CustomUserDetails.requireUserId(principal));
        return ResponseEntity.noContent().build();
    }
}
