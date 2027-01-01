package com.kubepilot.server.f2.strategy;

import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
public class PodMonitorRenderer {
    private final ObservabilityProperties properties;

    public PodMonitorRenderer(ObservabilityProperties properties) {
        this.properties = properties;
    }

    public String monitorNamespace() {
        return properties.getMonitoringNamespace();
    }

    public String monitorName(String namespace, String podName, String podUid, String bindingKey) {
        String ns = dnsPart(namespace, 14);
        String pod = dnsPart(podName, 20);
        String uidSuffix = podUid != null && podUid.length() >= 6
                ? podUid.substring(0, 6).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "0")
                : FeatureJson.digest(bindingKey).substring(0, 6);
        String base = ("kp-pm-" + ns + "-" + pod + "-" + uidSuffix).replaceAll("[^a-z0-9-]", "-")
                .replaceAll("-+", "-").replaceAll("^-|-$", "");
        if (base.length() > 63) {
            base = base.substring(0, 63).replaceAll("-+$", "");
        }
        return base;
    }

    public String bindingKeyOf(String podUid) {
        return "pod:" + podUid;
    }

    /**
     * Renders a complete PodMonitor K8s object. Labels/spec snapshot are deterministic for given inputs.
     */
    public Map<String, Object> render(Map<String, Object> profile, Map<String, Object> template,
                                      Map<String, Object> mappingParams, Map<String, Object> livePod) {
        String ns = FeatureJson.string(profile.get("namespace"), "");
        String podName = FeatureJson.string(profile.get("pod_name"), "");
        String podUid = FeatureJson.string(profile.get("pod_uid"), "");
        String appType = FeatureJson.string(profile.get("app_type"), "UNKNOWN").toUpperCase(Locale.ROOT);
        String bindingKey = bindingKeyOf(podUid);
        String monitorName = monitorName(ns, podName, podUid, bindingKey);
        String monitorNs = monitorNamespace();

        Map<String, Object> scrape = new LinkedHashMap<>(FeatureJson.asMap(template.get("scrape_config")));
        for (Map.Entry<String, Object> e : mappingParams.entrySet()) {
            if (e.getValue() != null) {
                scrape.put(e.getKey(), e.getValue());
            }
        }

        int targetPort = resolvePort(profile, scrape, livePod);
        String path = FeatureJson.string(profile.get("metrics_path"), "");
        if (path.isBlank() || "/".equals(path)) {
            path = FeatureJson.string(scrape.get("path"), "/metrics");
        }
        if (path.isBlank()) {
            path = "/metrics";
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String scheme = FeatureJson.string(profile.get("protocol"), "").trim();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            scheme = FeatureJson.string(scrape.get("scheme"), "http");
        }
        String interval = FeatureJson.string(scrape.get("interval"), "30s");
        String timeout = FeatureJson.string(scrape.get("timeout"), "10s");

        Map<String, String> matchLabels = selectStableLabels(profile, livePod);

        List<Map<String, Object>> relabelings = new ArrayList<>();
        Map<String, Object> keep = new LinkedHashMap<>();
        keep.put("sourceLabels", List.of("__meta_kubernetes_pod_name"));
        keep.put("regex", podName);
        keep.put("action", "keep");
        relabelings.add(keep);

        Map<String, Object> endpoint = new LinkedHashMap<>();
        endpoint.put("targetPort", targetPort);
        endpoint.put("path", path);
        endpoint.put("scheme", scheme);
        endpoint.put("interval", interval);
        endpoint.put("scrapeTimeout", timeout);
        endpoint.put("relabelings", relabelings);

        Map<String, Object> selector = new LinkedHashMap<>();
        selector.put("matchLabels", matchLabels);

        Map<String, Object> namespaceSelector = new LinkedHashMap<>();
        namespaceSelector.put("matchNames", List.of(ns));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("namespaceSelector", namespaceSelector);
        spec.put("selector", selector);
        spec.put("podMetricsEndpoints", List.of(endpoint));
        spec.put("podTargetLabels", List.of("app", "app.kubernetes.io/name"));

        Map<String, Object> desiredInput = new LinkedHashMap<>();
        desiredInput.put("monitor_namespace", monitorNs);
        desiredInput.put("monitor_name", monitorName);
        desiredInput.put("pod_uid", podUid);
        desiredInput.put("spec", spec);
        String desiredDigest = FeatureJson.digest(desiredInput);

        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("app.kubernetes.io/managed-by", "kubepilot");
        labels.put("managed-by", "kubepilot");
        labels.put("kubepilot.io/monitor-kind", "pod-binding");
        labels.put("kubepilot.io/component-type", sanitizeLabelValue(appType, 40));
        labels.put("kubepilot.io/pod-uid", sanitizeLabelValue(podUid, 63));
        labels.put("kubepilot.io/binding-key", FeatureJson.digest(bindingKey).substring(0, 16));
        labels.put("kubepilot.io/config-digest", desiredDigest.substring(0, 32));

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", monitorName);
        metadata.put("namespace", monitorNs);
        metadata.put("labels", labels);

        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("apiVersion", "monitoring.coreos.com/v1");
        obj.put("kind", "PodMonitor");
        obj.put("metadata", metadata);
        obj.put("spec", spec);

        Map<String, Object> renderedBundle = new LinkedHashMap<>();
        renderedBundle.put("object", obj);
        renderedBundle.put("digest", desiredDigest);
        return renderedBundle;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> selectStableLabels(Map<String, Object> profile, Map<String, Object> livePod) {
        Map<String, Object> podLabels = FeatureJson.asMap(profile.get("labels"));
        if (livePod != null && !FeatureJson.asMap(livePod.get("labels")).isEmpty()) {
            podLabels = FeatureJson.asMap(livePod.get("labels"));
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (String preferred : List.of("app", "app.kubernetes.io/name")) {
            Object v = podLabels.get(preferred);
            if (v != null && isValidLabelValue(String.valueOf(v))) {
                out.put(preferred, String.valueOf(v));
                break;
            }
        }
        if (out.isEmpty()) {
            for (Map.Entry<String, Object> e : podLabels.entrySet()) {
                String k = e.getKey();
                if (k == null || k.startsWith("kube") || k.startsWith("k8s") || k.startsWith("pod-template")
                        || k.startsWith("controller-revision") || k.startsWith("statefulset") || k.startsWith("apps.kubernetes")) {
                    continue;
                }
                if (e.getValue() != null && isValidLabelValue(String.valueOf(e.getValue()))) {
                    out.put(k, String.valueOf(e.getValue()));
                    if (out.size() >= 1) {
                        break;
                    }
                }
            }
        }
        return out;
    }

    private int resolvePort(Map<String, Object> profile, Map<String, Object> scrape, Map<String, Object> livePod) {
        Object portOverride = scrape.get("port");
        if (portOverride != null && !String.valueOf(portOverride).isBlank()) {
            int p = FeatureJson.integer(portOverride, 0);
            if (p > 0 && p <= 65535) {
                return p;
            }
        }
        Object mgmt = profile.get("management_port");
        if (mgmt != null && FeatureJson.integer(mgmt, 0) > 0) {
            return FeatureJson.integer(mgmt, 8080);
        }
        for (Object p : FeatureJson.asList(profile.get("ports"))) {
            int v = portNumberOf(p);
            if (v > 0 && v <= 65535) {
                return v;
            }
        }
        if (livePod != null) {
            for (Object cObj : FeatureJson.asList(livePod.get("containers"))) {
                for (Object p : FeatureJson.asList(FeatureJson.asMap(cObj).get("ports"))) {
                    int v = portNumberOf(p);
                    if (v > 0 && v <= 65535) {
                        return v;
                    }
                }
            }
        }
        return 8080;
    }

    private static int portNumberOf(Object p) {
        if (p instanceof Number n) {
            return n.intValue();
        }
        if (p instanceof Map<?, ?>) {
            Map<String, Object> m = FeatureJson.asMap(p);
            int v = FeatureJson.integer(m.get("container_port"), 0);
            return v > 0 ? v : FeatureJson.integer(m.get("port"), 0);
        }
        return FeatureJson.integer(p, 0);
    }

    private static String dnsPart(String raw, int maxLen) {
        String v = raw == null ? "" : raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]", "-")
                .replaceAll("-+", "-").replaceAll("^-|-$", "");
        if (v.isEmpty()) {
            v = "x";
        }
        return v.length() <= maxLen ? v : v.substring(0, maxLen).replaceAll("-+$", "");
    }

    private static String sanitizeLabelValue(String raw, int maxLen) {
        String v = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9_.-]", "");
        if (v.length() > maxLen) {
            v = v.substring(0, maxLen);
        }
        return v.isEmpty() ? "unknown" : v;
    }

    private static boolean isValidLabelValue(String v) {
        return !v.isEmpty() && v.length() <= 63 && v.matches("[A-Za-z0-9]([A-Za-z0-9_.-]*[A-Za-z0-9])?");
    }
}
