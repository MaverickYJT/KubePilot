package com.kubepilot.server.f1;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.stereotype.Component;

@Component
public class MetricCodeCatalog {
    private final List<Map<String, Object>> items = new ArrayList<>();
    private final Map<String, Map<String, Object>> byCode = new LinkedHashMap<>();

    public MetricCodeCatalog() {
        initApiserver();
        initEtcd();
        initScheduler();
        initWorkqueue();
        initControllerManager();
        initCoreDns();
        initGoProcess();
    }

    private void add(String code, String componentType, String unit, String type,
                     String name, String description, String... tags) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("code", code);
        item.put("name", name);
        item.put("component_type", componentType);
        item.put("unit", unit);
        item.put("type", type);
        item.put("description", description);
        item.put("tags", List.of(tags));
        items.add(Collections.unmodifiableMap(item));
        byCode.put(code, item);
    }

    private void initApiserver() {
        String c = ComponentTypes.APISERVER;
        add("apiserver.request_total", c, "count", "counter", "API 请求总量", "apiserver_request_total 请求计数", "verb", "code", "resource", "instance");
        add("apiserver.request_rate", c, "req/s", "gauge", "API 请求速率", "单位时间 API 请求速率", "verb", "code", "instance");
        add("apiserver.request_error_total", c, "count", "counter", "API 错误请求量", "5xx/4xx 非 2xx 响应累计数", "verb", "code", "instance");
        add("apiserver.request_error_rate", c, "req/s", "gauge", "API 错误请求速率", "非 2xx 响应速率", "verb", "code", "instance");
        add("apiserver.request_success_rate", c, "ratio", "gauge", "API 成功率", "2xx 响应占总请求比例", "instance");
        add("apiserver.request_duration_seconds", c, "s", "histogram", "API 请求时延", "请求处理时延直方图", "verb", "code", "instance");
        add("apiserver.request_duration_p50_seconds", c, "s", "gauge", "API 请求 P50 时延", "请求时延 P50", "verb", "instance");
        add("apiserver.request_duration_p95_seconds", c, "s", "gauge", "API 请求 P95 时延", "请求时延 P95", "verb", "code", "instance");
        add("apiserver.request_duration_p99_seconds", c, "s", "gauge", "API 请求 P99 时延", "请求时延 P99", "verb", "code", "instance");
        add("apiserver.request_duration_seconds_sum", c, "s", "counter", "API 请求时延累计", "请求时延 sum", "verb", "instance");
        add("apiserver.request_duration_seconds_count", c, "count", "counter", "API 请求时延样本数", "请求时延 count", "verb", "instance");
        add("apiserver.request_latencies", c, "s", "summary", "API 请求时延摘要", "旧版 apiserver_request_latencies summary", "verb", "instance");
        add("apiserver.request_latencies_summary", c, "s", "summary", "API 请求时延 Summary", "apiserver_request_latencies_summary", "verb", "instance");
        add("apiserver.current_inflight_requests", c, "count", "gauge", "当前并发请求数", "正在处理的请求数（按 mutating/readonly 分类）", "request_kind", "instance");
        add("apiserver.inflight_mutating_requests", c, "count", "gauge", "写并发请求数", "mutating 类型 inflight 请求数", "instance");
        add("apiserver.inflight_readonly_requests", c, "count", "gauge", "读并发请求数", "readonly 类型 inflight 请求数", "instance");
        add("apiserver.requests_rejected_total", c, "count", "counter", "被拒绝请求数", "apiserver_requests_rejected_total", "reason", "instance");
        add("apiserver.requests_dropped_total", c, "count", "counter", "被丢弃请求数", "apiserver_dropped_requests_total", "instance");
        add("apiserver.dropped_requests_total", c, "count", "counter", "Dropped 请求计数", "dropped_requests_total", "instance");
        add("apiserver.storage_objects", c, "count", "gauge", "存储对象数量", "apiserver_storage_objects 各 resource 对象数", "resource", "instance");
        add("apiserver.etcd_request_duration_seconds", c, "s", "histogram", "etcd 调用时延", "apiserver 访问 etcd 时延直方图", "verb", "instance");
        add("apiserver.etcd_request_duration_p99_seconds", c, "s", "gauge", "etcd 调用 P99 时延", "apiserver 访问 etcd P99 时延", "instance");
        add("apiserver.admission_step_duration_seconds", c, "s", "histogram", "准入控制耗时", "admission step 耗时直方图", "operation", "instance");
        add("apiserver.admission_webhook_duration_seconds", c, "s", "histogram", "准入 Webhook 耗时", "admission webhook 调用耗时", "instance");
        add("apiserver.longrunning_requests", c, "count", "gauge", "长连接请求数", "当前 long-running 请求数", "verb", "instance");
        add("apiserver.flowcontrol_rejected_requests_total", c, "count", "counter", "限流拒绝请求数", "flowcontrol 拒绝的请求累计", "instance");
        add("apiserver.flowcontrol_dispatched_requests_total", c, "count", "counter", "限流放行请求数", "flowcontrol 放行的请求累计", "instance");
        add("apiserver.authentication_attempts_total", c, "count", "counter", "认证尝试次数", "认证成功/失败次数", "result", "instance");
        add("apiserver.certificate_not_after_seconds", c, "s", "gauge", "证书过期时间戳", "apiserver 证书 NotAfter 时间", "instance");
        add("apiserver.post_start_hook_failures_total", c, "count", "counter", "启动后钩子失败数", "post start hook 失败计数", "instance");
        add("kube_apiserver.request_total", c, "count", "counter", "API 请求总量(别名)", "兼容 kube_apiserver.* 编码风格", "verb", "code", "instance");
        add("kube_apiserver.request_duration_seconds", c, "s", "histogram", "API 请求时延(别名)", "兼容 kube_apiserver.* 编码风格", "verb", "instance");
    }

    private void initEtcd() {
        String c = ComponentTypes.ETCD;
        add("etcd.server_has_leader", c, "bool", "gauge", "是否具有 Leader", "etcd_server_has_leader，1 表示有 Leader", "instance");
        add("etcd.has_leader", c, "bool", "gauge", "Leader 状态", "etcd 节点是否拥有 Leader", "instance");
        add("etcd.leader_changes_total", c, "count", "counter", "Leader 变更次数", "etcd_server_leader_changes_seen_total", "instance");
        add("etcd.proposals_committed_total", c, "count", "counter", "已提交提案数", "etcd_server_proposals_committed_total", "instance");
        add("etcd.proposals_applied_total", c, "count", "counter", "已应用提案数", "etcd_server_proposals_applied_total", "instance");
        add("etcd.proposals_pending", c, "count", "gauge", "待处理提案数", "etcd_server_proposals_pending", "instance");
        add("etcd.proposals_failed_total", c, "count", "counter", "提案失败次数", "etcd_server_proposals_failed_total", "instance");
        add("etcd.proposals_failed_rate", c, "ops/s", "gauge", "提案失败速率", "提案失败每秒速率", "instance");
        add("etcd.wal_fsync_duration_seconds", c, "s", "histogram", "WAL fsync 时延", "etcd_disk_wal_fsync_duration_seconds 直方图", "instance");
        add("etcd.wal_fsync_duration_p99_seconds", c, "s", "gauge", "WAL fsync P99 时延", "WAL fsync P99 时延", "instance");
        add("etcd.wal_fsync_duration_p95_seconds", c, "s", "gauge", "WAL fsync P95 时延", "WAL fsync P95 时延", "instance");
        add("etcd.wal_fsync_duration_seconds_sum", c, "s", "counter", "WAL fsync 时延累计", "WAL fsync sum", "instance");
        add("etcd.wal_fsync_duration_seconds_count", c, "count", "counter", "WAL fsync 次数", "WAL fsync count", "instance");
        add("etcd.backend_commit_duration_seconds", c, "s", "histogram", "后端提交时延", "etcd_disk_backend_commit_duration_seconds", "instance");
        add("etcd.backend_commit_duration_p99_seconds", c, "s", "gauge", "后端提交 P99 时延", "backend commit P99 时延", "instance");
        add("etcd.snap_fsync_duration_seconds", c, "s", "histogram", "快照 fsync 时延", "etcd_disk_snap_fsync_duration_seconds", "instance");
        add("etcd.disk_defrag_duration_seconds", c, "s", "histogram", "碎片整理耗时", "etcd 磁盘碎片整理时延", "instance");
        add("etcd.db_total_size_in_bytes", c, "bytes", "gauge", "DB 总大小", "etcd_mvcc_db_total_size_in_bytes 物理大小", "instance");
        add("etcd.db_total_size_in_use_bytes", c, "bytes", "gauge", "DB 有效数据大小", "etcd_mvcc_db_total_size_in_use_in_bytes", "instance");
        add("etcd.db_size_bytes", c, "bytes", "gauge", "DB 大小", "etcd 数据库大小", "instance");
        add("etcd.db_size_in_use_bytes", c, "bytes", "gauge", "DB 使用大小", "etcd 有效使用字节数", "instance");
        add("etcd.quota_backend_bytes", c, "bytes", "gauge", "后端配额上限", "etcd_server_quota_backend_bytes 配额", "instance");
        add("etcd.raft_applied_index", c, "count", "gauge", "Raft 已应用索引", "etcd_server_raft_applied_index", "instance");
        add("etcd.raft_committed_index", c, "count", "gauge", "Raft 已提交索引", "etcd_server_raft_committed_index", "instance");
        add("etcd.raft_term", c, "count", "gauge", "Raft Term", "etcd_server_raft_term 当前任期", "instance");
        add("etcd.raft_index_lag", c, "count", "gauge", "Raft 应用滞后", "committed_index - applied_index", "instance");
        add("etcd.raft_apply_lag", c, "count", "gauge", "Raft Apply 滞后", "Raft 日志应用滞后条数", "instance");
        add("etcd.network_peer_round_trip_time_seconds", c, "s", "histogram", "Peer 网络往返时延", "etcd 节点间 RTT 直方图", "To", "instance");
        add("etcd.network_peer_sent_bytes_total", c, "bytes", "counter", "Peer 发送字节数", "peer 发送字节累计", "To", "instance");
        add("etcd.network_peer_received_bytes_total", c, "bytes", "counter", "Peer 接收字节数", "peer 接收字节累计", "From", "instance");
        add("etcd.network_client_sent_bytes_total", c, "bytes", "counter", "Client 发送字节数", "client 发送字节累计", "instance");
        add("etcd.network_client_received_bytes_total", c, "bytes", "counter", "Client 接收字节数", "client 接收字节累计", "instance");
        add("etcd.client_requests_total", c, "count", "counter", "客户端请求数", "etcd 客户端请求计数", "instance");
        add("etcd.server_slow_apply_total", c, "count", "counter", "慢 Apply 次数", "etcd_server_slow_apply_total", "instance");
        add("etcd.server_slow_read_indexes_total", c, "count", "counter", "慢 ReadIndex 次数", "etcd_server_slow_read_indexes_total", "instance");
        add("etcd.mvcc_keys_total", c, "count", "gauge", "MVCC Key 总数", "etcd_mvcc_keys_total", "instance");
        add("etcd.mvcc_put_total", c, "count", "counter", "MVCC Put 次数", "etcd_mvcc_put_total", "instance");
        add("etcd.mvcc_range_total", c, "count", "counter", "MVCC Range 次数", "etcd_mvcc_range_total", "instance");
        add("etcd.mvcc_delete_total", c, "count", "counter", "MVCC Delete 次数", "etcd_mvcc_delete_total", "instance");
    }

    private void initScheduler() {
        String c = ComponentTypes.SCHEDULER;
        add("scheduler.pending_pods", c, "count", "gauge", "Pending Pod 数", "scheduler_pending_pods 待调度 Pod 数", "queue", "instance");
        add("scheduler.pending_pods_active", c, "count", "gauge", "活跃队列 Pending 数", "activeQ 中待调度 Pod 数", "instance");
        add("scheduler.pending_pods_backoff", c, "count", "gauge", "退避队列 Pending 数", "backoffQ 中待调度 Pod 数", "instance");
        add("scheduler.pending_pods_unschedulable", c, "count", "gauge", "不可调度队列 Pod 数", "unschedulableQ 中 Pod 数", "instance");
        add("scheduler.schedule_attempts_total", c, "count", "counter", "调度尝试次数", "scheduler_schedule_attempts_total", "result", "instance");
        add("scheduler.schedule_attempts_rate", c, "ops/s", "gauge", "调度尝试速率", "调度尝试每秒速率", "result", "instance");
        add("scheduler.schedule_attempts_success_total", c, "count", "counter", "调度成功次数", "result=scheduled 的调度尝试次数", "instance");
        add("scheduler.schedule_attempts_unschedulable_total", c, "count", "counter", "不可调度次数", "result=unschedulable 的次数", "instance");
        add("scheduler.schedule_attempts_error_total", c, "count", "counter", "调度错误次数", "调度错误 result 计数", "instance");
        add("scheduler.scheduling_duration_seconds", c, "s", "histogram", "调度时延", "scheduler_scheduling_duration_seconds 直方图", "instance");
        add("scheduler.scheduling_duration_p95_seconds", c, "s", "gauge", "调度 P95 时延", "调度时延 P95", "instance");
        add("scheduler.scheduling_duration_p99_seconds", c, "s", "gauge", "调度 P99 时延", "调度时延 P99", "instance");
        add("scheduler.scheduling_duration_seconds_sum", c, "s", "counter", "调度时延累计", "调度时延 sum", "instance");
        add("scheduler.scheduling_duration_seconds_count", c, "count", "counter", "调度时延次数", "调度时延 count", "instance");
        add("scheduler.e2e_scheduling_duration_seconds", c, "s", "histogram", "端到端调度时延", "scheduler_e2e_scheduling_duration_seconds", "instance");
        add("scheduler.pod_scheduling_sli_duration_seconds", c, "s", "histogram", "Pod 调度 SLI 时延", "scheduler_pod_scheduling_sli_duration_seconds", "instance");
        add("scheduler.scheduling_algorithm_duration_seconds", c, "s", "histogram", "调度算法耗时", "调度算法各阶段耗时", "instance");
        add("scheduler.binding_duration_seconds", c, "s", "histogram", "绑定耗时", "scheduler binding 阶段耗时", "instance");
        add("scheduler.preemption_attempts_total", c, "count", "counter", "抢占尝试次数", "抢占尝试总次数", "instance");
        add("scheduler.preemption_victims_total", c, "count", "counter", "抢占牺牲者数", "被抢占 Pod 累计数", "instance");
        add("scheduler.preemption_victims", c, "count", "gauge", "当前抢占牺牲者", "当前抢占涉及 Pod 数", "instance");
        add("scheduler.queue_incoming_pods_total", c, "count", "counter", "入队 Pod 总数", "scheduler_queue_incoming_pods_total", "instance");
        add("scheduler.framework_extension_point_duration_seconds", c, "s", "histogram", "扩展点执行耗时", "调度框架扩展点耗时", "extension_point", "instance");
        add("kube_scheduler.pending_pods", c, "count", "gauge", "Pending Pod 数(别名)", "兼容 kube_scheduler.* 编码", "queue", "instance");
    }

    private void initWorkqueue() {
        String c = "*";
        add("workqueue.adds_total", c, "count", "counter", "Workqueue 入队总数", "workqueue_adds_total 累计入队次数", "name", "instance");
        add("workqueue.adds_rate", c, "ops/s", "gauge", "Workqueue 入队速率", "每秒入队速率", "name", "instance");
        add("workqueue.depth", c, "count", "gauge", "Workqueue 深度", "workqueue_depth 当前队列长度", "name", "instance");
        add("workqueue.queue_duration_seconds", c, "s", "histogram", "排队时延", "workqueue_queue_duration_seconds 排队耗时", "name", "instance");
        add("workqueue.queue_latency_seconds", c, "s", "histogram", "排队时延(旧名)", "workqueue_queue_latency_seconds 旧版指标", "name", "instance");
        add("workqueue.queue_duration_p95_seconds", c, "s", "gauge", "排队 P95 时延", "排队时延 P95", "name", "instance");
        add("workqueue.work_duration_seconds", c, "s", "histogram", "处理耗时", "workqueue_work_duration_seconds 处理耗时", "name", "instance");
        add("workqueue.work_duration_p95_seconds", c, "s", "gauge", "处理 P95 耗时", "处理耗时 P95", "name", "instance");
        add("workqueue.retries_total", c, "count", "counter", "Workqueue 重试次数", "workqueue_retries_total", "name", "instance");
        add("workqueue.retries_rate", c, "ops/s", "gauge", "Workqueue 重试速率", "每秒重试速率", "name", "instance");
        add("workqueue.unfinished_work_seconds", c, "s", "gauge", "未完成工作时长", "workqueue_unfinished_work_seconds", "name", "instance");
        add("workqueue.longest_running_processor_seconds", c, "s", "gauge", "最长处理时长", "workqueue_longest_running_processor_seconds", "name", "instance");
    }

    private void initControllerManager() {
        String c = ComponentTypes.CONTROLLER_MANAGER;
        add("controller_manager.workqueue_depth", c, "count", "gauge", "控制器队列深度", "controller-manager workqueue_depth", "name", "instance");
        add("controller_manager.workqueue_adds_total", c, "count", "counter", "控制器入队总数", "controller-manager workqueue_adds_total", "name", "instance");
        add("controller_manager.workqueue_adds_rate", c, "ops/s", "gauge", "控制器入队速率", "控制器入队每秒速率", "name", "instance");
        add("controller_manager.workqueue_queue_duration_seconds", c, "s", "histogram", "控制器排队时延", "workqueue 排队时延直方图", "name", "instance");
        add("controller_manager.workqueue_queue_latency_seconds", c, "s", "histogram", "控制器排队时延(旧)", "workqueue_queue_latency_seconds", "name", "instance");
        add("controller_manager.workqueue_retries_total", c, "count", "counter", "控制器重试次数", "workqueue_retries_total", "name", "instance");
        add("controller_manager.workqueue_work_duration_seconds", c, "s", "histogram", "控制器处理耗时", "workqueue_work_duration_seconds", "name", "instance");
        add("controller_manager.workqueue_unfinished_work_seconds", c, "s", "gauge", "控制器未完成工作", "workqueue_unfinished_work_seconds", "name", "instance");
        add("controller_manager.workqueue_longest_running_processor_seconds", c, "s", "gauge", "控制器最长处理时长", "最长 worker 处理时间", "name", "instance");
        add("controller_manager.leader_election_master_status", c, "bool", "gauge", "Leader 状态", "leader_election_master_status 1 为主", "instance");
        add("controller_manager.leader_election_status", c, "bool", "gauge", "Leader 选举状态", "controller-manager 当前是否 Leader", "instance");
        add("controller_manager.node_collector_evictions_total", c, "count", "counter", "节点驱逐次数", "node_collector 驱逐 Pod 累计", "instance");
        add("controller_manager.informer_sync_latency_seconds", c, "s", "histogram", "Informer 同步时延", "informer 同步耗时", "instance");
        add("kube_controller_manager.workqueue_depth", c, "count", "gauge", "控制器队列深度(别名)", "兼容 kube_controller_manager.* 编码", "name", "instance");
    }

    private void initCoreDns() {
        String c = ComponentTypes.COREDNS;
        add("coredns.dns_requests_total", c, "count", "counter", "DNS 请求总数", "coredns_dns_requests_total 收到的 DNS 请求数", "server", "zone", "type", "proto", "instance");
        add("coredns.dns_requests_rate", c, "req/s", "gauge", "DNS 请求速率", "每秒 DNS 请求数 QPS", "server", "zone", "instance");
        add("coredns.dns_requests_udp_total", c, "count", "counter", "UDP DNS 请求数", "proto=udp 的 DNS 请求计数", "server", "zone", "instance");
        add("coredns.dns_requests_tcp_total", c, "count", "counter", "TCP DNS 请求数", "proto=tcp 的 DNS 请求计数", "server", "zone", "instance");
        add("coredns.dns_requests_a_total", c, "count", "counter", "A 记录查询数", "type=A 的 DNS 请求计数", "instance");
        add("coredns.dns_requests_aaaa_total", c, "count", "counter", "AAAA 记录查询数", "type=AAAA 的 DNS 请求计数", "instance");
        add("coredns.dns_responses_total", c, "count", "counter", "DNS 响应总数", "coredns_dns_responses_total 返回响应数", "server", "zone", "rcode", "instance");
        add("coredns.dns_responses_rate", c, "resp/s", "gauge", "DNS 响应速率", "每秒 DNS 响应数", "server", "zone", "rcode", "instance");
        add("coredns.dns_responses_noerror_total", c, "count", "counter", "NOERROR 响应数", "rcode=NOERROR 响应计数", "instance");
        add("coredns.dns_responses_nxdomain_total", c, "count", "counter", "NXDOMAIN 响应数", "rcode=NXDOMAIN 响应计数", "instance");
        add("coredns.dns_responses_servfail_total", c, "count", "counter", "SERVFAIL 响应数", "rcode=SERVFAIL 响应计数", "instance");
        add("coredns.dns_responses_refused_total", c, "count", "counter", "REFUSED 响应数", "rcode=REFUSED 响应计数", "instance");
        add("coredns.dns_responses_error_total", c, "count", "counter", "错误响应数", "SERVFAIL/REFUSED 等错误响应计数", "rcode", "instance");
        add("coredns.dns_error_rate", c, "req/s", "gauge", "DNS 错误速率", "SERVFAIL/REFUSED 每秒错误响应速率", "rcode", "instance");
        add("coredns.dns_error_ratio", c, "ratio", "gauge", "DNS 错误率", "错误响应占总响应比例", "instance");
        add("coredns.dns_rcode_servfail_rate", c, "req/s", "gauge", "SERVFAIL 速率", "SERVFAIL 每秒响应速率", "instance");
        add("coredns.dns_rcode_nxdomain_rate", c, "req/s", "gauge", "NXDOMAIN 速率", "NXDOMAIN 每秒响应速率", "instance");
        add("coredns.dns_request_duration_seconds", c, "s", "histogram", "DNS 请求时延", "coredns_dns_request_duration_seconds 直方图", "server", "zone", "instance");
        add("coredns.dns_request_duration_seconds_sum", c, "s", "counter", "DNS 请求时延累计", "DNS 请求时延 sum", "instance");
        add("coredns.dns_request_duration_seconds_count", c, "count", "counter", "DNS 请求时延次数", "DNS 请求时延 count", "instance");
        add("coredns.dns_request_duration_seconds_bucket", c, "s", "histogram", "DNS 请求时延桶", "DNS 请求时延 bucket", "le", "instance");
        add("coredns.dns_request_duration_p50_seconds", c, "s", "gauge", "DNS 请求 P50 时延", "DNS 请求 P50 时延", "instance");
        add("coredns.dns_request_duration_p95_seconds", c, "s", "gauge", "DNS 请求 P95 时延", "DNS 请求 P95 时延", "instance");
        add("coredns.dns_request_duration_p99_seconds", c, "s", "gauge", "DNS 请求 P99 时延", "DNS 请求 P99 时延", "instance");
        add("coredns.dns_request_size_bytes", c, "bytes", "histogram", "DNS 请求包大小", "coredns_dns_request_size_bytes 直方图", "instance");
        add("coredns.dns_response_size_bytes", c, "bytes", "histogram", "DNS 响应包大小", "coredns_dns_response_size_bytes 直方图", "instance");
        add("coredns.dns_response_size_p95_bytes", c, "bytes", "gauge", "DNS 响应 P95 大小", "响应包大小 P95", "instance");
        add("coredns.cache_hits_total", c, "count", "counter", "缓存命中次数", "coredns_cache_hits_total 缓存命中计数", "server", "instance");
        add("coredns.cache_misses_total", c, "count", "counter", "缓存未命中次数", "coredns_cache_misses_total 缓存未命中计数", "server", "instance");
        add("coredns.cache_hit_rate", c, "req/s", "gauge", "缓存命中速率", "每秒缓存命中次数", "instance");
        add("coredns.cache_hit_ratio", c, "ratio", "gauge", "缓存命中率", "hits / (hits + misses)", "instance");
        add("coredns.cache_entries", c, "count", "gauge", "缓存条目数", "coredns_cache_entries 当前缓存条目", "class", "server", "instance");
        add("coredns.cache_entries_success", c, "count", "gauge", "成功类缓存条目", "class=success 缓存条目", "instance");
        add("coredns.cache_entries_denial", c, "count", "gauge", "否定缓存条目", "class=denial 否定缓存条目", "instance");
        add("coredns.cache_evictions_total", c, "count", "counter", "缓存淘汰次数", "coredns_cache_evictions_total", "instance");
        add("coredns.cache_drops_total", c, "count", "counter", "缓存丢弃次数", "coredns_cache_drops_total 满缓存丢弃", "instance");
        add("coredns.cache_prefetch_total", c, "count", "counter", "缓存预取次数", "coredns_cache_prefetch_total", "instance");
        add("coredns.cache_eternal_entries", c, "count", "gauge", "永久缓存条目", "coredns_cache_eternal_entries", "instance");
        add("coredns.forward_requests_total", c, "count", "counter", "上游转发请求数", "coredns_forward_requests_total 转发到上游的请求", "to", "instance");
        add("coredns.forward_requests_rate", c, "req/s", "gauge", "上游转发速率", "每秒转发到上游的请求速率", "to", "instance");
        add("coredns.forward_request_duration_seconds", c, "s", "histogram", "上游请求时延", "coredns_forward_request_duration_seconds 上游时延", "to", "instance");
        add("coredns.forward_request_duration_p95_seconds", c, "s", "gauge", "上游请求 P95 时延", "上游请求时延 P95", "instance");
        add("coredns.forward_healthcheck_failures_total", c, "count", "counter", "上游健康检查失败", "coredns_forward_healthcheck_failures_total", "to", "instance");
        add("coredns.forward_sockets_open", c, "count", "gauge", "上游打开连接数", "coredns_forward_sockets_open 当前打开 socket 数", "to", "instance");
        add("coredns.errors_total", c, "count", "counter", "CoreDNS 内部错误数", "coredns_errors_total 插件错误计数", "type", "instance");
        add("coredns.panic_count_total", c, "count", "counter", "Panic 次数", "coredns_panic_count_total panic 计数", "instance");
        add("coredns.build_info", c, "info", "gauge", "CoreDNS 构建信息", "coredns_build_info 版本信息指标", "version", "instance");
        add("coredns.ready", c, "bool", "gauge", "Ready 探针状态", "coredns_ready 就绪状态", "instance");
        add("coredns.reload_failed_total", c, "count", "counter", "配置重载失败次数", "coredns_reload_failed_total", "instance");
        add("coredns.hosts_reload_failed_total", c, "count", "counter", "Hosts 重载失败次数", "coredns_hosts_reload_failed_total", "instance");
        add("coredns.loop_detection_count_total", c, "count", "counter", "转发环路检测次数", "coredns_loop_detection_count_total", "instance");
        add("coredns.acl_dropped_requests_total", c, "count", "counter", "ACL 丢弃请求数", "coredns_acl_dropped_requests_total", "instance");
    }

    private void initGoProcess() {
        String c = "*";
        add("go.goroutines", c, "count", "gauge", "Goroutine 数量", "go_goroutines 当前 goroutine 数", "instance");
        add("go_goroutines", c, "count", "gauge", "Goroutine 数量(原名)", "go_goroutines 标准运行时指标", "instance");
        add("go.threads", c, "count", "gauge", "OS 线程数量", "go_threads 当前线程数", "instance");
        add("go.gc_duration_seconds", c, "s", "summary", "GC 停顿时长", "go_gc_duration_seconds summary", "quantile", "instance");
        add("go_gc_duration_seconds", c, "s", "summary", "GC 停顿时长(原名)", "go_gc_duration_seconds summary", "quantile", "instance");
        add("go.memstats_alloc_bytes", c, "bytes", "gauge", "堆已分配字节", "go_memstats_alloc_bytes 当前已分配堆内存", "instance");
        add("go_memstats_alloc_bytes", c, "bytes", "gauge", "堆已分配字节(原名)", "go_memstats_alloc_bytes", "instance");
        add("go.memstats_alloc_bytes_total", c, "bytes", "counter", "累计分配字节", "go_memstats_alloc_bytes_total", "instance");
        add("go.memstats_sys_bytes", c, "bytes", "gauge", "向 OS 申请内存", "go_memstats_sys_bytes", "instance");
        add("go.memstats_heap_alloc_bytes", c, "bytes", "gauge", "堆分配字节", "go_memstats_heap_alloc_bytes", "instance");
        add("go.memstats_heap_sys_bytes", c, "bytes", "gauge", "堆系统字节", "go_memstats_heap_sys_bytes", "instance");
        add("go.memstats_heap_idle_bytes", c, "bytes", "gauge", "空闲堆字节", "go_memstats_heap_idle_bytes", "instance");
        add("go.memstats_heap_inuse_bytes", c, "bytes", "gauge", "使用中堆字节", "go_memstats_heap_inuse_bytes", "instance");
        add("go.memstats_heap_released_bytes", c, "bytes", "gauge", "已释放堆字节", "go_memstats_heap_released_bytes", "instance");
        add("go.memstats_heap_objects", c, "count", "gauge", "堆对象数", "go_memstats_heap_objects", "instance");
        add("go.memstats_next_gc_bytes", c, "bytes", "gauge", "下次 GC 阈值", "go_memstats_next_gc_bytes", "instance");
        add("go.memstats_mallocs_total", c, "count", "counter", "Malloc 次数", "go_memstats_mallocs_total", "instance");
        add("go.memstats_frees_total", c, "count", "counter", "Free 次数", "go_memstats_frees_total", "instance");
        add("go.memstats_num_gc", c, "count", "gauge", "GC 执行次数", "go_memstats_num_gc", "instance");
        add("go.info", c, "info", "gauge", "Go 版本信息", "go_info 运行时版本标签", "version", "instance");
        add("process.cpu_seconds_total", c, "s", "counter", "进程 CPU 时间", "process_cpu_seconds_total 累计 CPU 秒数", "instance");
        add("process_cpu_seconds_total", c, "s", "counter", "进程 CPU 时间(原名)", "process_cpu_seconds_total", "instance");
        add("process_cpu", c, "s", "counter", "进程 CPU 时间(简写)", "process_cpu_seconds_total", "instance");
        add("process.resident_memory_bytes", c, "bytes", "gauge", "常驻内存大小", "process_resident_memory_bytes RSS", "instance");
        add("process_resident_memory_bytes", c, "bytes", "gauge", "常驻内存大小(原名)", "process_resident_memory_bytes", "instance");
        add("process_resident_memory", c, "bytes", "gauge", "常驻内存大小(简写)", "process_resident_memory_bytes", "instance");
        add("process.virtual_memory_bytes", c, "bytes", "gauge", "虚拟内存大小", "process_virtual_memory_bytes", "instance");
        add("process.open_fds", c, "count", "gauge", "打开文件描述符数", "process_open_fds 当前打开 FD 数", "instance");
        add("process.max_fds", c, "count", "gauge", "最大文件描述符数", "process_max_fds FD 上限", "instance");
        add("process.start_time_seconds", c, "s", "gauge", "进程启动时间戳", "process_start_time_seconds", "instance");
        add("process.uptime_seconds", c, "s", "gauge", "进程运行时长", "当前时间与启动时间差", "instance");
    }

    public List<Map<String, Object>> all() {
        return new ArrayList<>(items);
    }

    public Map<String, Object> get(String code) {
        Map<String, Object> item = code == null ? null : byCode.get(code);
        return item == null ? null : new LinkedHashMap<>(item);
    }

    public boolean contains(String code) {
        return code != null && byCode.containsKey(code);
    }

    public String componentOf(String code) {
        Map<String, Object> item = byCode.get(code);
        return item == null ? null : String.valueOf(item.get("component_type"));
    }

    public String unitOf(String code, String fallback) {
        Map<String, Object> item = byCode.get(code);
        return item == null ? fallback : String.valueOf(item.get("unit"));
    }

    public String nameOf(String code, String fallback) {
        Map<String, Object> item = byCode.get(code);
        return item == null ? fallback : String.valueOf(item.get("name"));
    }

    public Map<String, Object> query(String componentType, String keyword) {
        String normalized = componentType == null || componentType.isBlank()
                ? null : ComponentTypes.normalize(componentType.trim());
        if (componentType != null && !componentType.isBlank() && normalized == null) {
            throw com.kubepilot.server.error.FeatureException.badRequest("Invalid component_type: " + componentType);
        }
        String kw = keyword == null ? null : keyword.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> filtered = new ArrayList<>();
        Map<String, Integer> familyCounts = new TreeMap<>();
        for (Map<String, Object> item : items) {
            String ic = String.valueOf(item.get("component_type"));
            if (normalized != null && !normalized.equals("*") && !ic.equals(normalized) && !"*".equals(ic)) {
                continue;
            }
            if (kw != null && !kw.isEmpty()) {
                String code = String.valueOf(item.get("code")).toLowerCase(Locale.ROOT);
                String name = String.valueOf(item.get("name")).toLowerCase(Locale.ROOT);
                String desc = String.valueOf(item.get("description")).toLowerCase(Locale.ROOT);
                if (!code.contains(kw) && !name.contains(kw) && !desc.contains(kw)) {
                    continue;
                }
            }
            filtered.add(new LinkedHashMap<>(item));
            String code = String.valueOf(item.get("code"));
            int dot = code.indexOf('.');
            String prefix = dot > 0 ? code.substring(0, dot) : code;
            familyCounts.merge(prefix, 1, Integer::sum);
        }
        List<Map<String, Object>> families = new ArrayList<>();
        familyCounts.forEach((prefix, count) -> {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("prefix", prefix);
            f.put("count", count);
            families.add(f);
        });
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", filtered);
        result.put("total", filtered.size());
        result.put("families", families);
        return result;
    }
}
