package com.kubepilot.server.f2.discovery;

import com.kubepilot.server.api.ApiResponse;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/service-discovery")
public class ServiceDiscoveryController {
    private final DiscoveryRuleService ruleService;
    private final DiscoveryTaskService taskService;
    private final DiscoveryCmdbService cmdbService;
    private final DiscoveryRepository repo;

    public ServiceDiscoveryController(DiscoveryRuleService ruleService, DiscoveryTaskService taskService,
                                      DiscoveryCmdbService cmdbService, DiscoveryRepository repo) {
        this.ruleService = ruleService;
        this.taskService = taskService;
        this.cmdbService = cmdbService;
        this.repo = repo;
    }

    @GetMapping("/rules")
    public ApiResponse<Map<String, Object>> listRules(@RequestParam Map<String, String> params) {
        return ApiResponse.success(ruleService.listRules(params));
    }

    @PostMapping("/rules")
    public ApiResponse<Map<String, Object>> createRule(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(ruleService.createRule(body));
    }

    @GetMapping("/rules/{id}")
    public ApiResponse<Map<String, Object>> getRule(@PathVariable long id) {
        return ApiResponse.success(ruleService.getRule(id));
    }

    @PutMapping("/rules/{id}")
    public ApiResponse<Map<String, Object>> updateRule(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.success(ruleService.updateRule(id, body));
    }

    @PostMapping("/rules/{id}/drafts")
    public ApiResponse<Map<String, Object>> createDraft(@PathVariable long id,
                                                        @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.success(ruleService.createDraft(id, body == null ? Map.of() : body));
    }

    @PostMapping("/rules/{id}/publish")
    public ApiResponse<Map<String, Object>> publishRule(@PathVariable long id) {
        return ApiResponse.success(ruleService.publishRule(id));
    }

    @PostMapping("/rules/{id}/archive")
    public ApiResponse<Map<String, Object>> archiveRule(@PathVariable long id) {
        return ApiResponse.success(ruleService.archiveRule(id));
    }

    @DeleteMapping("/rules/{id}")
    public ApiResponse<Map<String, Object>> archiveRuleByDelete(@PathVariable long id) {
        return ApiResponse.success(ruleService.archiveRule(id));
    }

    @PostMapping({"/rules/{id}/enable", "/rules/{id}/enabled"})
    public ApiResponse<Map<String, Object>> setRuleEnabled(@PathVariable long id,
                                                           @RequestBody(required = false) Map<String, Object> body) {
        boolean enabled = body == null || body.get("enabled") == null || FeatureJson.bool(body.get("enabled"), true);
        return ApiResponse.success(ruleService.setEnabled(id, enabled));
    }

    @GetMapping("/rules/{id}/export")
    public ApiResponse<Map<String, Object>> exportRule(@PathVariable long id) {
        return ApiResponse.success(ruleService.exportRule(id));
    }

    @PostMapping("/rules/import")
    public ApiResponse<Map<String, Object>> importRule(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(ruleService.importRule(body));
    }

    @PostMapping("/rules/preview")
    public ApiResponse<Map<String, Object>> previewRule(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(ruleService.preview(body));
    }

    @PostMapping("/rules/test")
    public ApiResponse<Map<String, Object>> testRule(@RequestBody Map<String, Object> body) {
        return ApiResponse.success(ruleService.testRule(body));
    }

    @GetMapping("/tasks")
    public ApiResponse<Map<String, Object>> listTasks(@RequestParam Map<String, String> params) {
        return ApiResponse.success(taskService.listTasks(params));
    }

    @PostMapping("/tasks")
    public ApiResponse<Map<String, Object>> createTask(@RequestBody(required = false) Map<String, Object> body,
                                                       @RequestHeader(value = "Idempotency-Key", required = false) String idemKey) {
        return ApiResponse.success(taskService.createTask("MANUAL", body == null ? Map.of() : body, idemKey));
    }

    @PostMapping("/scan")
    public ApiResponse<Map<String, Object>> scan(@RequestBody(required = false) Map<String, Object> body,
                                                 @RequestHeader(value = "Idempotency-Key", required = false) String idemKey) {
        return ApiResponse.success(taskService.createTask("SCAN", body == null ? Map.of() : body, idemKey));
    }

    @GetMapping("/tasks/{id}")
    public ApiResponse<Map<String, Object>> getTask(@PathVariable long id) {
        return ApiResponse.success(taskService.getTask(id));
    }

    @PostMapping("/tasks/{id}/retry")
    public ApiResponse<Map<String, Object>> retryTask(@PathVariable long id) {
        return ApiResponse.success(taskService.retryTask(id));
    }

    @GetMapping("/profiles")
    public ApiResponse<Map<String, Object>> listProfiles(@RequestParam Map<String, String> params) {
        int page = clamp(FeatureJson.integer(params.get("page"), 1), 1, 100000);
        int pageSize = clamp(FeatureJson.integer(params.get("page_size"), 20), 1, 200);
        return ApiResponse.success(repo.listProfiles(params, page, pageSize));
    }

    @GetMapping("/profiles/by-pod")
    public ApiResponse<Map<String, Object>> profileByPod(@RequestParam Map<String, String> params) {
        String ns = params.getOrDefault("namespace", "").trim();
        String uid = params.getOrDefault("pod_uid", "").trim();
        String podName = params.getOrDefault("pod_name", "").trim();
        if (ns.isEmpty() || (uid.isEmpty() && podName.isEmpty())) {
            throw FeatureException.badRequest("namespace 与 pod_uid（或 pod_name）不能为空");
        }
        Map<String, Object> row = !uid.isEmpty() ? repo.profileRowByPodUid(uid) : null;
        if (row == null && !podName.isEmpty()) {
            row = repo.profileRowByNamespaceAndPodName(ns, podName);
        }
        if (row == null) {
            throw FeatureException.notFound("未找到该 Pod 的服务画像");
        }
        return ApiResponse.success(repo.toProfileMap(row));
    }

    @GetMapping("/profiles/{id}")
    public ApiResponse<Map<String, Object>> getProfile(@PathVariable long id) {
        Map<String, Object> row = repo.profileRowById(id);
        if (row == null) {
            throw FeatureException.notFound("服务画像不存在: " + id);
        }
        return ApiResponse.success(repo.toProfileMap(row));
    }

    @PostMapping("/profiles/{id}/rediscover")
    public ApiResponse<Map<String, Object>> rediscoverProfile(@PathVariable long id) {
        return ApiResponse.success(taskService.rediscoverProfile(id));
    }

    @PostMapping("/profiles/sync-cmdb")
    public ApiResponse<Map<String, Object>> syncProfilesToCmdb() {
        return ApiResponse.success(cmdbService.syncProfilesToCmdb());
    }

    @GetMapping("/cmdb")
    public ApiResponse<Map<String, Object>> listCmdb(@RequestParam Map<String, String> params) {
        return ApiResponse.success(cmdbService.listCmdb(params));
    }

    @GetMapping("/cmdb/{id}")
    public ApiResponse<Map<String, Object>> getCmdb(@PathVariable long id) {
        return ApiResponse.success(cmdbService.getCmdb(id));
    }

    @PutMapping("/cmdb/{id}")
    public ApiResponse<Map<String, Object>> updateCmdb(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.success(cmdbService.updateCmdb(id, body));
    }

    @PostMapping("/cmdb/sync")
    public ApiResponse<Map<String, Object>> syncCmdb() {
        return ApiResponse.success(cmdbService.syncCmdb());
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
