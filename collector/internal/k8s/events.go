package k8s

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	corev1 "k8s.io/api/core/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/watch"
)

const (
	defaultEventRingCapacity = 20000
	maxEventSnapshotItems    = 50000
)

type EventItem struct {
	EventUID           string            `json:"event_uid"`
	UID                string            `json:"uid"`
	Namespace          string            `json:"namespace"`
	InvolvedKind       string            `json:"involved_kind"`
	InvolvedName       string            `json:"involved_name"`
	InvolvedUID        string            `json:"involved_uid"`
	InvolvedAPIVersion string            `json:"involved_api_version"`
	FieldPath          string            `json:"field_path"`
	PodName            string            `json:"pod_name"`
	WorkloadKind       string            `json:"workload_kind"`
	WorkloadName       string            `json:"workload_name"`
	NodeName           string            `json:"node_name"`
	Reason             string            `json:"reason"`
	Message            string            `json:"message"`
	Type               string            `json:"type"`
	Action             string            `json:"action"`
	Count              int64             `json:"count"`
	FirstTime          *string           `json:"first_time"`
	LastTime           *string           `json:"last_time"`
	EventTime          *string           `json:"event_time"`
	FirstTimeMS        int64             `json:"first_time_ms"`
	LastTimeMS         int64             `json:"last_time_ms"`
	EventTimeMS        int64             `json:"event_time_ms"`
	SourceComponent    string            `json:"source_component"`
	ReportingInstance  string            `json:"reporting_instance"`
	ResourceVersion    string            `json:"resource_version"`
	Labels             map[string]string `json:"labels"`
	Seq                uint64            `json:"seq"`
	ChangeType         string            `json:"change_type"`
	IngestTimeMS       int64             `json:"ingest_time_ms"`
}

type EventStatus struct {
	Started         bool   `json:"started"`
	WatchConnected  bool   `json:"watch_connected"`
	ResourceVersion string `json:"resource_version"`
	LastSyncTime    string `json:"last_sync_time"`
	LastEventTime   string `json:"last_event_time"`
	LastError       string `json:"last_error"`
	BufferSize      int    `json:"buffer_size"`
	OldestCursor    string `json:"oldest_cursor"`
	LatestCursor    string `json:"latest_cursor"`
	RelistCount     int64  `json:"relist_count"`
	StartedAt       string `json:"started_at"`
}

type EventQueryResponse struct {
	Items         []EventItem `json:"items"`
	NextCursor    string      `json:"next_cursor"`
	HasMore       bool        `json:"has_more"`
	ResetRequired bool        `json:"reset_required"`
	Status        EventStatus `json:"status"`
}

type eventCache struct {
	mu       sync.Mutex
	cluster  string
	capacity int
	ring     []EventItem
	start    int
	count    int
	latestSeq uint64
	current  map[string]EventItem

	started         bool
	watchConnected  bool
	resourceVersion string
	lastSyncTime    string
	lastEventTime   string
	lastError       string
	relistCount     int64
	startedAt       string

	syncedOnce sync.Once
	syncedCh   chan struct{}
}

func newEventCache(capacity int, cluster string) *eventCache {
	if capacity <= 0 {
		capacity = defaultEventRingCapacity
	}
	now := time.Now().UTC().Format(time.RFC3339)
	return &eventCache{
		cluster:   cluster,
		capacity:  capacity,
		ring:      make([]EventItem, capacity),
		current:   make(map[string]EventItem),
		started:   true,
		startedAt: now,
		syncedCh:  make(chan struct{}),
	}
}

func (c *eventCache) signalSynced() {
	c.syncedOnce.Do(func() { close(c.syncedCh) })
}

func microTimePtr(t metav1.MicroTime) (*string, int64) {
	if t.IsZero() {
		return nil, 0
	}
	s := t.UTC().Format(time.RFC3339)
	return &s, t.UTC().UnixMilli()
}

func timeMetaPtr(t metav1.Time) (*string, int64) {
	if t.IsZero() {
		return nil, 0
	}
	s := t.UTC().Format(time.RFC3339)
	return &s, t.UTC().UnixMilli()
}

func buildEventItem(ev *corev1.Event, cluster, changeType string) EventItem {
	ns := ev.Namespace
	if ns == "" {
		ns = ev.InvolvedObject.Namespace
	}
	invKind := ev.InvolvedObject.Kind
	invName := ev.InvolvedObject.Name

	// first_time
	firstPtr, firstMS := timeMetaPtr(ev.FirstTimestamp)
	if firstPtr == nil {
		firstPtr, firstMS = microTimePtr(ev.EventTime)
	}
	if firstPtr == nil && ev.Series != nil {
		firstPtr, firstMS = microTimePtr(ev.Series.LastObservedTime)
	}
	if firstPtr == nil {
		firstPtr, firstMS = timeMetaPtr(ev.LastTimestamp)
	}

	// last_time: EventTime / Series.LastObservedTime / LastTimestamp / FirstTimestamp
	lastPtr, lastMS := microTimePtr(ev.EventTime)
	if lastPtr == nil && ev.Series != nil {
		lastPtr, lastMS = microTimePtr(ev.Series.LastObservedTime)
	}
	if lastPtr == nil {
		lastPtr, lastMS = timeMetaPtr(ev.LastTimestamp)
	}
	if lastPtr == nil {
		lastPtr, lastMS = timeMetaPtr(ev.FirstTimestamp)
	}

	eventPtr, eventMS := microTimePtr(ev.EventTime)

	count := int64(ev.Count)
	if ev.Series != nil {
		count = int64(ev.Series.Count)
	}

	eventUID := string(ev.UID)
	if eventUID == "" {
		firstStr := ""
		if firstPtr != nil {
			firstStr = *firstPtr
		}
		sum := sha256.Sum256([]byte(strings.Join([]string{cluster, ns, invKind, invName, ev.Reason, firstStr}, "\x1f")))
		eventUID = hex.EncodeToString(sum[:])
	}

	podName := ""
	workloadKind := ""
	workloadName := ""
	nodeName := ev.Source.Host
	switch invKind {
	case "Pod":
		podName = invName
	case "Deployment", "ReplicaSet", "DaemonSet", "StatefulSet", "Job":
		workloadKind = invKind
		workloadName = invName
	case "Node":
		nodeName = invName
	}

	labelsMap := make(map[string]string, len(ev.Labels)+4)
	if ns != "" {
		labelsMap["namespace"] = ns
	}
	if ev.Type != "" {
		labelsMap["type"] = ev.Type
	}
	if ev.Reason != "" {
		labelsMap["reason"] = ev.Reason
	}
	if invKind != "" {
		labelsMap["involved_kind"] = invKind
	}
	for k, v := range ev.Labels {
		labelsMap[k] = v
	}

	sourceComponent := ev.ReportingController
	if sourceComponent == "" {
		sourceComponent = ev.Source.Component
	}

	return EventItem{
		EventUID:           eventUID,
		UID:                string(ev.UID),
		Namespace:          ns,
		InvolvedKind:       invKind,
		InvolvedName:       invName,
		InvolvedUID:        string(ev.InvolvedObject.UID),
		InvolvedAPIVersion: ev.InvolvedObject.APIVersion,
		FieldPath:          ev.InvolvedObject.FieldPath,
		PodName:            podName,
		WorkloadKind:       workloadKind,
		WorkloadName:       workloadName,
		NodeName:           nodeName,
		Reason:             ev.Reason,
		Message:            ev.Message,
		Type:               ev.Type,
		Action:             ev.Action,
		Count:              count,
		FirstTime:          firstPtr,
		LastTime:           lastPtr,
		EventTime:          eventPtr,
		FirstTimeMS:        firstMS,
		LastTimeMS:         lastMS,
		EventTimeMS:        eventMS,
		SourceComponent:    sourceComponent,
		ReportingInstance:  ev.ReportingInstance,
		ResourceVersion:    ev.ResourceVersion,
		Labels:             labelsMap,
		ChangeType:         changeType,
		IngestTimeMS:       time.Now().UnixMilli(),
	}
}

func (c *eventCache) appendRingLocked(item EventItem) EventItem {
	c.latestSeq++
	item.Seq = c.latestSeq
	if c.count < c.capacity {
		idx := (c.start + c.count) % c.capacity
		c.ring[idx] = item
		c.count++
	} else {
		c.ring[c.start] = item
		c.start = (c.start + 1) % c.capacity
	}
	return item
}

func (c *eventCache) applyListLocked(events []corev1.Event, rv string) {
	c.current = make(map[string]EventItem, len(events))
	for i := range events {
		item := buildEventItem(&events[i], c.cluster, "SYNC")
		item = c.appendRingLocked(item)
		c.current[item.EventUID] = item
	}
	if rv != "" {
		c.resourceVersion = rv
	}
	c.lastSyncTime = time.Now().UTC().Format(time.RFC3339)
	c.lastError = ""
	c.started = true
}

func (c *eventCache) initFromList(events []corev1.Event, rv string) {
	c.mu.Lock()
	c.applyListLocked(events, rv)
	c.mu.Unlock()
	c.signalSynced()
}

func (c *eventCache) applyRelist(events []corev1.Event, rv string) {
	c.mu.Lock()
	c.applyListLocked(events, rv)
	c.mu.Unlock()
	c.signalSynced()
}

func (c *eventCache) applyWatchLocked(ev *corev1.Event, changeType string) {
	if changeType == "ADDED" {
		tmp := buildEventItem(ev, c.cluster, changeType)
		if _, exists := c.current[tmp.EventUID]; exists {
			changeType = "MODIFIED"
		}
	}
	item := buildEventItem(ev, c.cluster, changeType)
	item = c.appendRingLocked(item)
	c.current[item.EventUID] = item
	if ev.ResourceVersion != "" {
		c.resourceVersion = ev.ResourceVersion
	}
	if item.LastTime != nil {
		c.lastEventTime = *item.LastTime
	} else {
		c.lastEventTime = time.Now().UTC().Format(time.RFC3339)
	}
}

func (c *eventCache) onAdd(ev *corev1.Event) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.applyWatchLocked(ev, "ADDED")
}

func (c *eventCache) onModify(ev *corev1.Event) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.applyWatchLocked(ev, "MODIFIED")
}

func (c *eventCache) onDelete(ev *corev1.Event) {
	c.mu.Lock()
	defer c.mu.Unlock()
	item := buildEventItem(ev, c.cluster, "DELETED")
	item = c.appendRingLocked(item)
	delete(c.current, item.EventUID)
	if ev.ResourceVersion != "" {
		c.resourceVersion = ev.ResourceVersion
	}
	c.lastEventTime = time.Now().UTC().Format(time.RFC3339)
}

func (c *eventCache) onBookmark(rv string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if rv != "" {
		c.resourceVersion = rv
	}
}

func (c *eventCache) onGone() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.watchConnected = false
	c.relistCount++
}

func (c *eventCache) handleGoneRelist(events []corev1.Event, rv string) {
	c.mu.Lock()
	c.watchConnected = false
	c.relistCount++
	c.applyListLocked(events, rv)
	c.mu.Unlock()
	c.signalSynced()
}

func (c *eventCache) handleWatchEvent(evType watch.EventType, obj runtime.Object) {
	switch evType {
	case watch.Added:
		if e, ok := obj.(*corev1.Event); ok {
			c.onAdd(e)
		}
	case watch.Modified:
		if e, ok := obj.(*corev1.Event); ok {
			c.onModify(e)
		}
	case watch.Deleted:
		if e, ok := obj.(*corev1.Event); ok {
			c.onDelete(e)
		}
	case watch.Bookmark:
		if o, ok := obj.(metav1.Object); ok {
			c.onBookmark(o.GetResourceVersion())
		}
	}
}

func (c *eventCache) setWatchConnected(connected bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.watchConnected = connected
}

func (c *eventCache) setLastError(err error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if err != nil {
		c.lastError = err.Error()
	}
}

func (c *eventCache) getResourceVersion() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.resourceVersion
}

func (c *eventCache) statusLocked() EventStatus {
	oldest := uint64(0)
	if c.count > 0 {
		oldest = c.ring[c.start].Seq
	}
	return EventStatus{
		Started:         c.started,
		WatchConnected:  c.watchConnected,
		ResourceVersion: c.resourceVersion,
		LastSyncTime:    c.lastSyncTime,
		LastEventTime:   c.lastEventTime,
		LastError:       c.lastError,
		BufferSize:      c.count,
		OldestCursor:    strconv.FormatUint(oldest, 10),
		LatestCursor:    strconv.FormatUint(c.latestSeq, 10),
		RelistCount:     c.relistCount,
		StartedAt:       c.startedAt,
	}
}

func (c *eventCache) snapshotStatus() EventStatus {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.statusLocked()
}

func (c *eventCache) query(cursorStr string, limit int, reset bool) (*EventQueryResponse, error) {
	var cv uint64
	hasCursor := cursorStr != ""
	if hasCursor {
		n, err := strconv.ParseUint(cursorStr, 10, 64)
		if err != nil {
			return nil, validationError("invalid cursor")
		}
		cv = n
	}
	if limit <= 0 {
		limit = 500
	}
	if limit > 2000 {
		limit = 2000
	}

	c.mu.Lock()
	defer c.mu.Unlock()

	snapshot := reset
	resetRequired := false
	if !reset && c.count > 0 {
		oldest := c.ring[c.start].Seq
		if cv < oldest-1 {
			snapshot = true
			resetRequired = true
		}
	}

	if snapshot {
		items := make([]EventItem, 0, len(c.current))
		for _, item := range c.current {
			items = append(items, item)
		}
		sort.Slice(items, func(i, j int) bool {
			if items[i].Seq != items[j].Seq {
				return items[i].Seq < items[j].Seq
			}
			return items[i].EventUID < items[j].EventUID
		})
		if len(items) > maxEventSnapshotItems {
			items = items[:maxEventSnapshotItems]
		}
		return &EventQueryResponse{
			Items:         items,
			NextCursor:    strconv.FormatUint(c.latestSeq, 10),
			HasMore:       false,
			ResetRequired: resetRequired,
			Status:        c.statusLocked(),
		}, nil
	}

	out := make([]EventItem, 0, limit)
	hasMore := false
	for i := 0; i < c.count; i++ {
		item := c.ring[(c.start+i)%c.capacity]
		if item.Seq <= cv {
			continue
		}
		if len(out) < limit {
			out = append(out, item)
		} else {
			hasMore = true
			break
		}
	}

	nextCursor := strconv.FormatUint(c.latestSeq, 10)
	if len(out) > 0 {
		nextCursor = strconv.FormatUint(out[len(out)-1].Seq, 10)
	} else if hasCursor {
		nextCursor = strconv.FormatUint(cv, 10)
	}

	return &EventQueryResponse{
		Items:         out,
		NextCursor:    nextCursor,
		HasMore:       hasMore,
		ResetRequired: false,
		Status:        c.statusLocked(),
	}, nil
}

func (s *Service) ensureEventCache() *eventCache {
	s.eventMu.Lock()
	defer s.eventMu.Unlock()
	if s.eventCache != nil {
		return s.eventCache
	}
	c := newEventCache(s.EventRingCapacity, s.CurrentContext)
	s.eventCache = c
	go s.runEventWatchLoop(s.context(), c)
	return c
}

func (s *Service) GetEvents(ctx context.Context, cursorRaw, limitRaw, resetRaw string) (*EventQueryResponse, error) {
	c := s.ensureEventCache()

	select {
	case <-c.syncedCh:
	case <-ctx.Done():
	case <-time.After(3 * time.Second):
	}

	limit := 500
	if limitRaw != "" {
		if n, err := strconv.Atoi(limitRaw); err == nil {
			limit = n
			if limit < 1 {
				limit = 1
			}
			if limit > 2000 {
				limit = 2000
			}
		}
	}
	reset := strings.EqualFold(resetRaw, "true") || resetRaw == "1"
	return c.query(cursorRaw, limit, reset)
}

func (s *Service) listAllEvents(ctx context.Context) ([]corev1.Event, string, error) {
	opts := metav1.ListOptions{Limit: 500}
	out := make([]corev1.Event, 0)
	rv := ""
	for {
		list, err := s.Clientset.CoreV1().Events("").List(ctx, opts)
		if err != nil {
			return nil, "", err
		}
		out = append(out, list.Items...)
		if rv == "" {
			rv = list.ResourceVersion
		}
		if list.Continue == "" {
			break
		}
		opts.Continue = list.Continue
	}
	return out, rv, nil
}

func isGoneError(err error) bool {
	if err == nil {
		return false
	}
	if apierrors.IsGone(err) || apierrors.IsResourceExpired(err) {
		return true
	}
	var st apierrors.APIStatus
	if errors.As(err, &st) && st.Status().Code == 410 {
		return true
	}
	return false
}

func isGoneObject(obj runtime.Object) bool {
	if obj == nil {
		return false
	}
	return isGoneError(apierrors.FromObject(obj))
}

func watchErrorFromObject(obj runtime.Object) error {
	if obj == nil {
		return errors.New("watch error event")
	}
	return apierrors.FromObject(obj)
}

func sleepWithContext(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func nextWatchBackoff(d time.Duration) time.Duration {
	next := d * 2
	if next > 15*time.Second {
		return 15 * time.Second
	}
	return next
}

func (s *Service) reconcileEventList(ctx context.Context, c *eventCache) bool {
	c.onGone()
	events, rv, err := s.listAllEvents(ctx)
	if err != nil {
		if ctx.Err() == nil {
			c.setLastError(err)
		}
		return false
	}
	c.applyRelist(events, rv)
	return true
}

func (s *Service) runEventWatchLoop(ctx context.Context, c *eventCache) {
	backoff := 500 * time.Millisecond

	for {
		if ctx.Err() != nil {
			return
		}
		events, rv, err := s.listAllEvents(ctx)
		if err == nil {
			c.initFromList(events, rv)
			break
		}
		c.setLastError(err)
		if !sleepWithContext(ctx, backoff) {
			return
		}
		backoff = nextWatchBackoff(backoff)
	}
	backoff = 500 * time.Millisecond

	for ctx.Err() == nil {
		rv := c.getResourceVersion()
		timeoutSec := int64(300)
		watcher, err := s.Clientset.CoreV1().Events("").Watch(ctx, metav1.ListOptions{
			ResourceVersion:     rv,
			AllowWatchBookmarks: true,
			TimeoutSeconds:      &timeoutSec,
		})
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			c.setWatchConnected(false)
			c.setLastError(err)
			if isGoneError(err) {
				if s.reconcileEventList(ctx, c) {
					backoff = 500 * time.Millisecond
					continue
				}
			}
			if !sleepWithContext(ctx, backoff) {
				return
			}
			backoff = nextWatchBackoff(backoff)
			continue
		}

		c.setWatchConnected(true)
		connectedAt := time.Now()
		gotEvent := false
		relisted := false

	watchLoop:
		for {
			select {
			case <-ctx.Done():
				watcher.Stop()
				c.setWatchConnected(false)
				return
			case ev, ok := <-watcher.ResultChan():
				if !ok {
					watcher.Stop()
					c.setWatchConnected(false)
					break watchLoop
				}
				if ev.Type == watch.Error {
					watcher.Stop()
					c.setWatchConnected(false)
					errObj := watchErrorFromObject(ev.Object)
					if isGoneError(errObj) || isGoneObject(ev.Object) {
						if s.reconcileEventList(ctx, c) {
							relisted = true
						}
						break watchLoop
					}
					c.setLastError(errObj)
					break watchLoop
				}
				c.handleWatchEvent(ev.Type, ev.Object)
				gotEvent = true
			}
		}

		if ctx.Err() != nil {
			return
		}
		if relisted {
			backoff = 500 * time.Millisecond
			continue
		}
		if gotEvent || time.Since(connectedAt) > 5*time.Second {
			backoff = 500 * time.Millisecond
		}
		if !sleepWithContext(ctx, backoff) {
			return
		}
		backoff = nextWatchBackoff(backoff)
	}
}
