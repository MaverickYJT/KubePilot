package com.kubepilot.server.observability;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "kubepilot.observability")
public class ObservabilityProperties {
    private String monitoringNamespace = "monitoring";
    private String clusterId = "";
    private String alertmanagerUrl = "";
    private String defaultWebhookUrl = "";
    private String externalCmdbUrl = "";
    private boolean schemaInitEnabled = true;
    private boolean reconcileEnabled = true;
    private boolean eventSyncEnabled = true;
    private boolean discoveryAutoScanEnabled = true;
    private long componentReconcileIntervalMs = 30000;
    private long eventSyncIntervalMs = 1000;
    private long eventRetentionCleanupIntervalMs = 3600000;
    private long alertEvaluationIntervalMs = 3000;
    private long discoveryScanIntervalMs = 15000;
    private long strategyReconcileIntervalMs = 10000;
    private int retentionDays = 365;
    private int maxExportRows = 10000;

    public String getMonitoringNamespace() { return monitoringNamespace; }
    public void setMonitoringNamespace(String monitoringNamespace) { this.monitoringNamespace = monitoringNamespace; }
    public String getClusterId() { return clusterId; }
    public void setClusterId(String clusterId) { this.clusterId = clusterId; }
    public String getAlertmanagerUrl() { return alertmanagerUrl; }
    public void setAlertmanagerUrl(String alertmanagerUrl) { this.alertmanagerUrl = alertmanagerUrl; }
    public String getDefaultWebhookUrl() { return defaultWebhookUrl; }
    public void setDefaultWebhookUrl(String defaultWebhookUrl) { this.defaultWebhookUrl = defaultWebhookUrl; }
    public String getExternalCmdbUrl() { return externalCmdbUrl; }
    public void setExternalCmdbUrl(String externalCmdbUrl) { this.externalCmdbUrl = externalCmdbUrl; }
    public boolean isSchemaInitEnabled() { return schemaInitEnabled; }
    public void setSchemaInitEnabled(boolean schemaInitEnabled) { this.schemaInitEnabled = schemaInitEnabled; }
    public boolean isReconcileEnabled() { return reconcileEnabled; }
    public void setReconcileEnabled(boolean reconcileEnabled) { this.reconcileEnabled = reconcileEnabled; }
    public boolean isEventSyncEnabled() { return eventSyncEnabled; }
    public void setEventSyncEnabled(boolean eventSyncEnabled) { this.eventSyncEnabled = eventSyncEnabled; }
    public boolean isDiscoveryAutoScanEnabled() { return discoveryAutoScanEnabled; }
    public void setDiscoveryAutoScanEnabled(boolean discoveryAutoScanEnabled) { this.discoveryAutoScanEnabled = discoveryAutoScanEnabled; }
    public long getComponentReconcileIntervalMs() { return componentReconcileIntervalMs; }
    public void setComponentReconcileIntervalMs(long componentReconcileIntervalMs) { this.componentReconcileIntervalMs = componentReconcileIntervalMs; }
    public long getEventSyncIntervalMs() { return eventSyncIntervalMs; }
    public void setEventSyncIntervalMs(long eventSyncIntervalMs) { this.eventSyncIntervalMs = eventSyncIntervalMs; }
    public long getEventRetentionCleanupIntervalMs() { return eventRetentionCleanupIntervalMs; }
    public void setEventRetentionCleanupIntervalMs(long eventRetentionCleanupIntervalMs) { this.eventRetentionCleanupIntervalMs = eventRetentionCleanupIntervalMs; }
    public long getAlertEvaluationIntervalMs() { return alertEvaluationIntervalMs; }
    public void setAlertEvaluationIntervalMs(long alertEvaluationIntervalMs) { this.alertEvaluationIntervalMs = alertEvaluationIntervalMs; }
    public long getDiscoveryScanIntervalMs() { return discoveryScanIntervalMs; }
    public void setDiscoveryScanIntervalMs(long discoveryScanIntervalMs) { this.discoveryScanIntervalMs = discoveryScanIntervalMs; }
    public long getStrategyReconcileIntervalMs() { return strategyReconcileIntervalMs; }
    public void setStrategyReconcileIntervalMs(long strategyReconcileIntervalMs) { this.strategyReconcileIntervalMs = strategyReconcileIntervalMs; }
    public int getRetentionDays() { return retentionDays; }
    public void setRetentionDays(int retentionDays) { this.retentionDays = retentionDays; }
    public int getMaxExportRows() { return maxExportRows; }
    public void setMaxExportRows(int maxExportRows) { this.maxExportRows = maxExportRows; }
}
