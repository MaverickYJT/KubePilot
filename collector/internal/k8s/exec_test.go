package k8s

import (
	"context"
	"errors"
	"fmt"
	"io"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/client-go/kubernetes/fake"
	utilexec "k8s.io/client-go/util/exec"
)

func runningExecPod(name, ns, node string) *corev1.Pod {
	return &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{Name: name, Namespace: ns, UID: types.UID("uid-" + name)},
		Spec: corev1.PodSpec{
			NodeName:   node,
			Containers: []corev1.Container{{Name: "app", Image: "img"}, {Name: "sidecar", Image: "img2"}},
		},
		Status: corev1.PodStatus{Phase: corev1.PodRunning},
	}
}

func TestValidateReadonlyCommand(t *testing.T) {
	forbidden := [][]string{
		{},
		{"cat", "/etc/passwd"},
		{"sh", "-c", "ps"},
		{"bash", "-c", "ls"},
		{"ps; id"},
		{"ps", ";", "id"},
		{"printenv", "TOKEN"},
		{"printenv", "DB_PASSWORD"},
		{"printenv"},
		{"printenv", "JAVA_VERSION", "JAVA_HOME"},
		{"ps", "$HOME"},
		{"ps", "`id`"},
		{"echo", "`whoami`"},
		{"cat", "/proc/1/cmdline|id"},
		{"cat", "/proc/1/cmdline\n"},
		{"cat", ""},
		{"/bin/ps", "-eo", "args"},
		{"./ps", "-eo", "args"},
		{"cat", "/proc/self/cmdline"},
		{"cat", "/proc/1/cmdline", "/proc/version"},
		{"cat", "--", "/proc/1/cmdline"},
		{"ls", "-R", "/opt"},
		{"ls", "-la", "/opt"},
		{"ls", "-1", "/opt/../etc"},
		{"ls", "/etc"},
		{"ls", "/opt2"},
		{"ls", "/usr/local_evil"},
		{"java", "-jar", "app.jar"},
		{"java"},
		{"nginx", "-s", "reload"},
		{"httpd", "-k", "restart"},
		{"ps", "-eo", "args", "a", "b", "c", "d"},
		{strings.Repeat("a", 257), "x"},
	}
	for _, cmd := range forbidden {
		err := ValidateReadonlyCommand(cmd)
		if err == nil {
			t.Errorf("expected forbidden for %v", cmd)
			continue
		}
		var apiErr *APIError
		if !errors.As(err, &apiErr) || apiErr.StatusCode != 422 || apiErr.Code != "script_forbidden" {
			t.Errorf("expected 422 script_forbidden for %v, got %v", cmd, err)
		}
	}

	allowed := [][]string{
		{"ps", "-eo", "args"},
		{"ps", "-ef"},
		{"ps", "aux"},
		{"ps", "-o", "pid,args,comm"},
		{"cat", "/proc/1/cmdline"},
		{"cat", "/proc/version"},
		{"ls", "-1", "/opt"},
		{"ls", "-l", "/app"},
		{"ls", "/usr/local"},
		{"ls", "/workspace"},
		{"printenv", "JAVA_VERSION"},
		{"printenv", "APP_VERSION"},
		{"printenv", "THS_VERSION"},
		{"java", "-version"},
		{"nginx", "-v"},
		{"httpd", "-v"},
	}
	for _, cmd := range allowed {
		if err := ValidateReadonlyCommand(cmd); err != nil {
			t.Errorf("expected allowed for %v, got %v", cmd, err)
		}
	}
}

func TestExecInPodExecutionOutcomes(t *testing.T) {
	pod := runningExecPod("pod-a", "ns-a", "node-1")
	cs := fake.NewSimpleClientset([]runtime.Object{pod}...)
	svc := NewService(cs, nil, "ctx")

	// 1. policy rejection does not call executor or K8s API
	var calls int32
	svc.PodExecutor = func(ctx context.Context, ns, p, c string, command []string, stdout, stderr io.Writer) error {
		atomic.AddInt32(&calls, 1)
		return nil
	}
	_, err := svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Command: []string{"cat", "/etc/passwd"}})
	assertAPIErrorCode(t, err, 422, "script_forbidden")
	if atomic.LoadInt32(&calls) != 0 {
		t.Fatal("executor must not be called for forbidden script")
	}

	// non-running pod rejected
	pending := runningExecPod("pending-pod", "ns-a", "node-1")
	pending.Status.Phase = corev1.PodPending
	_, _ = cs.CoreV1().Pods("ns-a").Create(context.Background(), pending, metav1.CreateOptions{})
	_, err = svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pending-pod", Command: []string{"ps", "-eo", "args"}})
	assertAPIErrorCode(t, err, 422, "validation_error")

	// missing container rejected
	_, err = svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Container: "ghost", Command: []string{"ps", "-eo", "args"}})
	assertAPIErrorCode(t, err, 422, "validation_error")

	// 2. normal success + default container
	svc.PodExecutor = func(ctx context.Context, ns, p, c string, command []string, stdout, stderr io.Writer) error {
		_, _ = stdout.Write([]byte("PID ARGS\n1 java\n"))
		return nil
	}
	okRes, err := svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Container: "app", Command: []string{"ps", "-eo", "args"}})
	if err != nil {
		t.Fatalf("expected success, got %v", err)
	}
	if okRes.ExitCode != 0 || okRes.TimedOut || okRes.Truncated || okRes.Stdout != "PID ARGS\n1 java\n" || okRes.PodUID != "uid-pod-a" || okRes.Container != "app" || okRes.ExecTimestamp == "" {
		t.Fatalf("unexpected exec result: %+v", okRes)
	}

	// default container selection when empty
	okRes2, err := svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Command: []string{"ps", "-ef"}})
	if err != nil || okRes2.Container != "app" {
		t.Fatalf("default container should be app: %+v err=%v", okRes2, err)
	}

	// 3. non-zero exit via utilexec.ExitError and via message fallback
	svc.PodExecutor = func(ctx context.Context, ns, p, c string, command []string, stdout, stderr io.Writer) error {
		_, _ = stdout.Write([]byte("partial"))
		_, _ = stderr.Write([]byte("boom"))
		return utilexec.CodeExitError{Err: errors.New("exit status 7"), Code: 7}
	}
	nz, err := svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Container: "app", Command: []string{"java", "-version"}})
	if err != nil {
		t.Fatalf("non-zero exit should return 200 result without Go error, got %v", err)
	}
	if nz.ExitCode != 7 || nz.TimedOut || !strings.Contains(nz.Stderr, "boom") || !strings.Contains(nz.Stderr, "exec error:") {
		t.Fatalf("non-zero exit result mismatch: %+v", nz)
	}

	svc.PodExecutor = func(ctx context.Context, ns, p, c string, command []string, stdout, stderr io.Writer) error {
		return errors.New("command terminated with exit code 42")
	}
	nz2, _ := svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Container: "app", Command: []string{"nginx", "-v"}})
	if nz2.ExitCode != 42 {
		t.Fatalf("expected exit code 42 parsed from message, got %d", nz2.ExitCode)
	}

	svc.PodExecutor = func(ctx context.Context, ns, p, c string, command []string, stdout, stderr io.Writer) error {
		return errors.New("network pipe broken")
	}
	nz3, _ := svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Container: "app", Command: []string{"httpd", "-v"}})
	if nz3.ExitCode != 1 || nz3.TimedOut {
		t.Fatalf("default failure exit code should be 1: %+v", nz3)
	}

	// 4. timeout returns timed_out=true exit_code=-1 and partial output
	svc.PodExecutor = func(ctx context.Context, ns, p, c string, command []string, stdout, stderr io.Writer) error {
		_, _ = stdout.Write([]byte("before-timeout"))
		<-ctx.Done()
		return ctx.Err()
	}
	toRes, err := svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Container: "app", Command: []string{"ps", "-eo", "args"}, TimeoutSeconds: 1})
	if err != nil {
		t.Fatalf("timeout must not return error: %v", err)
	}
	if !toRes.TimedOut || toRes.ExitCode != -1 || toRes.Stdout != "before-timeout" {
		t.Fatalf("timeout result mismatch: %+v", toRes)
	}

	// 5. truncation drains without deadlock and caps each stream separately
	var writtenOut, writtenErr int64
	svc.PodExecutor = func(ctx context.Context, ns, p, c string, command []string, stdout, stderr io.Writer) error {
		chunk := strings.Repeat("x", 500)
		for i := 0; i < 20; i++ {
			n, _ := stdout.Write([]byte(chunk))
			writtenOut += int64(n)
		}
		for i := 0; i < 10; i++ {
			n, _ := stderr.Write([]byte(chunk))
			writtenErr += int64(n)
		}
		return nil
	}
	trRes, err := svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Container: "app", Command: []string{"ps", "aux"}, MaxOutputBytes: 1024})
	if err != nil {
		t.Fatal(err)
	}
	if !trRes.Truncated || len(trRes.Stdout) != 1024 || len(trRes.Stderr) != 1024 || trRes.ExitCode != 0 {
		t.Fatalf("truncation result mismatch: lenOut=%d lenErr=%d %+v", len(trRes.Stdout), len(trRes.Stderr), trRes)
	}
	if writtenOut != 10000 || writtenErr != 5000 {
		t.Fatalf("executor writes were not fully drained: out=%d err=%d", writtenOut, writtenErr)
	}

	// invalid limits
	_, err = svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Command: []string{"ps"}, TimeoutSeconds: 20})
	assertAPIErrorCode(t, err, 422, "validation_error")
	_, err = svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns-a", Pod: "pod-a", Command: []string{"ps"}, MaxOutputBytes: 10})
	assertAPIErrorCode(t, err, 422, "validation_error")
}

func TestExecConcurrencyLimits(t *testing.T) {
	pods := []runtime.Object{
		runningExecPod("p1", "ns", "node-a"),
		runningExecPod("p2", "ns", "node-b"),
		runningExecPod("p3", "ns", "node-c"),
	}
	cs := fake.NewSimpleClientset(pods...)
	svc := NewService(cs, nil, "ctx")

	entered := make(chan string, 64)
	release := make(chan struct{})
	var active int32
	svc.PodExecutor = func(ctx context.Context, ns, p, c string, command []string, stdout, stderr io.Writer) error {
		atomic.AddInt32(&active, 1)
		entered <- p
		select {
		case <-release:
		case <-ctx.Done():
		}
		atomic.AddInt32(&active, -1)
		return nil
	}

	// Per-node limit default = 2: two on node-a succeed, third on node-a gets 429 exec_busy.
	var wg sync.WaitGroup
	errs := make([]error, 2)
	for i := 0; i < 2; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			_, errs[i] = svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns", Pod: "p1", Container: "app", Command: []string{"ps"}})
		}(i)
	}
	<-entered
	<-entered
	_, err := svc.ExecInPod(context.Background(), ExecRequest{Namespace: "ns", Pod: "p1", Container: "app", Command: []string{"ps"}})
	assertAPIErrorCode(t, err, 429, "exec_busy")
	close(release)
	wg.Wait()
	if errs[0] != nil || errs[1] != nil {
		t.Fatalf("running execs failed: %v %v", errs[0], errs[1])
	}
	if atomic.LoadInt32(&active) != 0 {
		t.Fatal("all execs should have exited")
	}

	// Global limit default = 8: run 2 per node across 4 nodes -> 8 concurrent, 9th on node 5 rejected.
	svc2 := NewService(fake.NewSimpleClientset(pods...) , nil, "ctx")
	var podObjs []*corev1.Pod
	for n := 1; n <= 5; n++ {
		p := runningExecPod(fmt.Sprintf("gn%d", n), "ns", fmt.Sprintf("node-%d", n))
		podObjs = append(podObjs, p)
		_, _ = svc2.Clientset.CoreV1().Pods("ns").Create(context.Background(), p, metav1.CreateOptions{})
	}
	entered2 := make(chan struct{}, 64)
	release2 := make(chan struct{})
	svc2.PodExecutor = func(ctx context.Context, ns, p, c string, command []string, stdout, stderr io.Writer) error {
		entered2 <- struct{}{}
		select {
		case <-release2:
			return nil
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	var wg2 sync.WaitGroup
	var okCount int32
	for n := 0; n < 8; n++ {
		podName := fmt.Sprintf("gn%d", n/2+1)
		wg2.Add(1)
		go func(name string) {
			defer wg2.Done()
			_, err := svc2.ExecInPod(context.Background(), ExecRequest{Namespace: "ns", Pod: name, Container: "app", Command: []string{"ps"}})
			if err == nil {
				atomic.AddInt32(&okCount, 1)
			}
		}(podName)
	}
	for i := 0; i < 8; i++ {
		select {
		case <-entered2:
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for 8 concurrent execs to enter")
		}
	}
	_, err = svc2.ExecInPod(context.Background(), ExecRequest{Namespace: "ns", Pod: "gn5", Container: "app", Command: []string{"ps"}})
	assertAPIErrorCode(t, err, 429, "exec_busy")
	close(release2)
	wg2.Wait()
	if okCount != 8 {
		t.Fatalf("expected 8 successful global execs, got %d", okCount)
	}
}

func assertAPIErrorCode(t *testing.T, err error, status int, code string) {
	t.Helper()
	if err == nil {
		t.Fatalf("expected APIError %d %s, got nil", status, code)
	}
	apiErr, ok := err.(*APIError)
	if !ok || apiErr.StatusCode != status || apiErr.Code != code {
		t.Fatalf("expected APIError %d %s, got %#v", status, code, err)
	}
}
