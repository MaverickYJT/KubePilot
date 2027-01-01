package com.kubepilot.server.f1;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import org.springframework.stereotype.Component;

@Component
public class TemplateResourceRenderer {
    public static final String LABEL_MANAGED_BY = "app.kubernetes.io/managed-by";
    public static final String LABEL_DIGEST = "kubepilot.io/config-digest";
    public static final String LABEL_COMPONENT = "kubepilot.io/component-type";
    public static final String LABEL_BINDING = "kubepilot.io/binding-id";
    public static final String ANNOTATION_DIGEST = "kubepilot.io/config-digest";
    public static final String TOKEN_FILE = "/var/run/secrets/kubernetes.io/serviceaccount/token";
    public static final String CA_FILE = "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt";

    private final ObservabilityProperties properties;
    private final MappingService mappingService;
    private final MetricCodeCatalog catalog;

    public TemplateResourceRenderer(ObservabilityProperties properties,
                                    MappingService mappingService,
                                    MetricCodeCatalog catalog) {
        this.properties = properties;
        this.mappingService = mappingService;
        this.catalog = catalog;
    }

    public Map<String, Object> defaultParams(String componentType) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("metrics_path", "/metrics");
        params.put("interval", "30s");
        params.put("timeout", "10s");
        params.put("scheme", ComponentTypes.defaultScheme(componentType));
        params.put("port", ComponentTypes.defaultPort(componentType));
        params.put("target_port", ComponentTypes.defaultTargetPort(componentType));
        switch (componentType) {
            case ComponentTypes.APISERVER -> {
                params.put("namespace", "default");
                params.put("port_name", "https");
                params.put("scheme", "https");
                params.put("selector_labels", mapOf("component", "apiserver", "provider", "kubernetes"));
                params.put("bearer_token_file", TOKEN_FILE);
                params.put("ca_file", CA_FILE);
                params.put("insecure_skip_verify", true);
            }
            case ComponentTypes.ETCD -> {
                params.put("namespace", "kube-system");
                params.put("port_name", "http-metrics");
                params.put("scheme", "http");
                params.put("selector_labels", mapOf("app", "kubepilot-etcd-metrics"));
            }
            case ComponentTypes.SCHEDULER -> {
                params.put("namespace", "kube-system");
                params.put("port_name", "https-metrics");
                params.put("scheme", "https");
                params.put("selector_labels", mapOf("app", "kubepilot-kube-scheduler-metrics"));
                params.put("insecure_skip_verify", true);
            }
            case ComponentTypes.CONTROLLER_MANAGER -> {
                params.put("namespace", "kube-system");
                params.put("port_name", "https-metrics");
                params.put("scheme", "https");
                params.put("selector_labels", mapOf("app", "kubepilot-kube-controller-manager-metrics"));
                params.put("insecure_skip_verify", true);
            }
            case ComponentTypes.COREDNS -> {
                params.put("namespace", "kube-system");
                params.put("port_name", "metrics");
                params.put("scheme", "http");
                params.put("selector_labels", mapOf("k8s-app", "kube-dns"));
            }
            default -> params.put("namespace", "kube-system");
        }
        return params;
    }

    public Map<String, Object> mergeParams(String componentType, Map<String, Object> base,
                                           Map<String, Object> override) {
        Map<String, Object> merged = defaultParams(componentType);
        if (base != null) {
            merged.putAll(base);
        }
        if (override != null) {
            override.forEach((k, v) -> {
                if (v != null) {
                    merged.put(k, v);
                }
            });
        }
        return merged;
    }

    public Map<String, Object> render(String componentType,
                                      List<String> metricCodes,
                                      List<Long> mappingIds,
                                      Map<String, Object> params,
                                      Map<String, String> extraLabels) {
        String normalizedComponent = ComponentTypes.require(componentType);
        List<String> codes = metricCodes == null ? List.of() : metricCodes;
        List<Long> pinnedIds = mappingIds == null ? List.of() : mappingIds;
        List<Map<String, Object>> pinnedRows = mappingService.findByIds(pinnedIds);
        List<Long> missingPinnedIds = new ArrayList<>();
        for (Long id : pinnedIds) {
            boolean found = pinnedRows.stream().anyMatch(r -> ((Number) r.get("id")).longValue() == id);
            if (!found) {
                missingPinnedIds.add(id);
            }
        }

        List<Map<String, Object>> coverage = new ArrayList<>();
        Map<String, String> promqlMap = new LinkedHashMap<>();
        List<String> uncovered = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> mappedCodes = new ArrayList<>();

        for (String code : codes) {
            Map<String, Object> chosen = null;
            if (!pinnedIds.isEmpty()) {
                for (Map<String, Object> row : pinnedRows) {
                    if (code.equals(row.get("target_metric_code"))) {
                        chosen = row;
                        break;
                    }
                }
            }
            if (chosen == null) {
                chosen = mappingService.findPublishedMapping(code, normalizedComponent);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("metric_code", code);
            boolean mapped = chosen != null;
            item.put("mapped", mapped);
            item.put("mapping_id", chosen == null ? null : chosen.get("id"));
            String expr = chosen == null ? "" : mappingService.effectivePromql(chosen, Map.of());
            item.put("promql", expr);
            coverage.add(item);
            if (mapped) {
                promqlMap.put(code, expr);
                mappedCodes.add(code);
            } else {
                uncovered.add(code);
                warnings.add("Metric code has no published mapping: " + code);
            }
        }
        if (!missingPinnedIds.isEmpty()) {
            warnings.add("Pinned mapping_ids not found: " + missingPinnedIds);
        }

        String monitoringNs = params.get("monitoring_namespace") != null
                && !String.valueOf(params.get("monitoring_namespace")).isBlank()
                ? String.valueOf(params.get("monitoring_namespace"))
                : properties.getMonitoringNamespace();

        List<Map<String, Object>> resources = buildResources(normalizedComponent, params, monitoringNs, "");

        Map<String, Object> digestBasis = new LinkedHashMap<>();
        digestBasis.put("component_type", normalizedComponent);
        digestBasis.put("params", stripVolatileParams(params));
        digestBasis.put("metrics", codes);
        digestBasis.put("coverage", coverage.stream().map(c -> List.of(
                String.valueOf(c.get("metric_code")), String.valueOf(c.get("mapping_id")))).toList());
        digestBasis.put("resources", resources);
        String digest = FeatureJson.digest(digestBasis);

        Map<String, String> labelsForResources = new LinkedHashMap<>();
        labelsForResources.put(LABEL_MANAGED_BY, "kubepilot");
        labelsForResources.put(LABEL_DIGEST, digestLabelValue(digest));
        labelsForResources.put(LABEL_COMPONENT, normalizedComponent);
        labelsForResources.put(LABEL_BINDING, extraLabels != null && extraLabels.containsKey(LABEL_BINDING)
                ? extraLabels.get(LABEL_BINDING) : normalizedComponent);
        if (extraLabels != null) {
            extraLabels.forEach(labelsForResources::put);
        }

        for (Map<String, Object> resource : resources) {
            Map<String, Object> metadata = FeatureJson.asMap(resource.get("metadata"));
            Map<String, Object> labels = new LinkedHashMap<>(FeatureJson.asMap(metadata.get("labels")));
            labels.putAll(labelsForResources);
            metadata.put("labels", labels);
            Map<String, Object> annotations = new LinkedHashMap<>(
                    FeatureJson.asMap(metadata.get("annotations")));
            annotations.put(ANNOTATION_DIGEST, digest);
            metadata.put("annotations", annotations);
            resource.put("metadata", metadata);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("valid", uncovered.isEmpty());
        result.put("component_type", normalizedComponent);
        result.put("coverage", coverage);
        result.put("uncovered_metrics", uncovered);
        result.put("promql", promqlMap);
        List<Map<String, Object>> scrapeConfigs = new ArrayList<>();
        Map<String, Object> sc = new LinkedHashMap<>();
        sc.put("job_name", "kubepilot-" + normalizedComponent);
        sc.put("metrics_path", FeatureJson.string(params.get("metrics_path"), "/metrics"));
        sc.put("scheme", FeatureJson.string(params.get("scheme"), "http"));
        sc.put("interval", FeatureJson.string(params.get("interval"), "30s"));
        sc.put("metrics", mappedCodes);
        scrapeConfigs.add(sc);
        result.put("scrape_configs", scrapeConfigs);
        result.put("resources", resources);
        result.put("digest", digest);
        result.put("warnings", warnings);
        return result;
    }

    public Map<String, Object> renderForBinding(Map<String, Object> templateView,
                                                Map<String, Object> paramsOverride,
                                                String bindingKeyLabel) {
        String componentType = (String) templateView.get("component_type");
        Map<String, Object> params = mergeParams(componentType,
                FeatureJson.asMap(templateView.get("params")),
                paramsOverride == null ? Map.of() : paramsOverride);
        Map<String, String> extra = new LinkedHashMap<>();
        if (bindingKeyLabel != null && !bindingKeyLabel.isBlank()) {
            extra.put(LABEL_BINDING, bindingKeyLabel);
        }
        return render(componentType, FeatureJson.stringList(templateView.get("metrics")),
                FeatureJson.asList(templateView.get("mapping_ids")).stream()
                        .map(o -> FeatureJson.longValue(o, 0L)).filter(id -> id > 0).toList(),
                params, extra);
    }

    private static String digestLabelValue(String digest) {
        return digest != null && digest.length() > 32 ? digest.substring(0, 32) : String.valueOf(digest == null ? "" : digest);
    }

    private List<Map<String, Object>> buildResources(String componentType,
                                                     Map<String, Object> params,
                                                     String monitoringNs,
                                                     String digest) {
        List<Map<String, Object>> resources = new ArrayList<>();
        Map<String, String> commonLabels = new LinkedHashMap<>();
        commonLabels.put(LABEL_MANAGED_BY, "kubepilot");
        commonLabels.put(LABEL_DIGEST, digestLabelValue(digest));
        commonLabels.put(LABEL_COMPONENT, componentType);

        String targetNs = FeatureJson.string(params.get("namespace"), defaultTargetNamespace(componentType));
        String interval = durationOrDefault(params.get("interval"), "30s");
        String timeout = durationOrDefault(params.get("timeout"), "10s");
        String path = FeatureJson.string(params.get("metrics_path"), "/metrics");
        String scheme = FeatureJson.string(params.get("scheme"), ComponentTypes.defaultScheme(componentType));
        String portName = FeatureJson.string(params.get("port_name"), defaultPortName(componentType));

        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("port", portName);
        endpoint.put("path", path);
        endpoint.put("interval", interval);
        endpoint.put("scrapeTimeout", timeout);
        endpoint.put("scheme", scheme);

        if ("https".equalsIgnoreCase(scheme) || params.get("ca_file") != null
                || params.get("insecure_skip_verify") != null || params.get("server_name") != null) {
            Map<String, Object> tls = new LinkedHashMap<>();
            boolean insecure = FeatureJson.bool(params.get("insecure_skip_verify"),
                    !ComponentTypes.COREDNS.equals(componentType));
            tls.put("insecureSkipVerify", insecure);
            String caFile = FeatureJson.string(params.get("ca_file"), "");
            if (!caFile.isBlank() && !insecure) {
                tls.put("caFile", caFile);
            } else if (!caFile.isBlank() && !CA_FILE.equals(caFile)) {
                tls.put("caFile", caFile);
            }
            String serverName = FeatureJson.string(params.get("server_name"), "");
            if (!serverName.isBlank()) {
                tls.put("serverName", serverName);
            }
            endpoint.put("tlsConfig", tls);
        }
        String tokenFile = FeatureJson.string(params.get("bearer_token_file"), "");
        if (!tokenFile.isBlank()) {
            endpoint.put("bearerTokenFile", tokenFile);
        }
        if (params.get("relabelings") != null) {
            endpoint.put("relabelings", FeatureJson.asList(params.get("relabelings")));
        }

        if (ComponentTypes.ETCD.equals(componentType)
                || ComponentTypes.SCHEDULER.equals(componentType)
                || ComponentTypes.CONTROLLER_MANAGER.equals(componentType)) {
            String svcName = serviceNameFor(componentType);
            String svcNs = FeatureJson.string(params.get("service_namespace"), "kube-system");
            int svcPort = FeatureJson.integer(params.get("port"), ComponentTypes.defaultPort(componentType));
            int targetPort = FeatureJson.integer(params.get("target_port"), ComponentTypes.defaultTargetPort(componentType));

            Map<String, Object> svcLabels = new LinkedHashMap<>(commonLabels);
            svcLabels.put("app", svcName);
            Map<String, Object> svcMeta = new LinkedHashMap<>();
            svcMeta.put("name", svcName);
            svcMeta.put("namespace", svcNs);
            svcMeta.put("labels", svcLabels);
            svcMeta.put("annotations", mapOf(ANNOTATION_DIGEST, digest));

            Map<String, Object> svcSelector = new LinkedHashMap<>();
            svcSelector.put("component", componentType);
            if (params.get("service_selector") instanceof Map<?, ?> ss) {
                svcSelector.putAll(FeatureJson.asMap(ss));
            }
            Map<String, Object> portSpec = new LinkedHashMap<>();
            portSpec.put("name", portName);
            portSpec.put("port", svcPort);
            portSpec.put("targetPort", targetPort);
            portSpec.put("protocol", "TCP");

            Map<String, Object> svcSpec = new LinkedHashMap<>();
            svcSpec.put("selector", svcSelector);
            svcSpec.put("ports", List.of(portSpec));
            svcSpec.put("type", "ClusterIP");

            Map<String, Object> svc = new LinkedHashMap<>();
            svc.put("apiVersion", "v1");
            svc.put("kind", "Service");
            svc.put("metadata", svcMeta);
            svc.put("spec", svcSpec);
            resources.add(svc);

            Map<String, Object> selectorLabels = new LinkedHashMap<>();
            selectorLabels.put("app", svcName);
            resources.add(serviceMonitor(componentType, monitoringNs, selectorLabels, targetNs, endpoint));
        } else {
            Map<String, Object> selectorLabels = new LinkedHashMap<>();
            if (params.get("selector_labels") instanceof Map<?, ?> sl) {
                FeatureJson.asMap(sl).forEach((k, v) -> selectorLabels.put(k, String.valueOf(v)));
            }
            if (selectorLabels.isEmpty()) {
                selectorLabels.putAll(defaultSelectorLabels(componentType));
            }
            resources.add(serviceMonitor(componentType, monitoringNs, selectorLabels, targetNs, endpoint));
        }
        return resources;
    }

    private Map<String, Object> serviceMonitor(String componentType, String monitoringNs,
                                               Map<String, Object> selectorLabels,
                                               String targetNs,
                                               Map<String, Object> endpoint) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", FeatureJson.k8sName("kubepilot-" + componentType + "-metrics"));
        meta.put("namespace", monitoringNs);
        meta.put("labels", new LinkedHashMap<>(Map.of()));

        Map<String, Object> selector = new LinkedHashMap<>();
        selector.put("matchLabels", selectorLabels);
        Map<String, Object> nsSelector = new LinkedHashMap<>();
        nsSelector.put("matchNames", List.of(targetNs));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("selector", selector);
        spec.put("namespaceSelector", nsSelector);
        spec.put("endpoints", List.of(endpoint));

        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("apiVersion", "monitoring.coreos.com/v1");
        sm.put("kind", "ServiceMonitor");
        sm.put("metadata", meta);
        sm.put("spec", spec);
        return sm;
    }

    public static String serviceNameFor(String componentType) {
        return switch (componentType) {
            case ComponentTypes.ETCD -> "kubepilot-etcd-metrics";
            case ComponentTypes.SCHEDULER -> "kubepilot-kube-scheduler-metrics";
            case ComponentTypes.CONTROLLER_MANAGER -> "kubepilot-kube-controller-manager-metrics";
            default -> FeatureJson.k8sName("kubepilot-" + componentType + "-metrics");
        };
    }

    private Map<String, Object> defaultSelectorLabels(String componentType) {
        return defaultParams(componentType).entrySet().stream()
                .filter(e -> "selector_labels".equals(e.getKey()))
                .map(e -> FeatureJson.asMap(e.getValue()))
                .findFirst().orElseGet(LinkedHashMap::new);
    }

    private String defaultTargetNamespace(String componentType) {
        return FeatureJson.string(defaultParams(componentType).get("namespace"), "kube-system");
    }

    private String defaultPortName(String componentType) {
        return FeatureJson.string(defaultParams(componentType).get("port_name"), "metrics");
    }

    private String durationOrDefault(Object value, String fallback) {
        if (value == null || String.valueOf(value).isBlank()) {
            return fallback;
        }
        String s = String.valueOf(value).trim();
        if (s.matches("\\d+")) {
            return s + "s";
        }
        return s;
    }

    private Map<String, Object> stripVolatileParams(Map<String, Object> params) {
        Map<String, Object> copy = new LinkedHashMap<>(params);
        copy.remove("monitoring_namespace");
        return copy;
    }

    private Map<String, Object> mapOf(String... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }
}
