package com.kubepilot.server.f2.strategy;

import com.kubepilot.server.api.ApiResponse;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/monitor-strategies")
public class MonitorStrategyController {
    private final StrategyTemplateService templateService;
    private final StrategyMappingService mappingService;
    private final StrategyBindingService bindingService;
    private final PodMetricQueryService podMetricQueryService;

    public MonitorStrategyController(StrategyTemplateService templateService, StrategyMappingService mappingService,
                                     StrategyBindingService bindingService, PodMetricQueryService podMetricQueryService) {
        this.templateService = templateService;
        this.mappingService = mappingService;
        this.bindingService = bindingService;
        this.podMetricQueryService = podMetricQueryService;
    }

    @GetMapping("/templates")
    public ApiResponse<Map<String, Object>> listTemplates(@RequestParam Map<String, String> params) {
        return ApiResponse.success(templateService.listTemplates(params));
    }

    @PostMapping("/templates")
    public ApiResponse<Map<String, Object>> createTemplate(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(templateService.createTemplate(body));
    }

    @PostMapping("/templates/import")
    public ApiResponse<Map<String, Object>> importTemplate(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(templateService.importTemplate(body));
    }

    @GetMapping("/templates/{id}")
    public ApiResponse<Map<String, Object>> getTemplate(@PathVariable long id) {
        return ApiResponse.success(templateService.getTemplate(id));
    }

    @PutMapping("/templates/{id}")
    public ApiResponse<Map<String, Object>> updateTemplate(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.success(templateService.updateTemplate(id, body));
    }

    @PostMapping("/templates/{id}/drafts")
    public ApiResponse<Map<String, Object>> createDraft(@PathVariable long id,
                                                        @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(templateService.createDraft(id, body == null ? Map.of() : body));
    }

    @PostMapping("/templates/{id}/publish")
    public ApiResponse<Map<String, Object>> publishTemplate(@PathVariable long id) {
        return ApiResponse.success(templateService.publishTemplate(id));
    }

    @GetMapping("/templates/{id}/export")
    public ApiResponse<Map<String, Object>> exportTemplate(@PathVariable long id) {
        return ApiResponse.success(templateService.exportTemplate(id));
    }

    @GetMapping("/mappings")
    public ApiResponse<Map<String, Object>> listMappings(@RequestParam Map<String, String> params) {
        return ApiResponse.success(mappingService.listMappings(params));
    }

    @PostMapping("/mappings")
    public ApiResponse<Map<String, Object>> createMapping(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(mappingService.createMapping(body));
    }

    @GetMapping("/mappings/{id}")
    public ApiResponse<Map<String, Object>> getMapping(@PathVariable long id) {
        return ApiResponse.success(mappingService.getMapping(id));
    }

    @PutMapping("/mappings/{id}")
    public ApiResponse<Map<String, Object>> updateMapping(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.success(mappingService.updateMapping(id, body));
    }

    @DeleteMapping("/mappings/{id}")
    public ApiResponse<Map<String, Object>> deleteMapping(@PathVariable long id) {
        return ApiResponse.success(mappingService.deleteMapping(id));
    }

    @PostMapping("/mappings/{id}/enable")
    public ApiResponse<Map<String, Object>> enableMapping(@PathVariable long id,
                                                          @RequestBody(required = false) Map<String, Object> body) {
        boolean enabled = body == null || body.get("enabled") == null || FeatureJson.bool(body.get("enabled"), true);
        return ApiResponse.success(mappingService.setEnabled(id, enabled));
    }

    @GetMapping("/bindings")
    public ApiResponse<Map<String, Object>> listBindings(@RequestParam Map<String, String> params) {
        return ApiResponse.success(bindingService.listBindings(params));
    }

    @GetMapping("/bindings/orphans")
    public ApiResponse<Map<String, Object>> orphanBindings() {
        return ApiResponse.success(bindingService.orphanBindings());
    }

    @PostMapping("/bindings/reconcile")
    public ApiResponse<Map<String, Object>> reconcile(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(bindingService.reconcile(body == null ? Map.of() : body));
    }

    @PostMapping("/bindings/upgrade")
    public ApiResponse<Map<String, Object>> upgrade(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(bindingService.upgradeBindings(body == null ? Map.of() : body));
    }

    @GetMapping("/bindings/{id}")
    public ApiResponse<Map<String, Object>> getBinding(@PathVariable long id) {
        return ApiResponse.success(bindingService.getBinding(id));
    }

    @PostMapping("/bindings/{id}/sync")
    public ApiResponse<Map<String, Object>> syncBinding(@PathVariable long id) {
        return ApiResponse.success(bindingService.syncBinding(id));
    }

    @PostMapping("/bindings/{id}/unbind")
    public ApiResponse<Map<String, Object>> unbindBinding(@PathVariable long id) {
        return ApiResponse.success(bindingService.unbindBinding(id));
    }

    @GetMapping("/pod-metrics/query")
    public ApiResponse<Map<String, Object>> queryPodMetrics(@RequestParam Map<String, String> params) {
        return ApiResponse.success(podMetricQueryService.query(params));
    }
}
