package com.kubepilot.server.f1;

import java.util.LinkedHashMap;
import java.util.Map;

import com.kubepilot.server.api.ApiResponse;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/metric-governance")
public class MetricGovernanceController {
    private final MetricCodeCatalog catalog;
    private final MappingService mappingService;
    private final TemplateService templateService;
    private final BindingService bindingService;

    public MetricGovernanceController(MetricCodeCatalog catalog, MappingService mappingService,
                                      TemplateService templateService, BindingService bindingService) {
        this.catalog = catalog;
        this.mappingService = mappingService;
        this.templateService = templateService;
        this.bindingService = bindingService;
    }

    @GetMapping("/metric-codes")
    public ApiResponse<Map<String, Object>> metricCodes(
            @RequestParam(value = "component_type", required = false) String componentType,
            @RequestParam(value = "keyword", required = false) String keyword) {
        return ApiResponse.success(catalog.query(componentType, keyword));
    }

    @GetMapping("/mappings")
    public ApiResponse<Map<String, Object>> listMappings(
            @RequestParam(value = "component_type", required = false) String componentType,
            @RequestParam(value = "status", required = false) String status) {
        return ApiResponse.success(mappingService.list(componentType, status));
    }

    @PostMapping("/mappings")
    public ApiResponse<Map<String, Object>> createMapping(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(mappingService.create(safeBody(body)));
    }

    @GetMapping("/mappings/{id}")
    public ApiResponse<Map<String, Object>> getMapping(@PathVariable("id") long id) {
        return ApiResponse.success(mappingService.get(id));
    }

    @PutMapping("/mappings/{id}")
    public ApiResponse<Map<String, Object>> updateMapping(@PathVariable("id") long id,
                                                         @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(mappingService.update(id, safeBody(body)));
    }

    @PostMapping("/mappings/{id}/publish")
    public ApiResponse<Map<String, Object>> publishMapping(@PathVariable("id") long id) {
        return ApiResponse.success(mappingService.publish(id));
    }

    @DeleteMapping("/mappings/{id}")
    public ApiResponse<Map<String, Object>> archiveMapping(@PathVariable("id") long id) {
        return ApiResponse.success(mappingService.archive(id));
    }

    @PostMapping("/mappings/test")
    public ApiResponse<Map<String, Object>> testMapping(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(mappingService.test(safeBody(body)));
    }

    @GetMapping("/templates")
    public ApiResponse<Map<String, Object>> listTemplates(
            @RequestParam(value = "component_type", required = false) String componentType,
            @RequestParam(value = "status", required = false) String status) {
        return ApiResponse.success(templateService.list(componentType, status));
    }

    @PostMapping("/templates")
    public ApiResponse<Map<String, Object>> createTemplate(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(templateService.create(safeBody(body)));
    }

    @PostMapping("/templates/preview")
    public ApiResponse<Map<String, Object>> previewTemplate(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(templateService.preview(safeBody(body)));
    }

    @PostMapping("/templates/import")
    public ApiResponse<Map<String, Object>> importTemplate(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(templateService.importTemplate(safeBody(body)));
    }

    @GetMapping("/templates/{id}")
    public ApiResponse<Map<String, Object>> getTemplate(@PathVariable("id") long id) {
        return ApiResponse.success(templateService.get(id));
    }

    @PutMapping("/templates/{id}")
    public ApiResponse<Map<String, Object>> updateTemplate(@PathVariable("id") long id,
                                                          @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(templateService.update(id, safeBody(body)));
    }

    @PostMapping("/templates/{id}/drafts")
    public ApiResponse<Map<String, Object>> createDraft(@PathVariable("id") long id,
                                                       @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(templateService.createDraft(id, safeBody(body)));
    }

    @PostMapping("/templates/{id}/publish")
    public ApiResponse<Map<String, Object>> publishTemplate(@PathVariable("id") long id) {
        return ApiResponse.success(templateService.publish(id));
    }

    @GetMapping("/templates/{id}/preview")
    public ApiResponse<Map<String, Object>> previewTemplateById(@PathVariable("id") long id) {
        return ApiResponse.success(templateService.previewById(id));
    }

    @GetMapping("/templates/{id}/export")
    public ApiResponse<Map<String, Object>> exportTemplate(@PathVariable("id") long id) {
        return ApiResponse.success(templateService.exportTemplate(id));
    }

    @PostMapping("/templates/{id}/bind")
    public ApiResponse<Map<String, Object>> bindTemplate(@PathVariable("id") long id,
                                                        @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(bindingService.bind(id, safeBody(body)));
    }

    @GetMapping("/bindings")
    public ApiResponse<Map<String, Object>> listBindings(
            @RequestParam(value = "cluster_id", required = false) String clusterId) {
        return ApiResponse.success(bindingService.list(clusterId));
    }

    @GetMapping("/bindings/{id}/diff")
    public ApiResponse<Map<String, Object>> diffBinding(@PathVariable("id") long id) {
        return ApiResponse.success(bindingService.diff(id));
    }

    @PostMapping("/bindings/{id}/sync")
    public ApiResponse<Map<String, Object>> syncBinding(@PathVariable("id") long id,
                                                       @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(bindingService.sync(id, safeBody(body)));
    }

    @PostMapping("/bindings/{id}/rollback")
    public ApiResponse<Map<String, Object>> rollbackBinding(@PathVariable("id") long id,
                                                           @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(bindingService.rollback(id, safeBody(body)));
    }

    @PostMapping("/bindings/{id}/unbind")
    public ApiResponse<Map<String, Object>> unbindBinding(@PathVariable("id") long id) {
        return ApiResponse.success(bindingService.unbind(id));
    }

    @PostMapping("/reconcile")
    public ApiResponse<Map<String, Object>> reconcileNow() {
        return ApiResponse.success(bindingService.reconcileNow("MANUAL"));
    }

    @GetMapping("/sync-runs")
    public ApiResponse<Map<String, Object>> syncRuns(
            @RequestParam(value = "component_type", required = false) String componentType,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ApiResponse.success(bindingService.syncRuns(componentType, limit));
    }

    private Map<String, Object> safeBody(Map<String, Object> body) {
        return body == null ? new LinkedHashMap<>() : body;
    }
}
