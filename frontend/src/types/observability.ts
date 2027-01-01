import type { Sample } from './monitoring'

export type Dict = Record<string, any>

export interface PageResult<T = Dict> {
  items: T[]
  total: number
  page: number
  page_size: number
  summary?: Dict
}

export interface MetricSeries {
  name?: string
  labels?: Record<string, string>
  samples: Sample[]
}

export interface ComponentSummaryItem {
  component_type: string
  name: string
  description?: string
  instance_count: number
  ready_count: number
  target_up_count: number
  target_total_count: number
  health_status: 'healthy' | 'degraded' | 'down' | 'unknown' | string
  loopback_count?: number
  metrics_available?: boolean
  [key: string]: any
}

export interface ComponentListResponse {
  items: ComponentSummaryItem[]
  summary?: Dict
}

export interface ComponentInstance {
  component_type?: string
  component_label?: string
  pod_name: string
  namespace: string
  node_name?: string
  pod_ip?: string
  host_ip?: string
  instance?: string
  endpoint?: string
  scheme?: string
  port?: number
  metrics_path?: string
  ready?: boolean
  phase?: string
  loopback_bound?: boolean
  tcp_reachable?: boolean
  up?: boolean | null
  health?: string
  service_name?: string
  notes?: string
  labels?: Record<string, string>
  [key: string]: any
}

export interface PrometheusStatus {
  reachable: boolean
  targets_total?: number
  targets_up?: number
  targets_down?: number
  component_targets_up?: number
  component_targets_total?: number
  timestamp?: string
  [key: string]: any
}

export interface MetricCode {
  code: string
  name: string
  component_type: string
  unit: string
  type?: string
  description?: string
  tags?: string[]
}

export interface MetricCodeListResponse {
  items: MetricCode[]
  total: number
  families?: Array<{ prefix: string; count: number }>
}

export interface MetricMapping {
  id: number
  mapping_key: string
  version: number
  component_type: string
  target_metric_code: string
  source_metric: string
  source_pattern: string
  promql_template: string
  unit: string
  value_multiplier: number
  value_offset: number
  tag_mappings: Dict
  default_labels: Dict
  priority: number
  status: string
  description?: string
  digest?: string
  created_at?: string
  published_at?: string | null
  [key: string]: any
}

export interface MetricTemplate {
  id: number
  template_key: string
  version: number
  component_type: string
  name: string
  description?: string
  status: string
  builtin?: boolean
  allow_unmapped?: boolean
  metrics: string[]
  params: Dict
  rendered?: Dict
  mapping_ids?: number[]
  digest?: string
  created_at?: string
  published_at?: string | null
  [key: string]: any
}

export interface TemplatePreview {
  valid: boolean
  component_type?: string
  coverage?: Array<{ metric_code: string; mapped: boolean; mapping_id?: number; promql?: string }>
  uncovered_metrics?: string[]
  promql?: Record<string, string>
  scrape_configs?: Dict[]
  resources?: Dict[]
  digest?: string
  warnings?: string[]
  dry_run_results?: any
  [key: string]: any
}

export interface TemplateBinding {
  id: number
  cluster_id: string
  component_type: string
  template_key: string
  template_version: number
  template_id: number
  previous_template_id?: number | null
  status: string
  health_status: string
  expected_digest?: string
  applied_digest?: string
  resources?: Dict[]
  params_override?: Dict
  desired?: boolean
  heartbeat_at?: string | null
  last_sync_at?: string | null
  last_error?: string
  reconcile_count?: number
  [key: string]: any
}

export interface DiscoveryRule {
  id: number
  rule_key: string
  version: number
  name: string
  app_type: string
  component_type: string
  status: string
  enabled: boolean
  priority: number
  builtin?: boolean
  match_conditions: Dict
  probes: Dict[]
  metadata_mapping: Dict
  fallback: Dict
  digest?: string
  created_at?: string
  published_at?: string | null
  [key: string]: any
}

export interface DiscoveryTask {
  id: number
  task_type: string
  scope: Dict
  status: string
  total_count: number
  succeeded_count: number
  undiscoverable_count: number
  failed_count: number
  skipped_count: number
  retry_count: number
  error_summary?: string
  created_by?: string
  created_at?: string
  started_at?: string | null
  finished_at?: string | null
  items?: Dict[]
  [key: string]: any
}

export interface ServiceProfile {
  id: number
  pod_uid: string
  namespace: string
  pod_name: string
  node_name?: string
  workload_kind?: string
  workload_name?: string
  service_name?: string
  app_type: string
  component_type?: string
  framework?: string
  version?: string
  jvm_version?: string
  pid?: string
  ports: Dict[]
  management_port?: number | null
  metrics_path?: string
  protocol?: string
  jvm_args?: string
  labels: Dict
  annotations: Dict
  evidence: Dict
  confidence?: string
  discovery_status: string
  image?: string
  profile_version?: number
  cmdb_version?: number
  cmdb_sync_status?: string
  cmdb_sync_error?: string
  last_discovered_at?: string
  last_seen_at?: string
  created_at?: string
  updated_at?: string
  [key: string]: any
}

export interface CmdbRecord {
  id: number
  workload_key: string
  namespace: string
  workload_kind: string
  workload_name: string
  app_type: string
  framework?: string
  module_type?: string
  versions: string[]
  source: string
  version: number
  sync_status: string
  last_sync_at?: string | null
  last_error?: string
  updated_at?: string
  [key: string]: any
}

export interface StrategyTemplate {
  id: number
  template_key: string
  version: number
  name: string
  component_type: string
  status: string
  builtin?: boolean
  scrape_config: Dict
  alert_config: Dict
  metric_definitions: Array<{ code: string; title?: string; unit?: string; promql_template?: string; [key: string]: any }>
  digest?: string
  created_at?: string
  published_at?: string | null
  [key: string]: any
}

export interface StrategyMapping {
  id: number
  mapping_key: string
  version: number
  name: string
  app_type: string
  framework_regex?: string
  version_regex?: string
  priority: number
  enabled: boolean
  strategy_template_id: number
  params?: Dict
  builtin?: boolean
  [key: string]: any
}

export interface StrategyBinding {
  id: number
  binding_key: string
  pod_uid: string
  namespace: string
  pod_name: string
  profile_id: number
  strategy_template_id: number
  strategy_template_key: string
  strategy_version: number
  monitor_name: string
  monitor_namespace: string
  rendered_spec: Dict
  desired_digest?: string
  applied_digest?: string
  status: string
  cmdb_sync_status?: string
  cmdb_version?: number
  last_error?: string
  bound_at?: string | null
  last_sync_at?: string | null
  [key: string]: any
}

export interface MetricQueryResult {
  pod_uid?: string
  namespace?: string
  pod_name?: string
  app_type?: string
  metric_code?: string
  title?: string
  unit?: string
  series: MetricSeries[]
  [key: string]: any
}

export interface K8sEventItem {
  id: number
  event_uid: string
  namespace: string
  type: string
  reason: string
  category: string
  message: string
  involved_kind?: string
  involved_name?: string
  pod_name?: string
  workload_kind?: string
  workload_name?: string
  node_name?: string
  count: number
  source_component?: string
  first_time?: string | null
  last_time?: string | null
  event_time?: string | null
  ingest_time?: string | null
  labels: Record<string, string>
  raw?: Dict
  [key: string]: any
}

export interface EventSummary {
  total: number
  warning_count: number
  normal_count: number
  by_type?: Array<{ name: string; value: number }>
  by_reason?: Array<{ name: string; value: number }>
  by_category?: Array<{ name: string; value: number }>
  by_namespace?: Array<{ name: string; value: number }>
  trend?: Array<{ bucket_start_ms?: number; bucket_start?: string; count: number; warning_count?: number; normal_count?: number }>
  [key: string]: any
}

export interface EventRetentionItem {
  category: string
  label?: string
  retention_days: number
  enabled?: boolean
  last_cleanup_at?: string | null
  last_deleted_count?: number
  [key: string]: any
}

export interface EventCollectorStatus {
  checkpoint?: {
    cursor?: string
    resource_version?: string
    watch_connected?: boolean
    last_sync_at?: string
    last_event_time?: string
    last_error?: string
    resync_count?: number
  }
  collector?: Dict
  database?: { total?: number; oldest_last_time?: string; newest_last_time?: string }
  lag_ms?: number
  syncing?: boolean
  [key: string]: any
}

export interface AlertRule {
  id: number
  rule_key: string
  name: string
  mode: 'SINGLE' | 'COUNT' | string
  severity: string
  enabled: boolean
  builtin?: boolean
  conditions: Dict
  dedupe_window_seconds: number
  silence_until_ms?: number | null
  silence_until?: string | null
  target_type: string
  target_url?: string
  target_headers?: Dict
  created_at?: string
  updated_at?: string
  last_triggered_at?: string | null
  [key: string]: any
}

export interface EventAlert {
  id: number
  fingerprint: string
  rule_id: number
  rule_key: string
  rule_name: string
  mode: string
  severity: string
  status: string
  acknowledged: boolean
  acknowledged_by?: string | null
  labels: Dict
  annotations: Dict
  first_event_time?: string | null
  last_event_time?: string | null
  firing_at?: string | null
  resolved_at?: string | null
  occurrence_count: number
  notification_status: string
  notification_attempts?: number
  notify_error?: string
  deliveries?: Dict[]
  recent_events?: Dict[]
  [key: string]: any
}
