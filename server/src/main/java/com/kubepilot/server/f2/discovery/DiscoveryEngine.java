package com.kubepilot.server.f2.discovery;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.KubernetesRequestException;
import com.kubepilot.server.error.KubernetesUnavailableException;
import com.kubepilot.server.observability.FeatureJson;
import org.springframework.stereotype.Component;

/**
 * Pure matching & profile recognition engine. Database persistence is handled by services.
 *
 * metadata_mapping format:
 * { "version": [{"source":"image","regex":"app-([0-9.]+)","group":1}, ...],
 *   "framework": [{"source":"command","regex":"spring-boot","value":"spring-boot"}] }
 */
@Component
public class DiscoveryEngine {
    private final ScriptPolicy scriptPolicy;
    private final ProbeParser probeParser;
    private final CollectorClient collectorClient;

    private static final Pattern JAR_VERSION = Pattern.compile("([A-Za-z0-9._-]+)-([0-9]+\\.[0-9][0-9A-Za-z._-]*)\\.jar");
    private static final Pattern VERSION_LABEL_KEYS = Pattern.compile("(?i)^(version|app\\.version|app\\.kubernetes\\.io/version)$");
    private static final Pattern SERVER_PORT_PATTERN = Pattern.compile("(?:-Dserver\\.port|--server\\.port)(?:=|\\s+)(\\d{1,5})");
    private static final Pattern MGMT_PORT_PATTERN = Pattern.compile(
            "(?:-Dmanagement\\.server\\.port|--management\\.server\\.port)(?:=|\\s+)(\\d{1,5})");
    private static final Pattern SHORT_PORT_PATTERN = Pattern.compile("(?:^|\\s)-p[ =](\\d{1,5})(?:\\s|$)");
    private static final Pattern THS_INDICATOR = Pattern.compile("(?i)tonghttpserver|ths5|ths6|(^|[^a-z0-9])ths([^a-z0-9]|$)");
    private static final Pattern TONGWEB_INDICATOR = Pattern.compile("(?i)tongweb|tweb");
    private static final Pattern SPRING_INDICATOR = Pattern.compile("(?i)spring-boot|BOOT-INF|springframework");
    private static final Pattern TOMCAT_INDICATOR = Pattern.compile("(?i)catalina|tomcat");
    private static final Pattern JAVA_INDICATOR = Pattern.compile("(?i)(^|[/\\s])java(\\s|$)|openjdk|\\bjdk\\b");

    public record MatchOutcome(boolean matched, String reason, Map<String, Object> container) {
    }

    public DiscoveryEngine(ScriptPolicy scriptPolicy, ProbeParser probeParser, CollectorClient collectorClient) {
        this.scriptPolicy = scriptPolicy;
        this.probeParser = probeParser;
        this.collectorClient = collectorClient;
    }

    public Map<String, Object> matchConditionsOf(Map<String, Object> rule) {
        if (rule.get("match_conditions") instanceof Map<?, ?> || rule.get("match_conditions") instanceof String) {
            return FeatureJson.asMap(rule.get("match_conditions") instanceof String
                    ? FeatureJson.map((String) rule.get("match_conditions")) : rule.get("match_conditions"));
        }
        if (rule.get("match_conditions_json") != null) {
            return FeatureJson.map(String.valueOf(rule.get("match_conditions_json")));
        }
        return Map.of();
    }

    public MatchOutcome match(Map<String, Object> rule, Map<String, Object> pod) {
        Map<String, Object> cond = matchConditionsOf(rule);
        String namespace = FeatureJson.string(pod.get("namespace"), "");
        List<String> namespaces = FeatureJson.stringList(cond.get("namespaces"));
        if (!namespaces.isEmpty() && !namespaces.contains(namespace)) {
            return new MatchOutcome(false, "namespace '" + namespace + "' not in rule namespaces", null);
        }
        String nsRegex = FeatureJson.string(cond.get("namespaces_regex"), "");
        if (!nsRegex.isEmpty() && !safeFind(nsRegex, namespace)) {
            return new MatchOutcome(false, "namespace does not match namespaces_regex", null);
        }

        Map<String, Object> labels = FeatureJson.asMap(pod.get("labels"));
        Object labelSelObj = cond.get("label_selector");
        Map<String, Object> labelSelector = labelSelObj instanceof String s ? parsePairs(s) : FeatureJson.asMap(labelSelObj);
        for (Map.Entry<String, Object> e : labelSelector.entrySet()) {
            if (!String.valueOf(e.getValue()).equals(FeatureJson.string(labels.get(e.getKey()), null))) {
                return new MatchOutcome(false, "label selector mismatch on " + e.getKey(), null);
            }
        }

        Map<String, Object> annotations = FeatureJson.asMap(pod.get("annotations"));
        Map<String, Object> annSelector = FeatureJson.asMap(cond.get("annotation_selector"));
        for (Map.Entry<String, Object> e : annSelector.entrySet()) {
            if (!String.valueOf(e.getValue()).equals(FeatureJson.string(annotations.get(e.getKey()), null))) {
                return new MatchOutcome(false, "annotation selector mismatch on " + e.getKey(), null);
            }
        }

        Map<String, Object> envRegex = FeatureJson.asMap(cond.get("env_regex"));
        for (Map.Entry<String, Object> e : envRegex.entrySet()) {
            String regex = String.valueOf(e.getValue());
            boolean found = false;
            for (Map<String, Object> c : containers(pod)) {
                for (Object envObj : FeatureJson.asList(c.get("env"))) {
                    Map<String, Object> env = FeatureJson.asMap(envObj);
                    if (e.getKey().equals(FeatureJson.string(env.get("name"), ""))) {
                        String val = FeatureJson.string(env.get("value"), "");
                        if (safeFind(regex, val)) {
                            found = true;
                            break;
                        }
                    }
                }
                if (found) {
                    break;
                }
            }
            if (!found) {
                Map<String, Object> podEnv = FeatureJson.asMap(pod.get("env"));
                if (!safeFind(regex, FeatureJson.string(podEnv.get(e.getKey()), ""))) {
                    return new MatchOutcome(false, "env_regex mismatch on " + e.getKey(), null);
                }
            }
        }

        String imageRegex = FeatureJson.string(cond.get("image_regex"), "");
        String commandRegex = FeatureJson.string(cond.get("command_regex"), "");
        String containerNameRegex = FeatureJson.string(cond.get("container_name_regex"), "");
        boolean hasContainerCond = !imageRegex.isEmpty() || !commandRegex.isEmpty() || !containerNameRegex.isEmpty();

        String commandOrImageRegex = FeatureJson.string(cond.get("command_or_image_regex"), "");
        if (!commandOrImageRegex.isEmpty()) {
            boolean anyMatched = false;
            for (Map<String, Object> c : containers(pod)) {
                if ("POD".equals(FeatureJson.string(c.get("name"), ""))) {
                    continue;
                }
                String text = ProbeParser.joinWords(c.get("command")) + " " + ProbeParser.joinWords(c.get("args"))
                        + " " + FeatureJson.string(c.get("image"), "");
                if (safeFind(commandOrImageRegex, text.trim())) {
                    anyMatched = true;
                    break;
                }
            }
            if (!anyMatched) {
                return new MatchOutcome(false, "no container matched command_or_image_regex", null);
            }
        }

        List<Map<String, Object>> allContainers = containers(pod);
        Map<String, Object> chosen = null;
        for (Map<String, Object> c : allContainers) {
            if ("POD".equals(FeatureJson.string(c.get("name"), ""))) {
                continue;
            }
            boolean ok = true;
            if (!imageRegex.isEmpty() && !safeFind(imageRegex, FeatureJson.string(c.get("image"), ""))) {
                ok = false;
            }
            if (ok && !commandRegex.isEmpty()) {
                String cmdText = ProbeParser.joinWords(c.get("command")) + " " + ProbeParser.joinWords(c.get("args"));
                if (!safeFind(commandRegex, cmdText.trim())) {
                    ok = false;
                }
            }
            if (ok && !containerNameRegex.isEmpty()
                    && !safeFind(containerNameRegex, FeatureJson.string(c.get("name"), ""))) {
                ok = false;
            }
            if (ok) {
                chosen = c;
                break;
            }
        }
        if (hasContainerCond && chosen == null) {
            return new MatchOutcome(false, "no container matched image/command/container_name conditions", null);
        }
        if (chosen == null) {
            chosen = ProbeParser.firstContainer(pod);
        }
        return new MatchOutcome(true, "matched rule " + FeatureJson.string(rule.get("rule_key"), rule.get("name") == null ? "" : String.valueOf(rule.get("name"))) , chosen);
    }

    public Map<String, Object> discover(Map<String, Object> rule, Map<String, Object> pod) {
        return discover(rule, pod, null);
    }

    public Map<String, Object> discover(Map<String, Object> rule, Map<String, Object> pod, Map<String, Object> sample) {
        MatchOutcome mo = match(rule, pod);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("matched", mo.matched());
        result.put("match_reason", mo.reason());
        if (!mo.matched()) {
            result.put("profile", null);
            result.put("probe_results", List.of());
            result.put("fallback_used", false);
            return result;
        }

        Map<String, Object> effectivePod = sample != null && sample.get("metadata") != null
                ? mergeSampleMetadata(pod, FeatureJson.asMap(sample.get("metadata"))) : pod;
        Map<String, Object> preferred = mo.container();
        if (preferred != null) {
            String prefName = FeatureJson.string(preferred.get("name"), "");
            for (Map<String, Object> c : containers(effectivePod)) {
                if (prefName.equals(FeatureJson.string(c.get("name"), ""))) {
                    preferred = c;
                    break;
                }
            }
        }

        Map<String, Object> profile = baseProfile();
        String podUid = FeatureJson.string(effectivePod.get("uid"), FeatureJson.string(effectivePod.get("pod_uid"), ""));
        profile.put("pod_uid", podUid);
        profile.put("namespace", FeatureJson.string(effectivePod.get("namespace"), ""));
        profile.put("pod_name", FeatureJson.string(effectivePod.get("name"), FeatureJson.string(effectivePod.get("pod_name"), "")));
        profile.put("node_name", FeatureJson.string(effectivePod.get("node_name"), ""));
        profile.put("workload_kind", FeatureJson.string(effectivePod.get("workload_kind"), ""));
        profile.put("workload_name", FeatureJson.string(effectivePod.get("workload_name"), ""));
        profile.put("labels", FeatureJson.asMap(effectivePod.get("labels")));
        profile.put("annotations", FeatureJson.asMap(effectivePod.get("annotations")));
        String fp = FeatureJson.string(effectivePod.get("metadata_fingerprint"), "");
        if (fp.isBlank()) {
            fp = FeatureJson.digest(Map.of("labels", profile.get("labels"), "annotations", profile.get("annotations")));
        }
        profile.put("metadata_fingerprint", fp);
        if (FeatureJson.asList(profile.get("ports")).isEmpty()) {
            List<Integer> podPorts = new ArrayList<>();
            for (Map<String, Object> c : containers(effectivePod)) {
                for (Object portObj : FeatureJson.asList(c.get("ports"))) {
                    Map<String, Object> pm = FeatureJson.asMap(portObj);
                    Object pnum = pm.containsKey("container_port") ? pm.get("container_port") : pm.get("port");
                    if (pnum instanceof Number n && n.intValue() > 0) {
                        podPorts.add(n.intValue());
                    }
                }
            }
            if (!podPorts.isEmpty()) {
                profile.put("ports", podPorts);
            }
        }
        profile.put("image", imageOf(preferred != null ? preferred : ProbeParser.firstContainer(effectivePod)));
        profile.put("image_id", preferred != null ? FeatureJson.string(preferred.get("image_id"), "") : "");

        List<Map<String, Object>> probeResults = new ArrayList<>();
        Map<String, Map<String, Object>> fieldEvidence = new LinkedHashMap<>();
        Map<String, String> execFields = new LinkedHashMap<>();
        Set<String> execPorts = new TreeSet<>();
        String firstPsPid = "";
        boolean execCoreEvidence = false;
        boolean execProductEvidence = false;

        Object probesObj = rule.get("probes") != null ? rule.get("probes") : rule.get("probes_json");
        List<Object> probes = probesObj instanceof String ps ? FeatureJson.list(ps) : FeatureJson.asList(probesObj);
        for (Object probeObj : probes) {
            Map<String, Object> probe = FeatureJson.asMap(probeObj);
            String name = FeatureJson.string(probe.get("name"), "probe-" + (probeResults.size() + 1));
            long start = System.nanoTime();
            String status;
            Map<String, String> fields = Map.of();
            String evidence = "";
            String parserType = FeatureJson.string(probe.get("parser_type"), "regex");
            Object mapping = probe.get("mapping");

            if (sample != null) {
                String stdout = FeatureJson.string(sample.get("stdout"), "");
                String stderr = FeatureJson.string(sample.get("stderr"), "");
                fields = probeParser.parseOutput(parserType, stdout, stderr, mapping);
                status = fields.isEmpty() && !FeatureJson.asMap(mapping).isEmpty() ? "PARTIAL" : "SUCCESS";
                evidence = fields.isEmpty() ? DiscoveryRedactor.snippet(stdout, 256)
                        : DiscoveryRedactor.snippet(firstValue(fields), 256);
            } else {
                List<String> argv;
                try {
                    argv = scriptPolicy.validateCommand(scriptPolicy.commandOf(probe));
                } catch (Exception ex) {
                    probeResults.add(probeResult(name, "FORBIDDEN", Map.of(), ex.getMessage(), elapsedMs(start)));
                    continue;
                }
                Map<String, Object> target = resolveProbeContainer(probe, preferred, effectivePod);
                String containerName = target == null ? FeatureJson.string(probe.get("container_name"), "")
                        : FeatureJson.string(target.get("name"), "");
                if (containerName.isEmpty()) {
                    probeResults.add(probeResult(name, "FAILED", Map.of(), "no target container", elapsedMs(start)));
                    continue;
                }
                int timeoutSec = clamp(FeatureJson.integer(probe.get("timeout_seconds"), 5), 1, 15);
                int maxBytes = clamp(FeatureJson.integer(probe.get("max_output_bytes"), 65536), 1024, 262144);
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("namespace", FeatureJson.string(effectivePod.get("namespace"), ""));
                req.put("pod", FeatureJson.string(effectivePod.get("name"), effectivePod.get("pod_name") == null ? "" : String.valueOf(effectivePod.get("pod_name"))));
                req.put("container", containerName);
                req.put("command", argv);
                req.put("timeout_seconds", timeoutSec);
                req.put("max_output_bytes", maxBytes);
                try {
                    if (collectorClient == null) {
                        throw new IllegalStateException("collectorClient unavailable");
                    }
                    JsonNode resp = collectorClient.post("/internal/v1/observability/exec", req);
                    String stdout = resp == null ? "" : resp.path("stdout").asText("");
                    String stderr = resp == null ? "" : resp.path("stderr").asText("");
                    int exitCode = resp == null ? 1 : resp.path("exit_code").asInt(1);
                    boolean timedOut = resp != null && resp.path("timed_out").asBoolean(false);
                    if (!argv.isEmpty() && "ps".equals(argv.get(0)) && firstPsPid.isEmpty()) {
                        firstPsPid = parsePidFromPs(stdout);
                    }
                    fields = probeParser.parseOutput(parserType, stdout, stderr, mapping);
                    if (timedOut) {
                        status = "TIMEOUT";
                        evidence = DiscoveryRedactor.snippet("exec timed out; partial: " + stdout, 256);
                    } else if (exitCode != 0) {
                        status = fields.isEmpty() ? "FAILED" : "PARTIAL";
                        evidence = fields.isEmpty() ? DiscoveryRedactor.snippet("exit=" + exitCode + " " + stderr, 256)
                                : DiscoveryRedactor.snippet(firstValue(fields), 256);
                    } else {
                        status = fields.isEmpty() && !FeatureJson.asMap(mapping).isEmpty() ? "PARTIAL" : "SUCCESS";
                        evidence = fields.isEmpty() ? DiscoveryRedactor.snippet(stdout, 256)
                                : DiscoveryRedactor.snippet(firstValue(fields), 256);
                    }
                } catch (KubernetesRequestException ex) {
                    int code = ex.getStatusCode();
                    status = (code == 403 || code == 401 || code == 422) ? "FORBIDDEN"
                            : (code == 408 || code == 504) ? "TIMEOUT" : "FAILED";
                    evidence = "exec request failed status=" + code;
                } catch (KubernetesUnavailableException ex) {
                    status = "FAILED";
                    evidence = "collector unavailable";
                } catch (RuntimeException ex) {
                    status = "FAILED";
                    evidence = DiscoveryRedactor.snippet(ex.getClass().getSimpleName() + ": " + ex.getMessage(), 256);
                }
            }

            if (!fields.isEmpty()) {
                for (Map.Entry<String, String> fe : fields.entrySet()) {
                    execFields.put(fe.getKey(), fe.getValue());
                }
                if (fields.get("version") != null && !fields.get("version").isBlank()) {
                    execCoreEvidence = true;
                }
                for (String key : List.of("app_type", "component_type", "framework", "jvm_version")) {
                    if (fields.get(key) != null && !fields.get(key).isBlank()) {
                        execCoreEvidence = true;
                        execProductEvidence = true;
                    }
                }
                for (Map.Entry<String, String> fe : fields.entrySet()) {
                    fieldEvidence.put(fe.getKey(), evidenceMap("exec", name, fe.getValue()));
                }
            }
            probeResults.add(probeResult(name, status, fields, evidence, elapsedMs(start)));
        }

        applyFieldsToProfile(profile, execFields, execPorts, false, fieldEvidence, "exec", "");
        if (!firstPsPid.isEmpty() && FeatureJson.string(profile.get("pid"), "").isEmpty()) {
            profile.put("pid", firstPsPid);
        }

        Map<String, Object> fallback = rule.get("fallback") instanceof String s
                ? FeatureJson.map(s) : FeatureJson.asMap(rule.get("fallback"));
        boolean fallbackEnabled = FeatureJson.bool(fallback.get("enabled"), true);
        boolean fallbackUsed = false;

        if (fallbackEnabled || rule.get("metadata_mapping") != null) {
            Map<String, Object> mm = rule.get("metadata_mapping") instanceof String s
                    ? FeatureJson.map(s) : FeatureJson.asMap(rule.get("metadata_mapping"));
            Map<String, String[]> mapped = probeParser.applyMetadataMapping(mm, effectivePod, preferred);
            for (Map.Entry<String, String[]> en : mapped.entrySet()) {
                String field = en.getKey();
                String value = en.getValue()[0];
                if (isPortField(field)) {
                    mergePortsValue(value, profile, execPorts);
                    if (field.equals("management_port") && profile.get("management_port") == null) {
                        Integer mp = firstInt(value);
                        if (mp != null) {
                            profile.put("management_port", mp);
                            fallbackUsed = true;
                        }
                    }
                    fieldEvidence.putIfAbsent(field, evidenceMap("metadata", "metadata_mapping", en.getValue()[1]));
                } else if (!hasText(profile.get(field))) {
                    profile.put(field, value);
                    fieldEvidence.put(field, evidenceMap("metadata", "metadata_mapping", en.getValue()[1]));
                    fallbackUsed = true;
                }
            }
        }

        if (fallbackEnabled) {
            boolean genericJava = FeatureJson.bool(fallback.get("allow_generic_java"), false)
                    || FeatureJson.bool(rule.get("allow_generic_java"), false);
            HeuristicOutcome ho = applyHeuristics(profile, effectivePod, preferred, genericJava);
            fallbackUsed = fallbackUsed || ho.contributedCore;
            if (!execCoreEvidence && ho.sourceConfidence != null) {
                profile.put("confidence", ho.sourceConfidence);
            }
        }

        if ("UNKNOWN".equals(profile.get("app_type")) && fallbackEnabled) {
            String ruleAppType = FeatureJson.string(rule.get("app_type"), "UNKNOWN");
            if (!ruleAppType.isBlank() && !"UNKNOWN".equalsIgnoreCase(ruleAppType)) {
                profile.put("app_type", ruleAppType.toUpperCase(Locale.ROOT));
                String rc = FeatureJson.string(rule.get("component_type"), "");
                if (!rc.isBlank() && "unknown".equals(profile.get("component_type"))) {
                    profile.put("component_type", rc);
                }
                fallbackUsed = true;
                fieldEvidence.putIfAbsent("app_type", evidenceMap("fallback", "rule_default", "rule app_type default"));
            }
        }

        for (String key : List.of("metrics_path", "protocol", "management_port", "app_type", "framework", "component_type")) {
            Object v = fallback.get(key);
            if (v != null && (!hasText(profile.get(key)) || ("metrics_path".equals(key) && "/metrics".equals(profile.get(key)) && !"/metrics".equals(String.valueOf(v))))) {
                if ("management_port".equals(key)) {
                    Integer mp = firstInt(String.valueOf(v));
                    if (mp != null) {
                        profile.put("management_port", mp);
                    }
                } else {
                    profile.put(key, String.valueOf(v));
                }
            }
        }

        finalizeProfile(profile, execCoreEvidence, execProductEvidence, fieldEvidence);
        result.put("profile", profile);
        result.put("probe_results", probeResults);
        result.put("fallback_used", fallbackUsed);
        return result;
    }

    public Map<String, Object> undiscoveredProfile(Map<String, Object> pod, boolean allowGenericJava) {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("rule_key", "");
        rule.put("app_type", "UNKNOWN");
        rule.put("component_type", "unknown");
        rule.put("match_conditions", Map.of());
        rule.put("probes", List.of());
        rule.put("metadata_mapping", Map.of());
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("enabled", true);
        fallback.put("allow_generic_java", allowGenericJava);
        rule.put("fallback", fallback);
        return discover(rule, pod);
    }

    public Map<String, Object> undiscoveredProfile(Map<String, Object> pod) {
        return undiscoveredProfile(pod, false);
    }

    private record HeuristicOutcome(boolean contributedCore, String sourceConfidence) {
    }

    private HeuristicOutcome applyHeuristics(Map<String, Object> profile, Map<String, Object> pod,
                                             Map<String, Object> preferred, boolean allowGenericJava) {
        String imageText = "";
        String cmdText = "";
        StringBuilder labelText = new StringBuilder();
        StringBuilder annText = new StringBuilder();
        StringBuilder envText = new StringBuilder();

        for (Map.Entry<String, Object> e : FeatureJson.asMap(pod.get("labels")).entrySet()) {
            labelText.append(' ').append(e.getKey()).append('=').append(e.getValue());
        }
        for (Map.Entry<String, Object> e : FeatureJson.asMap(pod.get("annotations")).entrySet()) {
            if (!DiscoveryRedactor.isSensitiveName(e.getKey())) {
                annText.append(' ').append(e.getKey()).append('=').append(e.getValue());
            }
        }
        List<Map<String, Object>> ordered = new ArrayList<>();
        if (preferred != null && !preferred.isEmpty()) {
            ordered.add(preferred);
        }
        for (Map<String, Object> c : containers(pod)) {
            ordered.add(c);
        }
        for (Map<String, Object> c : ordered) {
            imageText = imageText + " " + FeatureJson.string(c.get("image"), "");
            cmdText = cmdText + " " + ProbeParser.joinWords(c.get("command")) + " " + ProbeParser.joinWords(c.get("args"));
            for (Object eo : FeatureJson.asList(c.get("env"))) {
                Map<String, Object> em = FeatureJson.asMap(eo);
                String n = FeatureJson.string(em.get("name"), "");
                if (!DiscoveryRedactor.isSensitiveName(n)) {
                    envText.append(' ').append(n).append('=').append(FeatureJson.string(em.get("value"), ""));
                }
            }
        }
        String allText = imageText + " " + cmdText + " " + labelText + " " + annText + " " + envText;

        boolean contributedCore = false;
        String sourceConfidence = "LOW";

        String specific = null;
        if (THS_INDICATOR.matcher(allText).find()) {
            specific = "ths";
            boolean wasUnknown = "UNKNOWN".equals(profile.get("app_type"));
            profile.put("app_type", "THS");
            String version = firstNonBlank(
                    extractGroup("(?i)(?:ths|tonghttpserver)[-_ /v]*([0-9]+(?:\\.[0-9]+){0,3})", allText, 1),
                    lookupVersionProperty(pod, "THS_VERSION", "ths.version"), asText(profile.get("version")));
            String comp = "ths";
            if (Pattern.compile("(?i)ths6|tonghttpserver[-_ /v]*6").matcher(allText).find()
                    || version.startsWith("6.")) {
                comp = "ths6";
            } else if (Pattern.compile("(?i)ths5|tonghttpserver[-_ /v]*5").matcher(allText).find()
                    || version.startsWith("5.")) {
                comp = "ths5";
            }
            profile.put("component_type", comp);
            profile.put("framework", "ths");
            if (!version.isEmpty()) {
                profile.put("version", version);
            }
            sourceConfidence = cmdTextMatches(cmdText, imageText, THS_INDICATOR) ? "MEDIUM" : "LOW";
            contributedCore = contributedCore || wasUnknown || !version.isEmpty();
        } else if (TONGWEB_INDICATOR.matcher(allText).find()) {
            specific = "tongweb";
            boolean wasUnknown = "UNKNOWN".equals(profile.get("app_type"));
            profile.put("app_type", "TONGWEB");
            profile.put("component_type", "tongweb");
            profile.put("framework", "tongweb");
            String version = firstNonBlank(
                    extractGroup("(?i)(?:tongweb|tweb)[-_ /v]*([0-9]+(?:\\.[0-9]+){0,3})", allText, 1),
                    lookupVersionProperty(pod, "TONGWEB_VERSION", "TW_VERSION", "tongweb.version"), asText(profile.get("version")));
            if (!version.isEmpty()) {
                profile.put("version", version);
            }
            sourceConfidence = cmdTextMatches(cmdText, imageText, TONGWEB_INDICATOR) ? "MEDIUM" : "LOW";
            contributedCore = contributedCore || wasUnknown || !version.isEmpty();
        } else if (SPRING_INDICATOR.matcher(allText).find()) {
            specific = "spring-boot";
            boolean wasUnknown = "UNKNOWN".equals(profile.get("app_type"));
            profile.put("app_type", "JAVA");
            profile.put("component_type", "spring-boot");
            profile.put("framework", "spring-boot");
            String version = firstNonBlank(jarVersion(cmdText, true), jarVersion(imageText, false),
                    extractGroup("(?i)Implementation-Version[\"':=\\s]+([0-9][0-9A-Za-z._-]*)", allText, 1),
                    lookupVersionProperty(pod, "APP_VERSION", "version"), asText(profile.get("version")));
            if (!version.isEmpty()) {
                profile.put("version", version);
            }
            if ("/metrics".equals(profile.get("metrics_path"))) {
                profile.put("metrics_path", "/actuator/prometheus");
            }
            sourceConfidence = cmdTextMatches(cmdText, imageText, SPRING_INDICATOR) ? "MEDIUM" : "LOW";
            contributedCore = contributedCore || wasUnknown || !version.isEmpty();
        } else if (TOMCAT_INDICATOR.matcher(allText).find()) {
            specific = "tomcat";
            boolean wasUnknown = "UNKNOWN".equals(profile.get("app_type"));
            profile.put("app_type", "JAVA");
            profile.put("component_type", "tomcat");
            profile.put("framework", "tomcat");
            String version = firstNonBlank(
                    extractGroup("(?i)(?:apache-)?tomcat[-_ /v]*([0-9]+(?:\\.[0-9]+){1,3})", allText, 1),
                    lookupVersionProperty(pod, "TOMCAT_VERSION"), asText(profile.get("version")));
            if (!version.isEmpty()) {
                profile.put("version", version);
            }
            sourceConfidence = cmdTextMatches(cmdText, imageText, TOMCAT_INDICATOR) ? "MEDIUM" : "LOW";
            contributedCore = contributedCore || wasUnknown || !version.isEmpty();
        } else if (allowGenericJava && JAVA_INDICATOR.matcher(cmdText + " " + imageText).find()) {
            boolean wasUnknown = "UNKNOWN".equals(profile.get("app_type"));
            profile.put("app_type", "JAVA");
            if ("unknown".equals(profile.get("component_type"))) {
                profile.put("component_type", "java-app");
            }
            if (!hasText(profile.get("framework"))) {
                profile.put("framework", "java");
            }
            String version = firstNonBlank(jarVersion(cmdText, true), jarVersion(imageText, true),
                    lookupVersionProperty(pod, "APP_VERSION", "version"), asText(profile.get("version")));
            if (!version.isEmpty()) {
                profile.put("version", version);
            }
            sourceConfidence = "MEDIUM";
            contributedCore = contributedCore || wasUnknown || !version.isEmpty();
        }

        if (!hasText(profile.get("jvm_version"))) {
            String jv = firstNonBlank(lookupEnv(pod, "JAVA_VERSION"),
                    extractGroup("(?i)openjdk version \"?([0-9][0-9A-Za-z._-]*)", allText, 1),
                    extractGroup("(?i)java version \"?([0-9][0-9A-Za-z._-]*)", allText, 1));
            if (!jv.isEmpty()) {
                profile.put("jvm_version", jv);
            }
        }

        TreeSet<Integer> ports = new TreeSet<>();
        for (Object p : FeatureJson.asList(profile.get("ports"))) {
            Integer pi = firstInt(String.valueOf(p));
            if (pi != null && pi > 0) {
                ports.add(pi);
            }
        }
        for (Map<String, Object> c : containers(pod)) {
            for (Object po : FeatureJson.asList(c.get("ports"))) {
                Map<String, Object> pm = FeatureJson.asMap(po);
                int cp = FeatureJson.integer(pm.get("container_port"), FeatureJson.integer(pm.get("port"), 0));
                if (cp > 0 && cp <= 65535) {
                    ports.add(cp);
                }
            }
        }
        Matcher sm = SERVER_PORT_PATTERN.matcher(cmdText);
        while (sm.find()) {
            addValidPort(ports, sm.group(1));
        }
        Matcher shm = SHORT_PORT_PATTERN.matcher(cmdText);
        while (shm.find()) {
            addValidPort(ports, shm.group(1));
        }

        Integer mgmt = profile.get("management_port") instanceof Number n ? n.intValue() : firstInt(asText(profile.get("management_port")));
        if (mgmt == null || mgmt == 0) {
            mgmt = firstPositive(MGMT_PORT_PATTERN, cmdText);
        }
        if (mgmt == null || mgmt == 0) {
            mgmt = parsePort(lookupEnv(pod, "MANAGEMENT_SERVER_PORT"));
        }
        if (mgmt == null || mgmt == 0) {
            mgmt = firstPositive(SERVER_PORT_PATTERN, cmdText);
        }
        if (mgmt == null || mgmt == 0) {
            mgmt = parsePort(lookupEnv(pod, "SERVER_PORT"));
        }
        if (specific != null || !ports.isEmpty()) {
            if (ports.isEmpty()) {
                if ("ths".equals(specific)) {
                    ports.add(8088);
                    contributedCore = true;
                }
            }
            if (mgmt == null || mgmt == 0) {
                if (!ports.isEmpty()) {
                    mgmt = ports.first();
                }
            }
            if (mgmt != null && mgmt > 0) {
                ports.add(mgmt);
                profile.put("management_port", mgmt);
            }
        }
        profile.put("ports", new ArrayList<>(ports));

        String jvmArgs = extractJvmArgs(cmdText);
        if (!jvmArgs.isEmpty()) {
            String merged = hasText(profile.get("jvm_args")) ? profile.get("jvm_args") + " " + jvmArgs : jvmArgs;
            profile.put("jvm_args", DiscoveryRedactor.snippet(merged, 2000));
        }

        if (!hasText(profile.get("metrics_path")) || "/metrics".equals(profile.get("metrics_path"))) {
            if ("spring-boot".equals(profile.get("component_type"))) {
                profile.put("metrics_path", "/actuator/prometheus");
            } else if (profile.get("metrics_path") == null || String.valueOf(profile.get("metrics_path")).isBlank()) {
                profile.put("metrics_path", "/metrics");
            }
        }
        return new HeuristicOutcome(contributedCore, sourceConfidence);
    }

    private String extractJvmArgs(String cmdText) {
        if (cmdText == null) {
            return "";
        }
        List<String> args = new ArrayList<>();
        Matcher m = Pattern.compile("(?:-Xmx\\S+|-Xms\\S+|-D\\S+)").matcher(cmdText);
        while (m.find()) {
            String token = m.group();
            args.add(DiscoveryRedactor.redact(token));
        }
        return String.join(" ", args);
    }

    private void applyFieldsToProfile(Map<String, Object> profile, Map<String, String> fields, Set<String> execPorts,
                                      boolean overwrite, Map<String, Map<String, Object>> evidence, String source, String probe) {
        for (Map.Entry<String, String> en : fields.entrySet()) {
            String key = en.getKey();
            String value = en.getValue();
            if (value == null || value.isBlank()) {
                continue;
            }
            switch (key) {
                case "app_type" -> {
                    profile.put("app_type", value.toUpperCase(Locale.ROOT));
                    evidence.putIfAbsent(key, evidenceMap(source, probe, value));
                }
                case "component_type", "framework", "version", "jvm_version", "pid", "protocol" -> {
                    profile.put(key, value);
                    evidence.putIfAbsent(key, evidenceMap(source, probe, value));
                }
                case "metrics_path" -> {
                    profile.put("metrics_path", value.startsWith("/") ? value : "/" + value);
                    evidence.putIfAbsent(key, evidenceMap(source, probe, value));
                }
                case "jvm_args" -> profile.put("jvm_args", DiscoveryRedactor.redact(value));
                case "management_port" -> {
                    Integer p = firstInt(value);
                    if (p != null && p > 0) {
                        profile.put("management_port", p);
                        execPorts.add(String.valueOf(p));
                    }
                }
                case "port", "ports" -> mergePortsValue(value, profile, execPorts);
                default -> { }
            }
        }
    }

    private void mergePortsValue(String value, Map<String, Object> profile, Set<String> execPorts) {
        if (value == null) {
            return;
        }
        Set<Integer> ports = new TreeSet<>();
        for (Object o : FeatureJson.asList(profile.get("ports"))) {
            Integer p = firstInt(String.valueOf(o));
            if (p != null && p > 0) {
                ports.add(p);
            }
        }
        Matcher m = Pattern.compile("\\d{1,5}").matcher(value);
        while (m.find()) {
            addValidPort(ports, m.group());
        }
        profile.put("ports", new ArrayList<>(ports));
    }

    private void finalizeProfile(Map<String, Object> profile, boolean execCore, boolean execProduct,
                                 Map<String, Map<String, Object>> fieldEvidence) {
        String appType = asText(profile.get("app_type"));
        if (appType.isBlank()) {
            appType = "UNKNOWN";
            profile.put("app_type", appType);
        }
        profile.put("discovery_status", "UNKNOWN".equals(appType) ? "UNDISCOVERABLE" : "DISCOVERED");

        boolean coreFromExec = execCore;
        if (coreFromExec) {
            profile.put("confidence", "HIGH");
        } else if (!"MEDIUM".equals(profile.get("confidence"))) {
            profile.put("confidence", "LOW");
        }
        if (!fieldEvidence.isEmpty()) {
            profile.put("evidence", fieldEvidence);
        }

        profile.put("app_type", trunc(asText(profile.get("app_type")), 64));
        profile.put("component_type", trunc(firstNonBlank(asText(profile.get("component_type")), "unknown"), 64));
        profile.put("framework", trunc(asText(profile.get("framework")), 64));
        profile.put("version", trunc(asText(profile.get("version")), 64));
        profile.put("jvm_version", trunc(asText(profile.get("jvm_version")), 64));
        profile.put("pid", trunc(asText(profile.get("pid")), 32));
        profile.put("metrics_path", trunc(firstNonBlank(asText(profile.get("metrics_path")), "/metrics"), 256));
        profile.put("protocol", trunc(firstNonBlank(asText(profile.get("protocol")), "http"), 32));
        profile.put("jvm_args", trunc(DiscoveryRedactor.redact(asText(profile.get("jvm_args"))), 4000));
        profile.put("confidence", trunc(asText(profile.get("confidence")), 16));
        profile.put("discovery_status", trunc(asText(profile.get("discovery_status")), 32));
        Integer mp = profile.get("management_port") instanceof Number n ? Integer.valueOf(n.intValue()) : null;
        profile.put("management_port", mp != null && mp > 0 && mp <= 65535 ? mp : null);
    }

    private Map<String, Object> baseProfile() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("app_type", "UNKNOWN");
        p.put("component_type", "unknown");
        p.put("framework", "");
        p.put("version", "");
        p.put("jvm_version", "");
        p.put("pid", "");
        p.put("ports", new ArrayList<Integer>());
        p.put("management_port", null);
        p.put("metrics_path", "/metrics");
        p.put("protocol", "http");
        p.put("jvm_args", "");
        p.put("confidence", "LOW");
        p.put("discovery_status", "UNDISCOVERABLE");
        p.put("evidence", new LinkedHashMap<String, Object>());
        return p;
    }

    private Map<String, Object> mergeSampleMetadata(Map<String, Object> pod, Map<String, Object> metadata) {
        Map<String, Object> copy = new LinkedHashMap<>(pod);
        Map<String, Object> labels = new LinkedHashMap<>(FeatureJson.asMap(pod.get("labels")));
        labels.putAll(FeatureJson.asMap(metadata.get("labels")));
        copy.put("labels", labels);
        Map<String, Object> annotations = new LinkedHashMap<>(FeatureJson.asMap(pod.get("annotations")));
        annotations.putAll(FeatureJson.asMap(metadata.get("annotations")));
        copy.put("annotations", annotations);

        List<Map<String, Object>> newContainers = new ArrayList<>();
        for (Map<String, Object> c : containers(pod)) {
            newContainers.add(new LinkedHashMap<>(c));
        }
        if (newContainers.isEmpty()) {
            newContainers.add(new LinkedHashMap<>(Map.of("name", "main", "image", "")));
        }
        Map<String, Object> target = newContainers.get(0);
        if (metadata.get("image") != null) {
            target.put("image", String.valueOf(metadata.get("image")));
        }
        if (metadata.get("command") != null) {
            target.put("command", metadata.get("command") instanceof String s ? List.of(s) : metadata.get("command"));
        }
        if (metadata.get("args") != null) {
            target.put("args", metadata.get("args") instanceof String s ? List.of(s) : metadata.get("args"));
        }
        if (metadata.get("ports") != null) {
            List<Map<String, Object>> ports = new ArrayList<>();
            for (Object p : FeatureJson.asList(metadata.get("ports"))) {
                if (p instanceof Number || p instanceof String) {
                    int v = FeatureJson.integer(p, 0);
                    if (v > 0) {
                        ports.add(Map.of("container_port", v));
                    }
                } else {
                    ports.add(FeatureJson.asMap(p));
                }
            }
            target.put("ports", ports);
        }
        if (metadata.get("env") != null) {
            List<Map<String, Object>> envList = new ArrayList<>();
            Object envObj = metadata.get("env");
            if (envObj instanceof Map<?, ?>) {
                FeatureJson.asMap(envObj).forEach((k, v) -> {
                    if (!DiscoveryRedactor.isSensitiveName(k)) {
                        envList.add(Map.of("name", k, "value", v == null ? "" : String.valueOf(v)));
                    }
                });
            } else {
                for (Object eo : FeatureJson.asList(envObj)) {
                    Map<String, Object> em = FeatureJson.asMap(eo);
                    if (!DiscoveryRedactor.isSensitiveName(FeatureJson.string(em.get("name"), ""))) {
                        envList.add(em);
                    }
                }
            }
            target.put("env", envList);
        }
        copy.put("containers", newContainers);
        return copy;
    }

    private Map<String, Object> resolveProbeContainer(Map<String, Object> probe, Map<String, Object> preferred, Map<String, Object> pod) {
        String specified = FeatureJson.string(probe.get("container_name"), "");
        if (!specified.isEmpty()) {
            for (Map<String, Object> c : containers(pod)) {
                if (specified.equals(FeatureJson.string(c.get("name"), ""))) {
                    return c;
                }
            }
            return Map.of("name", specified);
        }
        if (preferred != null && !preferred.isEmpty()) {
            return preferred;
        }
        return ProbeParser.firstContainer(pod);
    }

    private String parsePidFromPs(String stdout) {
        if (stdout == null) {
            return "";
        }
        for (String line : stdout.split("\\R")) {
            if (line.contains("java")) {
                Matcher m = Pattern.compile("\\b(\\d{1,10})\\b").matcher(line.trim());
                if (m.find()) {
                    return m.group(1);
                }
            }
        }
        return "";
    }

    private Map<String, Object> probeResult(String name, String status, Map<String, String> fields, String evidence, long durationMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("status", status);
        m.put("fields", new LinkedHashMap<>(fields));
        m.put("evidence", DiscoveryRedactor.snippet(evidence, 256));
        m.put("duration_ms", durationMs);
        return m;
    }

    private Map<String, Object> evidenceMap(String source, String probe, String value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source", source);
        if (probe != null && !probe.isEmpty()) {
            m.put("probe", probe);
        }
        m.put("snippet", DiscoveryRedactor.snippet(value, 256));
        return m;
    }

    private List<Map<String, Object>> containers(Map<String, Object> pod) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Object o : FeatureJson.asList(pod.get("containers"))) {
            Map<String, Object> m = FeatureJson.asMap(o);
            if (!m.isEmpty()) {
                list.add(m);
            }
        }
        if (list.isEmpty() && (pod.get("image") != null || pod.get("command") != null)) {
            list.add(pod);
        }
        return list;
    }

    private Map<String, Object> parsePairs(String text) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (String part : text.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                map.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
            }
        }
        return map;
    }

    private boolean safeFind(String regex, String text) {
        try {
            return Pattern.compile(regex).matcher(text == null ? "" : text).find();
        } catch (Exception ex) {
            return false;
        }
    }

    private String extractGroup(String regex, String text, int group) {
        try {
            Matcher m = Pattern.compile(regex).matcher(text);
            if (m.find()) {
                String v = m.group(group);
                return v == null ? "" : v.trim();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private String jarVersion(String text, boolean preferAppJar) {
        if (text == null) {
            return "";
        }
        String fallback = "";
        Matcher m = JAR_VERSION.matcher(text);
        while (m.find()) {
            String name = m.group(1);
            String version = m.group(2);
            if (!preferAppJar) {
                return version;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (!lower.startsWith("spring-") && !lower.startsWith("tomcat-") && !lower.startsWith("logback")
                    && !lower.startsWith("jackson-") && !lower.startsWith("micrometer-") && !lower.startsWith("slf4j-")) {
                return version;
            }
            if (fallback.isEmpty()) {
                fallback = version;
            }
        }
        return fallback;
    }

    private String lookupVersionProperty(Map<String, Object> pod, String... names) {
        for (String name : names) {
            String env = lookupEnv(pod, name);
            if (!env.isEmpty()) {
                return env;
            }
        }
        Map<String, Object> labels = FeatureJson.asMap(pod.get("labels"));
        Map<String, Object> annotations = FeatureJson.asMap(pod.get("annotations"));
        for (Map.Entry<String, Object> e : labels.entrySet()) {
            if (VERSION_LABEL_KEYS.matcher(e.getKey()).matches() && e.getValue() != null) {
                return String.valueOf(e.getValue()).trim();
            }
        }
        for (Map.Entry<String, Object> e : annotations.entrySet()) {
            if (VERSION_LABEL_KEYS.matcher(e.getKey()).matches() && e.getValue() != null) {
                return String.valueOf(e.getValue()).trim();
            }
        }
        return "";
    }

    private String lookupEnv(Map<String, Object> pod, String name) {
        if (DiscoveryRedactor.isSensitiveName(name)) {
            return "";
        }
        for (Map<String, Object> c : containers(pod)) {
            for (Object eo : FeatureJson.asList(c.get("env"))) {
                Map<String, Object> em = FeatureJson.asMap(eo);
                if (name.equals(FeatureJson.string(em.get("name"), "")) && em.get("value") != null) {
                    return String.valueOf(em.get("value")).trim();
                }
            }
        }
        Map<String, Object> podEnv = FeatureJson.asMap(pod.get("env"));
        return podEnv.get(name) == null ? "" : String.valueOf(podEnv.get(name)).trim();
    }

    private boolean cmdTextMatches(String cmdText, String imageText, Pattern p) {
        return p.matcher(cmdText).find() || p.matcher(imageText).find();
    }

    private Integer firstPositive(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text == null ? "" : text);
        while (m.find()) {
            Integer p = parsePort(m.group(1));
            if (p != null) {
                return p;
            }
        }
        return null;
    }

    private Integer parsePort(String raw) {
        Integer p = firstInt(raw);
        return p != null && p > 0 && p <= 65535 ? p : null;
    }

    private Integer firstInt(String value) {
        if (value == null) {
            return null;
        }
        Matcher m = Pattern.compile("\\d{1,5}").matcher(value);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private void addValidPort(Set<Integer> ports, String raw) {
        Integer p = parsePort(raw);
        if (p != null) {
            ports.add(p);
        }
    }

    private boolean isPortField(String field) {
        return "port".equals(field) || "ports".equals(field) || "management_port".equals(field);
    }

    private boolean hasText(Object o) {
        return o != null && !String.valueOf(o).isBlank();
    }

    private String asText(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private String imageOf(Map<String, Object> c) {
        return c == null ? "" : FeatureJson.string(c.get("image"), "");
    }

    private String firstValue(Map<String, String> map) {
        return map.values().stream().findFirst().orElse("");
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    private String trunc(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private long elapsedMs(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }
}
