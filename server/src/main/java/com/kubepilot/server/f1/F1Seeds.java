package com.kubepilot.server.f1;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class F1Seeds {
    record SeedMapping(String mappingKey, String componentType, String targetCode,
                       String sourceMetric, String promqlTemplate, String unit,
                       String description, int priority) {
    }

    record SeedTemplate(String templateKey, String componentType, String name,
                        String description, List<String> metrics) {
    }

    private F1Seeds() {
    }

    static List<SeedMapping> mappings() {
        List<SeedMapping> list = new ArrayList<>();
        // kube-apiserver
        m(list, ComponentTypes.APISERVER, "apiserver.request_total", "apiserver_request_total",
                "sum by (instance) (rate(apiserver_request_total{selector}[5m]))", "req/s", "API Server 请求 QPS");
        m(list, ComponentTypes.APISERVER, "apiserver.request_rate", "apiserver_request_total",
                "sum by (instance) (rate(apiserver_request_total{selector}[5m]))", "req/s", "API Server 请求速率");
        m(list, ComponentTypes.APISERVER, "apiserver.request_duration_p95_seconds", "apiserver_request_duration_seconds_bucket",
                "histogram_quantile(0.95, sum by (le, verb, code) (rate(apiserver_request_duration_seconds_bucket{selector}[5m])))",
                "s", "API 请求 P95 时延");
        m(list, ComponentTypes.APISERVER, "apiserver.request_duration_p99_seconds", "apiserver_request_duration_seconds_bucket",
                "histogram_quantile(0.99, sum by (le, verb, code) (rate(apiserver_request_duration_seconds_bucket{selector}[5m])))",
                "s", "API 请求 P99 时延");
        m(list, ComponentTypes.APISERVER, "apiserver.request_duration_seconds", "apiserver_request_duration_seconds_bucket",
                "histogram_quantile(0.95, sum by (le, verb, code) (rate(apiserver_request_duration_seconds_bucket{selector}[5m])))",
                "s", "API 请求时延直方图分位数");
        m(list, ComponentTypes.APISERVER, "apiserver.current_inflight_requests", "apiserver_current_inflight_requests",
                "sum by (instance)(apiserver_current_inflight_requests{selector})", "count", "当前并发请求数");
        m(list, ComponentTypes.APISERVER, "apiserver.inflight_mutating_requests", "apiserver_current_inflight_requests",
                "sum by (instance)(apiserver_current_inflight_requests{selector,request_kind=\"mutating\"})", "count", "Mutating 并发请求");
        m(list, ComponentTypes.APISERVER, "apiserver.inflight_readonly_requests", "apiserver_current_inflight_requests",
                "sum by (instance)(apiserver_current_inflight_requests{selector,request_kind=\"readonly\"})", "count", "ReadOnly 并发请求");
        m(list, ComponentTypes.APISERVER, "apiserver.request_error_rate", "apiserver_request_total",
                "sum by (instance) (rate(apiserver_request_total{selector,code=~\"5..\"}[5m]))", "req/s", "API 5xx 错误速率");
        m(list, ComponentTypes.APISERVER, "apiserver.requests_rejected_total", "apiserver_requests_rejected_total",
                "sum by (instance) (rate(apiserver_requests_rejected_total{selector}[5m]))", "req/s", "请求被拒绝速率");

        // etcd
        m(list, ComponentTypes.ETCD, "etcd.server_has_leader", "etcd_server_has_leader",
                "max by (instance)(etcd_server_has_leader{selector})", "bool", "etcd 是否有 Leader");
        m(list, ComponentTypes.ETCD, "etcd.has_leader", "etcd_server_has_leader",
                "max by (instance)(etcd_server_has_leader{selector})", "bool", "etcd Leader 状态");
        m(list, ComponentTypes.ETCD, "etcd.proposals_failed_total", "etcd_server_proposals_failed_total",
                "sum by (instance)(rate(etcd_server_proposals_failed_total{selector}[5m]))", "ops/s", "提案失败速率");
        m(list, ComponentTypes.ETCD, "etcd.proposals_failed_rate", "etcd_server_proposals_failed_total",
                "sum by (instance)(rate(etcd_server_proposals_failed_total{selector}[5m]))", "ops/s", "提案失败速率");
        m(list, ComponentTypes.ETCD, "etcd.proposals_committed_total", "etcd_server_proposals_committed_total",
                "sum by (instance)(rate(etcd_server_proposals_committed_total{selector}[5m]))", "ops/s", "提案提交速率");
        m(list, ComponentTypes.ETCD, "etcd.proposals_pending", "etcd_server_proposals_pending",
                "max by (instance)(etcd_server_proposals_pending{selector})", "count", "待处理提案数");
        m(list, ComponentTypes.ETCD, "etcd.wal_fsync_duration_seconds", "etcd_disk_wal_fsync_duration_seconds_bucket",
                "histogram_quantile(0.95, sum by (le, instance) (rate(etcd_disk_wal_fsync_duration_seconds_bucket{selector}[5m])))",
                "s", "WAL fsync P95 时延");
        m(list, ComponentTypes.ETCD, "etcd.wal_fsync_duration_p99_seconds", "etcd_disk_wal_fsync_duration_seconds_bucket",
                "histogram_quantile(0.99, sum by (le, instance) (rate(etcd_disk_wal_fsync_duration_seconds_bucket{selector}[5m])))",
                "s", "WAL fsync P99 时延");
        m(list, ComponentTypes.ETCD, "etcd.backend_commit_duration_seconds", "etcd_disk_backend_commit_duration_seconds_bucket",
                "histogram_quantile(0.99, sum by (le, instance) (rate(etcd_disk_backend_commit_duration_seconds_bucket{selector}[5m])))",
                "s", "后端提交 P99 时延");
        m(list, ComponentTypes.ETCD, "etcd.db_total_size_in_bytes", "etcd_mvcc_db_total_size_in_bytes",
                "max by (instance)(etcd_mvcc_db_total_size_in_bytes{selector})", "bytes", "DB 物理大小");
        m(list, ComponentTypes.ETCD, "etcd.db_total_size_in_use_bytes", "etcd_mvcc_db_total_size_in_use_in_bytes",
                "max by (instance)(etcd_mvcc_db_total_size_in_use_in_bytes{selector})", "bytes", "DB 有效数据大小");
        m(list, ComponentTypes.ETCD, "etcd.raft_committed_index", "etcd_server_raft_committed_index",
                "max by (instance)(etcd_server_raft_committed_index{selector})", "count", "Raft 已提交索引");
        m(list, ComponentTypes.ETCD, "etcd.raft_applied_index", "etcd_server_raft_applied_index",
                "max by (instance)(etcd_server_raft_applied_index{selector})", "count", "Raft 已应用索引");
        m(list, ComponentTypes.ETCD, "etcd.leader_changes_total", "etcd_server_leader_changes_seen_total",
                "sum by (instance)(increase(etcd_server_leader_changes_seen_total{selector}[1h]))", "count", "Leader 变更次数");

        // scheduler
        m(list, ComponentTypes.SCHEDULER, "scheduler.pending_pods", "scheduler_pending_pods",
                "sum by (instance)(scheduler_pending_pods{selector})", "count", "Pending Pod 数量");
        m(list, ComponentTypes.SCHEDULER, "scheduler.schedule_attempts_rate", "scheduler_schedule_attempts_total",
                "sum by (instance)(rate(scheduler_schedule_attempts_total{selector}[5m]))", "ops/s", "调度尝试速率");
        m(list, ComponentTypes.SCHEDULER, "scheduler.schedule_attempts_total", "scheduler_schedule_attempts_total",
                "sum by (instance, result)(rate(scheduler_schedule_attempts_total{selector}[5m]))", "ops/s", "各结果调度尝试速率");
        m(list, ComponentTypes.SCHEDULER, "scheduler.scheduling_duration_seconds", "scheduler_scheduling_duration_seconds_bucket",
                "histogram_quantile(0.99, sum by (le, instance)(rate(scheduler_scheduling_duration_seconds_bucket{selector}[5m])))",
                "s", "调度 P99 时延");
        m(list, ComponentTypes.SCHEDULER, "scheduler.scheduling_duration_p95_seconds", "scheduler_scheduling_duration_seconds_bucket",
                "histogram_quantile(0.95, sum by (le, instance)(rate(scheduler_scheduling_duration_seconds_bucket{selector}[5m])))",
                "s", "调度 P95 时延");
        m(list, ComponentTypes.SCHEDULER, "scheduler.e2e_scheduling_duration_seconds", "scheduler_e2e_scheduling_duration_seconds_bucket",
                "histogram_quantile(0.99, sum by (le, instance)(rate(scheduler_e2e_scheduling_duration_seconds_bucket{selector}[5m])))",
                "s", "端到端调度 P99 时延");

        // controller-manager + workqueue
        m(list, ComponentTypes.CONTROLLER_MANAGER, "controller_manager.workqueue_depth", "workqueue_depth",
                "sum by (instance,name)(workqueue_depth{selector})", "count", "控制器 workqueue 深度");
        m(list, ComponentTypes.CONTROLLER_MANAGER, "controller_manager.workqueue_adds_total", "workqueue_adds_total",
                "sum by (instance,name)(rate(workqueue_adds_total{selector}[5m]))", "ops/s", "控制器 workqueue 入队速率");
        m(list, ComponentTypes.CONTROLLER_MANAGER, "controller_manager.workqueue_adds_rate", "workqueue_adds_total",
                "sum by (instance,name)(rate(workqueue_adds_total{selector}[5m]))", "ops/s", "控制器 workqueue 入队速率");
        m(list, ComponentTypes.CONTROLLER_MANAGER, "controller_manager.workqueue_queue_duration_seconds", "workqueue_queue_duration_seconds_bucket",
                "histogram_quantile(0.95, sum by (le, name)(rate(workqueue_queue_duration_seconds_bucket{selector}[5m])))",
                "s", "控制器排队 P95 时延");
        m(list, ComponentTypes.CONTROLLER_MANAGER, "controller_manager.workqueue_retries_total", "workqueue_retries_total",
                "sum by (instance,name)(rate(workqueue_retries_total{selector}[5m]))", "ops/s", "控制器重试速率");
        m(list, ComponentTypes.CONTROLLER_MANAGER, "controller_manager.leader_election_master_status", "leader_election_master_status",
                "max by (instance)(leader_election_master_status{selector})", "bool", "Leader Election 主节点状态");

        wq(list, "workqueue.depth", "workqueue_depth", "sum by (instance,name)(workqueue_depth{selector})", "count", "Workqueue 深度");
        wq(list, "workqueue.adds_total", "workqueue_adds_total", "sum by (instance,name)(rate(workqueue_adds_total{selector}[5m]))", "ops/s", "Workqueue 入队速率");
        wq(list, "workqueue.adds_rate", "workqueue_adds_total", "sum by (instance,name)(rate(workqueue_adds_total{selector}[5m]))", "ops/s", "Workqueue 入队速率");
        wq(list, "workqueue.retries_total", "workqueue_retries_total", "sum by (instance,name)(rate(workqueue_retries_total{selector}[5m]))", "ops/s", "Workqueue 重试速率");
        wq(list, "workqueue.retries_rate", "workqueue_retries_total", "sum by (instance,name)(rate(workqueue_retries_total{selector}[5m]))", "ops/s", "Workqueue 重试速率");
        wq(list, "workqueue.queue_duration_seconds", "workqueue_queue_duration_seconds_bucket",
                "histogram_quantile(0.95, sum by (le, name)(rate(workqueue_queue_duration_seconds_bucket{selector}[5m])))", "s", "排队 P95 时延");

        // CoreDNS（target code 用点号标准编码，source_metric 用真实下划线 Prom 指标名）
        m(list, ComponentTypes.COREDNS, "coredns.dns_requests_total", "coredns_dns_requests_total",
                "sum by (instance)(rate(coredns_dns_requests_total{selector}[5m]))", "req/s", "CoreDNS 请求 QPS");
        m(list, ComponentTypes.COREDNS, "coredns.dns_requests_rate", "coredns_dns_requests_total",
                "sum by (instance)(rate(coredns_dns_requests_total{selector}[5m]))", "req/s", "CoreDNS 请求速率");
        m(list, ComponentTypes.COREDNS, "coredns.dns_responses_total", "coredns_dns_responses_total",
                "sum by (instance)(rate(coredns_dns_responses_total{selector}[5m]))", "resp/s", "CoreDNS 响应速率");
        m(list, ComponentTypes.COREDNS, "coredns.dns_responses_rate", "coredns_dns_responses_total",
                "sum by (instance)(rate(coredns_dns_responses_total{selector}[5m]))", "resp/s", "CoreDNS 响应速率");
        m(list, ComponentTypes.COREDNS, "coredns.dns_error_rate", "coredns_dns_responses_total",
                "sum by (instance)(rate(coredns_dns_responses_total{selector,rcode=~\"SERVFAIL|REFUSED\"}[5m]))", "req/s", "DNS 错误响应速率");
        m(list, ComponentTypes.COREDNS, "coredns.dns_rcode_servfail_rate", "coredns_dns_responses_total",
                "sum by (instance)(rate(coredns_dns_responses_total{selector,rcode=\"SERVFAIL\"}[5m]))", "req/s", "SERVFAIL 速率");
        m(list, ComponentTypes.COREDNS, "coredns.dns_responses_servfail_total", "coredns_dns_responses_total",
                "sum by (instance)(rate(coredns_dns_responses_total{selector,rcode=\"SERVFAIL\"}[5m]))", "req/s", "SERVFAIL 响应速率");
        m(list, ComponentTypes.COREDNS, "coredns.cache_hits_total", "coredns_cache_hits_total",
                "sum by (instance)(rate(coredns_cache_hits_total{selector}[5m]))", "ops/s", "缓存命中速率");
        m(list, ComponentTypes.COREDNS, "coredns.cache_hit_rate", "coredns_cache_hits_total",
                "sum by (instance)(rate(coredns_cache_hits_total{selector}[5m])) / (sum by (instance)(rate(coredns_cache_hits_total{selector}[5m])) + sum by (instance)(rate(coredns_cache_misses_total{selector}[5m])))",
                "ratio", "缓存命中率");
        m(list, ComponentTypes.COREDNS, "coredns.cache_hit_ratio", "coredns_cache_hits_total",
                "sum by (instance)(rate(coredns_cache_hits_total{selector}[5m])) / (sum by (instance)(rate(coredns_cache_hits_total{selector}[5m])) + sum by (instance)(rate(coredns_cache_misses_total{selector}[5m])))",
                "ratio", "缓存命中率");
        m(list, ComponentTypes.COREDNS, "coredns.cache_entries", "coredns_cache_entries",
                "sum by (instance, class)(coredns_cache_entries{selector})", "count", "缓存条目数");
        m(list, ComponentTypes.COREDNS, "coredns.dns_request_duration_p95_seconds", "coredns_dns_request_duration_seconds_bucket",
                "histogram_quantile(0.95, sum by (le, instance)(rate(coredns_dns_request_duration_seconds_bucket{selector}[5m])))",
                "s", "DNS 请求 P95 时延");
        m(list, ComponentTypes.COREDNS, "coredns.dns_request_duration_seconds", "coredns_dns_request_duration_seconds_bucket",
                "histogram_quantile(0.99, sum by (le, instance)(rate(coredns_dns_request_duration_seconds_bucket{selector}[5m])))",
                "s", "DNS 请求 P99 时延");
        m(list, ComponentTypes.COREDNS, "coredns.forward_requests_total", "coredns_forward_requests_total",
                "sum by (instance, to)(rate(coredns_forward_requests_total{selector}[5m]))", "req/s", "上游转发请求速率");

        // common runtime / process
        wq(list, "go.goroutines", "go_goroutines", "avg by (instance)(go_goroutines{selector})", "count", "Goroutine 平均数");
        wq(list, "go_goroutines", "go_goroutines", "avg by (instance)(go_goroutines{selector})", "count", "Goroutine 平均数");
        wq(list, "process.cpu_seconds_total", "process_cpu_seconds_total", "sum by (instance)(rate(process_cpu_seconds_total{selector}[5m]))", "s/s", "进程 CPU 使用率");
        wq(list, "process_cpu_seconds_total", "process_cpu_seconds_total", "sum by (instance)(rate(process_cpu_seconds_total{selector}[5m]))", "s/s", "进程 CPU 使用率");
        wq(list, "process.resident_memory_bytes", "process_resident_memory_bytes", "avg by (instance)(process_resident_memory_bytes{selector})", "bytes", "进程常驻内存");
        wq(list, "process_resident_memory_bytes", "process_resident_memory_bytes", "avg by (instance)(process_resident_memory_bytes{selector})", "bytes", "进程常驻内存");
        return list;
    }

    static List<SeedTemplate> templates() {
        List<SeedTemplate> list = new ArrayList<>();
        list.add(new SeedTemplate("builtin-kube-apiserver", ComponentTypes.APISERVER,
                "Kubernetes API Server 标准监控", "API Server QPS、时延、inflight、workqueue 与运行时指标",
                List.of("apiserver.request_total", "apiserver.request_duration_p95_seconds",
                        "apiserver.request_duration_p99_seconds", "apiserver.current_inflight_requests",
                        "apiserver.inflight_mutating_requests", "apiserver.request_error_rate",
                        "workqueue.depth", "workqueue.adds_rate", "workqueue.retries_rate",
                        "go.goroutines", "process.cpu_seconds_total", "process.resident_memory_bytes")));
        list.add(new SeedTemplate("builtin-etcd", ComponentTypes.ETCD,
                "etcd 标准监控", "Leader、提案、WAL fsync、DB 大小与 Raft 指标",
                List.of("etcd.server_has_leader", "etcd.proposals_failed_total", "etcd.proposals_committed_total",
                        "etcd.proposals_pending", "etcd.wal_fsync_duration_p99_seconds", "etcd.wal_fsync_duration_seconds",
                        "etcd.db_total_size_in_bytes", "etcd.raft_committed_index", "etcd.raft_applied_index",
                        "go.goroutines", "process.resident_memory_bytes")));
        list.add(new SeedTemplate("builtin-kube-scheduler", ComponentTypes.SCHEDULER,
                "Kubernetes Scheduler 标准监控", "Pending Pod、调度速率、调度时延与 attempts 指标",
                List.of("scheduler.pending_pods", "scheduler.schedule_attempts_rate", "scheduler.schedule_attempts_total",
                        "scheduler.scheduling_duration_seconds", "scheduler.scheduling_duration_p95_seconds",
                        "scheduler.e2e_scheduling_duration_seconds", "workqueue.depth", "go.goroutines",
                        "process.cpu_seconds_total")));
        list.add(new SeedTemplate("builtin-kube-controller-manager", ComponentTypes.CONTROLLER_MANAGER,
                "Kubernetes Controller Manager 标准监控", "控制器 workqueue 深度/速率/时延与 Leader Election",
                List.of("controller_manager.workqueue_depth", "controller_manager.workqueue_adds_total",
                        "controller_manager.workqueue_adds_rate", "controller_manager.workqueue_queue_duration_seconds",
                        "controller_manager.workqueue_retries_total", "controller_manager.leader_election_master_status",
                        "go.goroutines", "process.cpu_seconds_total", "process.resident_memory_bytes")));
        list.add(new SeedTemplate("builtin-coredns", ComponentTypes.COREDNS,
                "CoreDNS 标准监控", "DNS 请求/响应速率、错误率、缓存命中率与 P95 时延",
                List.of("coredns.dns_requests_total", "coredns.dns_requests_rate", "coredns.dns_responses_rate",
                        "coredns.dns_error_rate", "coredns.cache_hit_rate", "coredns.cache_entries",
                        "coredns.dns_request_duration_p95_seconds", "coredns.forward_requests_total",
                        "go.goroutines", "process.resident_memory_bytes")));
        return list;
    }

    private static void m(List<SeedMapping> list, String component, String code, String source,
                          String promql, String unit, String desc) {
        list.add(new SeedMapping("builtin-mapping-" + code, component, code, source, promql, unit, desc, 100));
    }

    private static void wq(List<SeedMapping> list, String code, String source,
                           String promql, String unit, String desc) {
        m(list, "*", code, source, promql, unit, desc);
    }

    static Map<String, Object> mappingBody(SeedMapping sm) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mapping_key", sm.mappingKey());
        body.put("version", 1);
        body.put("component_type", sm.componentType());
        body.put("target_metric_code", sm.targetCode());
        body.put("source_metric", sm.sourceMetric());
        body.put("promql_template", sm.promqlTemplate());
        body.put("unit", sm.unit());
        body.put("description", sm.description());
        body.put("priority", sm.priority());
        return body;
    }
}
