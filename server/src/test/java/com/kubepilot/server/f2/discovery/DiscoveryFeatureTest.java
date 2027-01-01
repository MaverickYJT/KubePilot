package com.kubepilot.server.f2.discovery;

import com.kubepilot.server.client.CollectorClient;
import com.kubepilot.server.error.FeatureException;
import com.kubepilot.server.observability.FeatureAudit;
import com.kubepilot.server.observability.FeatureJson;
import com.kubepilot.server.observability.ObservabilityProperties;
import com.kubepilot.server.observability.WebhookSender;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DiscoveryFeatureTest {
    private static final AtomicLong DB_SEQ = new AtomicLong();

    private JdbcTemplate jdbc;
    private DiscoveryRepository repo;
    private ScriptPolicy scriptPolicy;
    private ProbeParser probeParser;
    private CollectorClient collector;
    private FeatureAudit audit;
    private ObservabilityProperties props;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:f2disc_" + DB_SEQ.incrementAndGet() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false");
        ds.setUser("sa");
        new ResourceDatabasePopulator(new ClassPathResource("observability-schema.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        repo = new DiscoveryRepository(jdbc);
        scriptPolicy = new ScriptPolicy();
        probeParser = new ProbeParser();
        collector = mock(CollectorClient.class);
        audit = mock(FeatureAudit.class);
        props = new ObservabilityProperties();
        props.setExternalCmdbUrl("");
        props.setDiscoveryAutoScanEnabled(false);
    }

    @Test
    void scriptWhitelistAllowsSafeAndRejectsDangerous() {
        assertDoesNotThrow(() -> scriptPolicy.validateCommand(List.of("ps", "-eo", "args")));
        assertDoesNotThrow(() -> scriptPolicy.validateCommand(List.of("printenv", "JAVA_VERSION")));
        assertDoesNotThrow(() -> scriptPolicy.validateCommand(List.of("cat", "/proc/1/cmdline")));
        assertDoesNotThrow(() -> scriptPolicy.validateCommand(List.of("java", "-version")));
        assertDoesNotThrow(() -> scriptPolicy.validateCommand(List.of("ls", "-l", "/app")));

        List<List<String>> forbidden = List.of(
                List.of("ps; id"),
                List.of("ps", "-eo", "args; id"),
                List.of("/bin/ps"),
                List.of("cat", "/etc/shadow"),
                List.of("sh", "-c", "id"),
                List.of("printenv", "DB_PASSWORD"),
                List.of("ls", "-R", "/"),
                List.of("ls", "-l", "/app/../../etc")
        );
        for (List<String> cmd : forbidden) {
            FeatureException ex = assertThrows(FeatureException.class, () -> scriptPolicy.validateCommand(cmd), cmd.toString());
            assertEquals(422, ex.getStatus(), cmd.toString());
            assertEquals("script_forbidden", ex.getCode(), cmd.toString());
        }

        DiscoveryRuleService ruleService = new DiscoveryRuleService(repo, scriptPolicy, new DiscoveryEngine(scriptPolicy, probeParser, collector), collector, audit);
        assertThrows(FeatureException.class, () -> ruleService.createRule(Map.of(
                "name", "bad-script",
                "app_type", "JAVA",
                "match_conditions", Map.of("label_selector", Map.of("app", "bad")),
                "probes", List.of(Map.of("name", "p1", "command", List.of("ps", "-eo", "args;id"))))));
    }

    @Test
    void probeParserHandlesRegexJsonAndKv() {
        Map<String, String> regex = probeParser.parseOutput("regex",
                "openjdk version \"17.0.8\" 2023-07-20", "",
                Map.of("version", "version \\\"([0-9._]+)\\\""));
        assertEquals("17.0.8", regex.get("version"));

        Map<String, String> json = probeParser.parseOutput("json",
                "{\"app\":{\"name\":\"demo\",\"port\":8080}}", "",
                Map.of("name", "$.app.name", "port", "app.port"));
        assertEquals("demo", json.get("name"));
        assertEquals("8080", json.get("port"));

        Map<String, String> kv = probeParser.parseOutput("kv",
                "JAVA_VERSION=17.0.8\nSERVER_PORT: 8080\n", "",
                Map.of("jv", "JAVA_VERSION", "sp", "SERVER_PORT"));
        assertEquals("17.0.8", kv.get("jv"));
        assertEquals("8080", kv.get("sp"));
    }

    @Test
    void engineMatchChecksNamespaceLabelAndRegex() {
        DiscoveryEngine engine = new DiscoveryEngine(scriptPolicy, probeParser, collector);
        Map<String, Object> rule = Map.of(
                "match_conditions", Map.of(
                        "namespaces", List.of("prod"),
                        "label_selector", Map.of("app", "demo"),
                        "command_or_image_regex", "java|spring"));

        Map<String, Object> pod = pod("uid-1", "demo-1", "prod", Map.of("app", "demo"), "registry.example.com/java:17");
        assertTrue(engine.match(rule, pod).matched());

        Map<String, Object> wrongNs = pod("uid-2", "demo-2", "dev", Map.of("app", "demo"), "registry.example.com/java:17");
        assertFalse(engine.match(rule, wrongNs).matched());

        Map<String, Object> wrongLabel = pod("uid-3", "other", "prod", Map.of("app", "other"), "registry.example.com/java:17");
        assertFalse(engine.match(rule, wrongLabel).matched());

        Map<String, Object> nginx = pod("uid-4", "ngx", "prod", Map.of("app", "demo"), "registry.example.com/nginx:1.25");
        assertFalse(engine.match(rule, nginx).matched());
    }

    @Test
    @SuppressWarnings("unchecked")
    void taskIdempotencyExecutionAndManualCmdbPriority() {
        Map<String, Object> pod = pod("uid-java-1", "demo-java-abc", "prod", Map.of("app", "demo"), "registry.example.com/java:17");
        pod.put("workload_kind", "Deployment");
        pod.put("workload_name", "demo-app");

        ScriptPolicy sp = new ScriptPolicy();
        ProbeParser pp = new ProbeParser();
        DiscoveryEngine engineMock = mock(DiscoveryEngine.class);
        when(engineMock.match(any(), any())).thenReturn(new DiscoveryEngine.MatchOutcome(true, "matched", null));
        when(engineMock.discover(any(), any(), any())).thenAnswer(inv -> {
            Map<String, Object> p = inv.getArgument(1);
            Map<String, Object> prof = new LinkedHashMap<>();
            prof.put("pod_uid", p.get("uid"));
            prof.put("namespace", p.get("namespace"));
            prof.put("pod_name", p.get("name"));
            prof.put("node_name", "node-1");
            prof.put("workload_kind", "Deployment");
            prof.put("workload_name", "demo-app");
            prof.put("app_type", "JAVA");
            prof.put("component_type", "java");
            prof.put("framework", "spring-boot");
            prof.put("version", "1.0.0");
            prof.put("management_port", 8080);
            prof.put("metrics_path", "/actuator/prometheus");
            prof.put("protocol", "http");
            prof.put("ports", List.of(8080));
            prof.put("labels", p.get("labels"));
            prof.put("metadata_fingerprint", p.get("metadata_fingerprint"));
            prof.put("discovery_status", "DISCOVERED");
            prof.put("confidence", "HIGH");
            return Map.of("profile", prof);
        });

        DiscoveryRuleService ruleServiceMock = mock(DiscoveryRuleService.class);
        when(ruleServiceMock.fetchLivePods(any(), any())).thenReturn(List.of(pod));

        DiscoveryRuleService realRuleService = new DiscoveryRuleService(repo, scriptPolicy, engineMock, collector, audit);
        realRuleService.seedBuiltinRules();

        DiscoveryProfileStore profileStore = new DiscoveryProfileStore(jdbc, repo);
        DiscoveryTaskService tasks = new DiscoveryTaskService(repo, engineMock, ruleServiceMock, profileStore,
                jdbc, audit, props, directExecutor());

        Map<String, Object> t1 = tasks.createTask("MANUAL", Map.of("namespace", "prod"), "idem-key-1");
        long taskId = ((Number) t1.get("id")).longValue();
        assertEquals("SUCCESS", t1.get("status"), String.valueOf(t1));

        Map<String, Object> t2 = tasks.createTask("MANUAL", Map.of("namespace", "prod"), "idem-key-1");
        assertEquals(taskId, ((Number) t2.get("id")).longValue());
        assertEquals(Boolean.TRUE, t2.get("deduplicated"));

        Map<String, Object> profileRow = repo.profileRowByPodUid("uid-java-1");
        assertNotNull(profileRow);
        assertEquals("JAVA", profileRow.get("app_type"));

        List<Map<String, Object>> cmdbRows = jdbc.queryForList("SELECT * FROM service_cmdb_records");
        assertEquals(1, cmdbRows.size());
        long cmdbId = ((Number) cmdbRows.get(0).get("id")).longValue();

        DiscoveryCmdbService cmdbService = new DiscoveryCmdbService(jdbc, repo, profileStore, props,
                mock(WebhookSender.class), audit);
        assertThrows(FeatureException.class, () -> cmdbService.updateCmdb(cmdbId, Map.of()));

        Map<String, Object> updated = cmdbService.updateCmdb(cmdbId, Map.of("app_type", "TONGWEB", "framework", "tongweb"));
        assertEquals("MANUAL", updated.get("source"));
        assertEquals("TONGWEB", updated.get("app_type"));

        assertEquals("TONGWEB", repo.profileRowByPodUid("uid-java-1").get("app_type"));

        // Subsequent profile upsert from discovery must NOT overwrite MANUAL CMDB classification.
        Map<String, Object> rediscovered = new LinkedHashMap<>();
        rediscovered.put("pod_uid", "uid-java-1");
        rediscovered.put("namespace", "prod");
        rediscovered.put("pod_name", "demo-java-abc");
        rediscovered.put("workload_kind", "Deployment");
        rediscovered.put("workload_name", "demo-app");
        rediscovered.put("app_type", "JAVA");
        rediscovered.put("framework", "spring-boot");
        rediscovered.put("ports", List.of(8080));
        profileStore.upsertProfile(rediscovered);
        assertEquals("TONGWEB", repo.profileRowByPodUid("uid-java-1").get("app_type"));

        Map<String, Object> retried = tasks.retryTask(taskId);
        assertTrue(((Number) retried.get("retry_count")).intValue() >= 1);
    }

    private static Map<String, Object> pod(String uid, String name, String ns, Map<String, String> labels, String image) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("uid", uid);
        p.put("name", name);
        p.put("namespace", ns);
        p.put("phase", "Running");
        p.put("labels", new LinkedHashMap<>(labels));
        p.put("metadata_fingerprint", "fp-" + uid);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", "app");
        c.put("image", image);
        c.put("command", image.contains("nginx") ? List.of("nginx", "-g", "daemon off;") : List.of("java", "-jar", "app.jar"));
        c.put("args", new ArrayList<>());
        c.put("ports", List.of(Map.of("container_port", 8080, "name", "http")));
        p.put("containers", List.of(c));
        return p;
    }

    private static ExecutorService directExecutor() {
        return new AbstractExecutorService() {
            private boolean shutdown = false;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return shutdown;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
    }

    @Test
    void ruleCrudAndBuiltinSeedPersistJsonColumns() {
        DiscoveryRuleService ruleService = new DiscoveryRuleService(
                repo, scriptPolicy, new DiscoveryEngine(scriptPolicy, probeParser, collector), collector, audit);
        ruleService.seedBuiltinRules();
        Map<String, Object> listed = ruleService.listRules(Map.of("status", "PUBLISHED"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> builtin = (List<Map<String, Object>>) listed.get("items");
        assertEquals(5, builtin.size());
        for (Map<String, Object> rule : builtin) {
            assertFalse(FeatureJson.asList(rule.get("probes")).isEmpty(), String.valueOf(rule.get("rule_key")));
            assertFalse(FeatureJson.asMap(rule.get("match_conditions")).isEmpty(), String.valueOf(rule.get("rule_key")));
            assertFalse(String.valueOf(rule.get("digest")).isBlank(), String.valueOf(rule.get("rule_key")));
        }

        Map<String, Object> created = ruleService.createRule(Map.of(
                "rule_key", "custom-e2e",
                "name", "E2E 自定义规则",
                "app_type", "JAVA",
                "priority", 50,
                "match_conditions", Map.of("label_selector", Map.of("app", "demo-app"), "namespaces", List.of("kp-e2e")),
                "probes", List.of(Map.of("name", "ver", "command", List.of("printenv", "APP_VERSION"),
                        "parser_type", "plain", "mapping", Map.of("version", "plain")))));
        long id = ((Number) created.get("id")).longValue();
        assertEquals(1, FeatureJson.asList(created.get("probes")).size());
        assertEquals("demo-app", FeatureJson.asMap(FeatureJson.asMap(created.get("match_conditions")).get("label_selector")).get("app"));

        Map<String, Object> published = ruleService.publishRule(id);
        assertEquals("custom-e2e", published.get("rule_key"));
        assertEquals("PUBLISHED", published.get("status"));
        assertEquals(1, FeatureJson.asList(published.get("probes")).size());
        assertFalse(String.valueOf(published.get("digest")).isBlank());

        Map<String, Object> draft = ruleService.createDraft(id, Map.of("name", "E2E 自定义规则 v2"));
        long draftId = ((Number) draft.get("id")).longValue();
        assertEquals("DRAFT", draft.get("status"));
        Map<String, Object> updated = ruleService.updateRule(draftId, Map.of("priority", 66));
        assertEquals(66, ((Number) updated.get("priority")).intValue());
        assertEquals("E2E 自定义规则 v2", updated.get("name"));
        assertEquals(1, FeatureJson.asList(updated.get("probes")).size());

        // Real engine output (no mock) must carry pod identity so upsert keys by pod_uid, never empty string.
        Map<String, Object> realPod = pod("uid-real-engine", "real-app-xyz", "kp-e2e", Map.of("app", "real"), "app:1.0");
        Map<String, Object> sample = Map.of("stdout", "APP_VERSION=3.2.1", "stderr", "", "exit_code", 0);
        Map<String, Object> out = new DiscoveryEngine(scriptPolicy, probeParser, collector).discover(Map.of(
                "rule_key", "real-1", "app_type", "JAVA", "component_type", "java",
                "probes", List.of(Map.of("name", "ver", "command", List.of("printenv", "APP_VERSION"),
                        "parser_type", "kv", "mapping", Map.of("version", "APP_VERSION")))), realPod, sample);
        Map<String, Object> realProfile = FeatureJson.asMap(out.get("profile"));
        long pid = new DiscoveryProfileStore(jdbc, repo).upsertProfile(realProfile, realPod);
        assertTrue(pid > 0);
        Map<String, Object> stored = repo.profileRowByPodUid("uid-real-engine");
        assertNotNull(stored);
        assertEquals("kp-e2e", stored.get("namespace"));
        assertEquals("real-app-xyz", stored.get("pod_name"));
        assertEquals("3.2.1", stored.get("version"));
        assertEquals("JAVA", stored.get("app_type"));
    }
}
