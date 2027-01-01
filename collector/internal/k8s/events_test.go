package k8s

import (
	"context"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/watch"
	"k8s.io/client-go/kubernetes/fake"
	k8stesting "k8s.io/client-go/testing"
)

func testEvent(uid, name string, count int64) *corev1.Event {
	return &corev1.Event{
		ObjectMeta: metav1.ObjectMeta{
			Name:            name,
			Namespace:       "monitoring",
			UID:             types.UID(uid),
			ResourceVersion: "rv-" + uid,
		},
		InvolvedObject: corev1.ObjectReference{
			Kind:       "Pod",
			Namespace:  "monitoring",
			Name:       "pod-" + name,
			UID:        types.UID("pod-uid-" + uid),
			APIVersion: "v1",
			FieldPath:  "spec.containers(app)",
		},
		Reason:  "Unhealthy",
		Message: "probe failed",
		Type:    "Warning",
		Count:   int32(count),
		FirstTimestamp: metav1.NewTime(time.Unix(1700000000, 0).UTC()),
		LastTimestamp:  metav1.NewTime(time.Unix(1700000010, 0).UTC()),
		Source: corev1.EventSource{Component: "kubelet", Host: "node-1"},
	}
}

func TestEventItemFieldMapping(t *testing.T) {
	tEvent := metav1.NewMicroTime(time.UnixMilli(1700000123456).UTC())
	tSeries := metav1.NewMicroTime(time.UnixMilli(1700000456789).UTC())
	ev := testEvent("u-map", "e1", 3)
	ev.Series = &corev1.EventSeries{Count: 42, LastObservedTime: tSeries}
	ev.EventTime = tEvent
	ev.Action = "Binding"
	ev.ReportingController = "default-scheduler"
	ev.ReportingInstance = "scheduler-0"
	ev.Labels = map[string]string{"custom": "v1", "namespace": "custom-ns"}

	item := buildEventItem(ev, "cluster-x", "ADDED")
	if item.Count != 42 {
		t.Fatalf("Series.Count should take priority over Count: got %d", item.Count)
	}
	if item.LastTimeMS != tEvent.UnixMilli() || item.EventTimeMS != tEvent.UnixMilli() || item.EventTime == nil || item.LastTime == nil {
		t.Fatalf("EventTime mapping mismatch: %+v", item)
	}
	if item.FirstTimeMS != ev.FirstTimestamp.UnixMilli() {
		t.Fatalf("first_time_ms mismatch: %d", item.FirstTimeMS)
	}
	if item.InvolvedKind != "Pod" || item.InvolvedName != "pod-e1" || item.InvolvedUID != "pod-uid-u-map" || item.InvolvedAPIVersion != "v1" || item.FieldPath != "spec.containers(app)" {
		t.Fatalf("involved fields mismatch: %+v", item)
	}
	if item.PodName != "pod-e1" {
		t.Fatalf("pod_name for Pod involved should be involved name: %+v", item)
	}
	if item.SourceComponent != "default-scheduler" || item.ReportingInstance != "scheduler-0" {
		t.Fatalf("reporting fields mismatch: %+v", item)
	}
	if item.Action != "Binding" || item.NodeName != "node-1" {
		t.Fatalf("action/node_name mismatch: %+v", item)
	}
	// original labels win over supplemental labels
	if item.Labels["namespace"] != "custom-ns" || item.Labels["type"] != "Warning" || item.Labels["reason"] != "Unhealthy" || item.Labels["involved_kind"] != "Pod" || item.Labels["custom"] != "v1" {
		t.Fatalf("labels merge mismatch: %+v", item.Labels)
	}

	// without EventTime -> Series.LastObservedTime beats LastTimestamp
	ev2 := testEvent("", "e2", 2)
	ev2.Series = &corev1.EventSeries{Count: 9, LastObservedTime: tSeries}
	it2 := buildEventItem(ev2, "cluster-x", "MODIFIED")
	if it2.LastTimeMS != tSeries.UnixMilli() || it2.Count != 9 {
		t.Fatalf("Series.LastObservedTime priority failed: %+v", it2)
	}
	if it2.EventTime != nil || it2.EventTimeMS != 0 {
		t.Fatalf("event_time should be null/0 when EventTime absent: %+v", it2)
	}
	if len(it2.EventUID) != 64 || it2.EventUID != buildEventItem(ev2, "cluster-x", "ADDED").EventUID {
		t.Fatal("event_uid sha256 fallback must be stable 64-char hex when UID is empty")
	}

	// without Series -> LastTimestamp
	ev3 := testEvent("u3", "e3", 4)
	it3 := buildEventItem(ev3, "c", "ADDED")
	if it3.Count != 4 || it3.LastTimeMS != ev3.LastTimestamp.UnixMilli() {
		t.Fatalf("LastTimestamp fallback failed: %+v", it3)
	}

	// Deployment involved & Node involved
	evDep := testEvent("ud", "d1", 1)
	evDep.InvolvedObject.Kind = "Deployment"
	evDep.InvolvedObject.Name = "web-deploy"
	evDep.InvolvedObject.Namespace = "prod"
	depIt := buildEventItem(evDep, "c", "ADDED")
	if depIt.WorkloadKind != "Deployment" || depIt.WorkloadName != "web-deploy" {
		t.Fatalf("deployment workload mapping failed: %+v", depIt)
	}

	evNode := testEvent("un", "n1", 1)
	evNode.InvolvedObject.Kind = "Node"
	evNode.InvolvedObject.Name = "worker-2"
	nIt := buildEventItem(evNode, "c", "ADDED")
	if nIt.NodeName != "worker-2" || nIt.PodName != "" {
		t.Fatalf("node involved mapping failed: %+v", nIt)
	}
}

func TestEventCacheStateMachine(t *testing.T) {
	c := newEventCache(3, "ctx")

	c.initFromList([]corev1.Event{*testEvent("u1", "e1", 1), *testEvent("u2", "e2", 1)}, "rv100")
	if st := c.snapshotStatus(); st.ResourceVersion != "rv100" || st.BufferSize != 2 || st.LatestCursor != "2" || st.RelistCount != 0 || st.LastSyncTime == "" || !st.Started {
		t.Fatalf("status after initFromList mismatch: %+v", st)
	}

	// initial ring items
	r1, err := c.query("0", 100, false)
	if err != nil || len(r1.Items) != 2 || r1.Items[0].ChangeType != "SYNC" || r1.NextCursor != "2" {
		t.Fatalf("query after initFromList mismatch: %+v err=%v", r1, err)
	}

	// add u3 (seq 3), modify u1 (seq 4 -> evicts seq 1 since cap=3)
	c.onAdd(testEvent("u3", "e3", 1))
	upd := testEvent("u1", "e1", 7)
	upd.ResourceVersion = "rv-u1-2"
	c.onModify(upd)

	// cursor=1 -> 1 < oldest(2)-1? no -> incremental seq 2,3,4
	inc1, err := c.query("1", 10, false)
	if err != nil || inc1.ResetRequired || inc1.HasMore || len(inc1.Items) != 3 || inc1.NextCursor != "4" {
		t.Fatalf("incremental from 1 mismatch: %+v err=%v", inc1, err)
	}
	if inc1.Items[2].EventUID != "u1" || inc1.Items[2].ChangeType != "MODIFIED" || inc1.Items[2].Count != 7 {
		t.Fatalf("same UID update should append new seq MODIFIED item: %+v", inc1.Items[2])
	}

	// same UID only once in current map
	snapExplicit, err := c.query("", 10, true)
	if err != nil || len(snapExplicit.Items) != 3 || snapExplicit.HasMore || snapExplicit.NextCursor != "4" || snapExplicit.ResetRequired {
		t.Fatalf("reset=true snapshot mismatch: %+v", snapExplicit)
	}

	// pagination via limit
	page1, err := c.query("1", 1, false)
	if err != nil || len(page1.Items) != 1 || !page1.HasMore || page1.NextCursor != "2" {
		t.Fatalf("page1 mismatch: %+v", page1)
	}
	page2, err := c.query(page1.NextCursor, 10, false)
	if err != nil || len(page2.Items) != 2 || page2.HasMore || page2.NextCursor != "4" {
		t.Fatalf("page2 mismatch: %+v", page2)
	}

	// overflow: cursor=0 while oldest=2 -> 0 < 2-1 -> snapshot with reset_required=true
	ovf, err := c.query("0", 1, false)
	if err != nil || !ovf.ResetRequired || ovf.HasMore || len(ovf.Items) != 3 || ovf.NextCursor != "4" {
		t.Fatalf("overflow snapshot mismatch: %+v", ovf)
	}

	// tombstone delete u2 -> seq 5 appended to ring, removed from current map
	c.onDelete(testEvent("u2", "e2", 1))
	delRes, err := c.query("4", 10, false)
	if err != nil || delRes.HasMore || len(delRes.Items) != 1 {
		t.Fatalf("delete incremental mismatch: %+v", delRes)
	}
	dItem := delRes.Items[0]
	if dItem.ChangeType != "DELETED" || dItem.Seq != 5 || dItem.EventUID != "u2" || delRes.NextCursor != "5" {
		t.Fatalf("tombstone fields/cursor mismatch: %+v next=%s", dItem, delRes.NextCursor)
	}

	snapAfterDel, err := c.query("5", 500, true)
	if err != nil || len(snapAfterDel.Items) != 2 {
		t.Fatalf("tombstoned event should be removed from current map snapshot: %+v", snapAfterDel)
	}
	for _, it := range snapAfterDel.Items {
		if it.EventUID == "u2" {
			t.Fatal("deleted event still present in current map")
		}
	}

	// bookmark updates RV without advancing seq
	c.onBookmark("rv-bookmark-999")
	if st := c.snapshotStatus(); st.ResourceVersion != "rv-bookmark-999" || st.LatestCursor != "5" {
		t.Fatalf("bookmark handling mismatch: %+v", st)
	}

	// cursor ahead / empty incremental -> next_cursor preserves requested cursor
	emptyRes, err := c.query("50", 10, false)
	if err != nil || len(emptyRes.Items) != 0 || emptyRes.HasMore || emptyRes.NextCursor != "50" {
		t.Fatalf("cursor ahead incremental mismatch: %+v", emptyRes)
	}

	// 410 Gone -> onGone increments relist_count, handleGoneRelist updates map & RV
	c.setWatchConnected(true)
	c.onGone()
	if st := c.snapshotStatus(); st.WatchConnected || st.RelistCount != 1 {
		t.Fatalf("onGone should disconnect watch and bump relist_count: %+v", st)
	}
	c.applyRelist([]corev1.Event{*testEvent("u9", "e9", 1), *testEvent("u1", "e1", 7)}, "rv200")
	stAfter := c.snapshotStatus()
	if stAfter.ResourceVersion != "rv200" || stAfter.RelistCount != 1 || stAfter.LastError != "" {
		t.Fatalf("applyRelist status mismatch: %+v", stAfter)
	}
	snapAfterRelist, _ := c.query("", 10, true)
	if len(snapAfterRelist.Items) != 2 {
		t.Fatalf("relist should reconcile current map: %+v", snapAfterRelist.Items)
	}

	// combined handleGoneRelist increments relist_count by 1
	c.handleGoneRelist([]corev1.Event{*testEvent("u10", "e10", 1)}, "rv300")
	st3 := c.snapshotStatus()
	if st3.RelistCount != 2 || st3.ResourceVersion != "rv300" {
		t.Fatalf("handleGoneRelist mismatch: %+v", st3)
	}

	// invalid cursor rejected with 422 validation_error
	_, err = c.query("not-a-number", 10, false)
	assertAPIErrorCode(t, err, 422, "validation_error")
}

func TestEventBackgroundWatchLoopIntegration(t *testing.T) {
	initialEv := testEvent("init-1", "init1", 1)
	relistEv := testEvent("relist-1", "relist1", 2)

	var listCalls int32
	cs := fake.NewSimpleClientset()
	cs.PrependReactor("list", "events", func(action k8stesting.Action) (bool, runtime.Object, error) {
		n := atomic.AddInt32(&listCalls, 1)
		if n == 1 {
			return true, &corev1.EventList{
				ListMeta: metav1.ListMeta{ResourceVersion: "100"},
				Items:    []corev1.Event{*initialEv},
			}, nil
		}
		return true, &corev1.EventList{
			ListMeta: metav1.ListMeta{ResourceVersion: "200"},
			Items:    []corev1.Event{*relistEv},
		}, nil
	})

	var mu sync.Mutex
	var watchRVs []string
	w1 := watch.NewRaceFreeFake()
	w2 := watch.NewRaceFreeFake()
	cs.PrependWatchReactor("events", func(action k8stesting.Action) (bool, watch.Interface, error) {
		wa := action.(k8stesting.WatchAction)
		mu.Lock()
		watchRVs = append(watchRVs, wa.GetWatchRestrictions().ResourceVersion)
		idx := len(watchRVs)
		mu.Unlock()
		if idx == 1 {
			return true, w1, nil
		}
		return true, w2, nil
	})

	svc := NewService(cs, nil, "ctx-test")
	defer svc.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	// initial reset=true triggers lazy background start and waits for initial list
	initResp, err := svc.GetEvents(ctx, "", "500", "true")
	if err != nil {
		t.Fatal(err)
	}
	if len(initResp.Items) != 1 || initResp.Items[0].EventUID != "init-1" {
		t.Fatalf("initial events mismatch: %+v", initResp.Items)
	}
	initialCursor := initResp.NextCursor

	// watch connected becomes true
	waitUntil(t, 3*time.Second, func() bool {
		return svc.eventCache.snapshotStatus().WatchConnected
	}, "watch_connected became true")

	// send Add and Bookmark through fake watcher
	evNew := testEvent("live-1", "live1", 3)
	evNew.ResourceVersion = "101"
	w1.Add(evNew)
	w1.Action(watch.Bookmark, &corev1.Event{ObjectMeta: metav1.ObjectMeta{ResourceVersion: "150"}})

	waitUntil(t, 3*time.Second, func() bool {
		res, err := svc.GetEvents(ctx, initialCursor, "500", "false")
		if err != nil {
			return false
		}
		hasLive := false
		for _, it := range res.Items {
			if it.EventUID == "live-1" && it.ChangeType == "ADDED" {
				hasLive = true
			}
		}
		return hasLive && res.Status.ResourceVersion == "150"
	}, "live watch event and bookmark ingested with updated RV")

	// simulate 410 Gone via watch.Error Status
	w1.Error(&metav1.Status{
		TypeMeta: metav1.TypeMeta{Kind: "Status", APIVersion: "v1"},
		Status:   metav1.StatusFailure,
		Code:     410,
		Reason:   metav1.StatusReasonGone,
		Message:  "too old resource version: 150 (120)",
	})

	waitUntil(t, 4*time.Second, func() bool {
		st := svc.eventCache.snapshotStatus()
		return st.RelistCount >= 1 && st.ResourceVersion == "200"
	}, "410 Gone triggers relist with RV=200 and relist_count increment")

	mu.Lock()
	gotWatchRVs := append([]string(nil), watchRVs...)
	mu.Unlock()
	if len(gotWatchRVs) < 2 || gotWatchRVs[0] != "100" {
		t.Fatalf("expected initial watch from RV=100 and reconnect, got %v", gotWatchRVs)
	}
	lastWatchRV := gotWatchRVs[len(gotWatchRVs)-1]
	if lastWatchRV != "200" {
		t.Fatalf("expected reconnect watch after 410 to use RV=200, got last RV %q (all=%v)", lastWatchRV, gotWatchRVs)
	}

	// watch events from second watcher still work after relist
	evAfter := testEvent("after-gone", "afterg", 1)
	evAfter.ResourceVersion = "201"
	w2.Add(evAfter)
	waitUntil(t, 3*time.Second, func() bool {
		res, err := svc.GetEvents(ctx, "", "500", "true")
		if err != nil {
			return false
		}
		for _, it := range res.Items {
			if it.EventUID == "after-gone" {
				return true
			}
		}
		return false
	}, "events from second watcher ingested after 410 relist")

	// Close cancels service context and disconnects watch
	svc.Close()
	if svc.context().Err() != context.Canceled {
		t.Fatal("Close should cancel service context")
	}
	waitUntil(t, 2*time.Second, func() bool {
		return !svc.eventCache.snapshotStatus().WatchConnected
	}, "watch disconnected after Close")
}

func waitUntil(t *testing.T, timeout time.Duration, cond func() bool, desc string) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	if !cond() {
		t.Fatalf("timed out waiting for %s", desc)
	}
}
