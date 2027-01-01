package com.kubepilot.server.f1;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.kubepilot.server.error.FeatureException;

public final class ComponentTypes {
    public static final String APISERVER = "kube-apiserver";
    public static final String ETCD = "etcd";
    public static final String SCHEDULER = "kube-scheduler";
    public static final String CONTROLLER_MANAGER = "kube-controller-manager";
    public static final String COREDNS = "coredns";

    public static final List<String> ALL = List.of(
            APISERVER, ETCD, SCHEDULER, CONTROLLER_MANAGER, COREDNS);

    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("kube-apiserver", APISERVER),
            Map.entry("apiserver", APISERVER),
            Map.entry("kube_apiserver", APISERVER),
            Map.entry("kubernetes-apiserver", APISERVER),
            Map.entry("api-server", APISERVER),
            Map.entry("etcd", ETCD),
            Map.entry("scheduler", SCHEDULER),
            Map.entry("kube-scheduler", SCHEDULER),
            Map.entry("kube_scheduler", SCHEDULER),
            Map.entry("controller-manager", CONTROLLER_MANAGER),
            Map.entry("controller_manager", CONTROLLER_MANAGER),
            Map.entry("kube-controller-manager", CONTROLLER_MANAGER),
            Map.entry("kube_controller_manager", CONTROLLER_MANAGER),
            Map.entry("coredns", COREDNS),
            Map.entry("kube-dns", COREDNS),
            Map.entry("kube_dns", COREDNS));

    private ComponentTypes() {
    }

    public static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String key = raw.trim().toLowerCase(Locale.ROOT);
        if (key.isEmpty()) {
            return null;
        }
        if ("*".equals(key) || "all".equals(key)) {
            return "*";
        }
        return ALIASES.get(key);
    }

    public static String require(String raw) {
        String normalized = normalize(raw);
        if (normalized == null || "*".equals(normalized)) {
            throw FeatureException.badRequest("Invalid component_type: " + raw
                    + ", expected one of " + ALL);
        }
        return normalized;
    }

    public static String displayName(String canonical) {
        return switch (canonical) {
            case APISERVER -> "Kubernetes API Server";
            case ETCD -> "etcd";
            case SCHEDULER -> "Kubernetes Scheduler";
            case CONTROLLER_MANAGER -> "Kubernetes Controller Manager";
            case COREDNS -> "CoreDNS";
            default -> canonical;
        };
    }

    public static String description(String canonical) {
        return switch (canonical) {
            case APISERVER -> "Kubernetes API 网关请求量、时延、并发与 workqueue 指标";
            case ETCD -> "etcd 领导选举、提案、Raft、WAL fsync 与数据库大小指标";
            case SCHEDULER -> "调度器调度吞吐、调度时延、队列与 Pending Pod 指标";
            case CONTROLLER_MANAGER -> "控制器管理器 workqueue 与 Leader Election 指标";
            case COREDNS -> "CoreDNS DNS 请求/响应、缓存命中率与上游转发指标";
            default -> "";
        };
    }

    public static int defaultPort(String canonical) {
        return switch (canonical) {
            case APISERVER -> 6443;
            case ETCD -> 2381;
            case SCHEDULER -> 10259;
            case CONTROLLER_MANAGER -> 10257;
            case COREDNS -> 9153;
            default -> 9153;
        };
    }

    public static String defaultScheme(String canonical) {
        return switch (canonical) {
            case APISERVER, SCHEDULER, CONTROLLER_MANAGER -> "https";
            default -> "http";
        };
    }

    public static int defaultTargetPort(String canonical) {
        return switch (canonical) {
            case APISERVER -> 6443;
            case ETCD -> 2381;
            case SCHEDULER -> 10259;
            case CONTROLLER_MANAGER -> 10257;
            case COREDNS -> 9153;
            default -> 9153;
        };
    }
}
