package k8s

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/kubernetes/scheme"
	"k8s.io/client-go/tools/remotecommand"
	utilexec "k8s.io/client-go/util/exec"
)

type ExecRequest struct {
	Namespace      string   `json:"namespace"`
	Pod            string   `json:"pod"`
	Container      string   `json:"container"`
	Command        []string `json:"command"`
	TimeoutSeconds int      `json:"timeout_seconds"`
	MaxOutputBytes int      `json:"max_output_bytes"`
}

type ExecResponse struct {
	PodUID        string   `json:"pod_uid"`
	Container     string   `json:"container"`
	Command       []string `json:"command"`
	Stdout        string   `json:"stdout"`
	Stderr        string   `json:"stderr"`
	ExitCode      int      `json:"exit_code"`
	TimedOut      bool     `json:"timed_out"`
	Truncated     bool     `json:"truncated"`
	DurationMS    int64    `json:"duration_ms"`
	ExecTimestamp string   `json:"exec_timestamp"`
}

var forbiddenCommandChars = []string{";", "|", "&", ">", "<", "`", "$", "\x00", "\n", "\r"}

var allowedPrintenvVars = map[string]bool{
	"JAVA_VERSION":            true,
	"JAVA_HOME":               true,
	"APP_NAME":                true,
	"APP_VERSION":             true,
	"SERVER_PORT":             true,
	"MANAGEMENT_SERVER_PORT":  true,
	"THS_VERSION":             true,
	"TONGWEB_VERSION":         true,
	"TOMCAT_VERSION":          true,
	"CATALINA_HOME":           true,
	"CATALINA_BASE":           true,
	"OTEL_SERVICE_NAME":       true,
}

var procCmdlineRe = regexp.MustCompile(`^/proc/[0-9]+/cmdline$`)
var exitCodeRe = regexp.MustCompile(`exit code ([0-9]+)`)

func scriptForbidden(msg string) *APIError {
	return &APIError{StatusCode: 422, Code: "script_forbidden", OutcomeUnknown: false, Message: msg}
}

func validationError(msg string) *APIError {
	return &APIError{StatusCode: 422, Code: "validation_error", OutcomeUnknown: false, Message: msg}
}

func execBusy(msg string) *APIError {
	return &APIError{StatusCode: 429, Code: "exec_busy", OutcomeUnknown: false, Message: msg}
}

func isAllowedLSPath(p string) bool {
	if !strings.HasPrefix(p, "/") || strings.Contains(p, "..") {
		return false
	}
	for _, base := range []string{"/app", "/opt", "/usr/local", "/workspace"} {
		if p == base || strings.HasPrefix(p, base+"/") {
			return true
		}
	}
	return false
}

func isAllowedPSArg(arg string) bool {
	switch arg {
	case "-eo", "-ef", "aux", "pid", "args", "comm", "-o":
		return true
	}
	if strings.Contains(arg, ",") {
		parts := strings.Split(arg, ",")
		if len(parts) > 1 {
			for _, p := range parts {
				if p != "pid" && p != "args" && p != "comm" {
					return false
				}
			}
			return true
		}
	}
	return false
}

func ValidateReadonlyCommand(command []string) error {
	if len(command) < 1 || len(command) > 16 {
		return scriptForbidden("command must contain 1..16 arguments")
	}
	for _, arg := range command {
		if arg == "" || len(arg) > 256 {
			return scriptForbidden("command arguments must be non-empty and <=256 characters")
		}
		for _, ch := range forbiddenCommandChars {
			if strings.Contains(arg, ch) {
				return scriptForbidden("command contains forbidden shell metacharacter")
			}
		}
		if arg == "--" {
			return scriptForbidden("command must not contain '--'")
		}
	}

	prog := command[0]
	if strings.Contains(prog, "/") {
		return scriptForbidden("command program must be a bare name without path")
	}

	switch prog {
	case "ps":
		if len(command) < 1 || len(command)-1 > 5 {
			return scriptForbidden("ps accepts at most 5 arguments")
		}
		for _, arg := range command[1:] {
			if !isAllowedPSArg(arg) {
				return scriptForbidden("ps argument not allowed: " + arg)
			}
		}
		return nil
	case "cat":
		if len(command) != 2 {
			return scriptForbidden("cat requires exactly 1 file argument")
		}
		p := command[1]
		if p == "/proc/version" || procCmdlineRe.MatchString(p) {
			return nil
		}
		return scriptForbidden("cat path is not in read-only whitelist")
	case "ls":
		if len(command) < 2 || len(command) > 4 {
			return scriptForbidden("ls requires 2..4 arguments")
		}
		pathCount := 0
		for _, arg := range command[1:] {
			if arg == "-l" || arg == "-1" {
				continue
			}
			if strings.HasPrefix(arg, "-") {
				return scriptForbidden("ls flag not allowed: " + arg)
			}
			if !isAllowedLSPath(arg) {
				return scriptForbidden("ls path not allowed: " + arg)
			}
			pathCount++
		}
		if pathCount == 0 {
			return scriptForbidden("ls requires at least one whitelisted path")
		}
		return nil
	case "printenv":
		if len(command) != 2 {
			return scriptForbidden("printenv requires exactly 1 variable name")
		}
		if !allowedPrintenvVars[command[1]] {
			return scriptForbidden("printenv variable not allowed: " + command[1])
		}
		return nil
	case "java":
		if len(command) == 2 && command[1] == "-version" {
			return nil
		}
		return scriptForbidden("only 'java -version' is allowed")
	case "nginx":
		if len(command) == 2 && command[1] == "-v" {
			return nil
		}
		return scriptForbidden("only 'nginx -v' is allowed")
	case "httpd":
		if len(command) == 2 && command[1] == "-v" {
			return nil
		}
		return scriptForbidden("only 'httpd -v' is allowed")
	default:
		return scriptForbidden("program not in read-only whitelist: " + prog)
	}
}

type cappedWriter struct {
	mu        sync.Mutex
	buf       bytes.Buffer
	limit     int
	truncated bool
}

func (w *cappedWriter) Write(p []byte) (int, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	remaining := w.limit - w.buf.Len()
	if remaining > 0 {
		if len(p) <= remaining {
			w.buf.Write(p)
		} else {
			w.buf.Write(p[:remaining])
			w.truncated = true
		}
	} else if len(p) > 0 {
		w.truncated = true
	}
	return len(p), nil
}

func (w *cappedWriter) String() string {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.buf.String()
}

func (w *cappedWriter) Truncated() bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.truncated
}

func (s *Service) globalExecSemaphore() chan struct{} {
	s.execSemOnce.Do(func() {
		limit := s.ExecGlobalLimit
		if limit <= 0 {
			limit = 8
		}
		s.execGlobalSem = make(chan struct{}, limit)
	})
	return s.execGlobalSem
}

func (s *Service) acquireNodeExec(node string) bool {
	limit := s.ExecNodeLimit
	if limit <= 0 {
		limit = 2
	}
	s.execNodeMu.Lock()
	defer s.execNodeMu.Unlock()
	if s.execNodeCount == nil {
		s.execNodeCount = make(map[string]int)
	}
	if s.execNodeCount[node] >= limit {
		return false
	}
	s.execNodeCount[node]++
	return true
}

func (s *Service) releaseNodeExec(node string) {
	s.execNodeMu.Lock()
	defer s.execNodeMu.Unlock()
	if s.execNodeCount[node] <= 1 {
		delete(s.execNodeCount, node)
	} else {
		s.execNodeCount[node]--
	}
}

func (s *Service) runPodExecutor(ctx context.Context, namespace, pod, container string, command []string, stdout, stderr io.Writer) error {
	if s.PodExecutor != nil {
		return s.PodExecutor(ctx, namespace, pod, container, command, stdout, stderr)
	}
	return s.defaultSPDYExec(ctx, namespace, pod, container, command, stdout, stderr)
}

func (s *Service) defaultSPDYExec(ctx context.Context, namespace, pod, container string, command []string, stdout, stderr io.Writer) error {
	if s.RESTConfig == nil {
		return errors.New("rest config is not configured for exec")
	}
	if s.Clientset == nil || s.Clientset.CoreV1().RESTClient() == nil {
		return errors.New("corev1 REST client is not available for exec")
	}
	req := s.Clientset.CoreV1().RESTClient().Post().
		Resource("pods").
		Namespace(namespace).
		Name(pod).
		SubResource("exec").
		VersionedParams(&corev1.PodExecOptions{
			Container: container,
			Command:   command,
			Stdin:     false,
			Stdout:    true,
			Stderr:    true,
			TTY:       false,
		}, scheme.ParameterCodec)
	executor, err := remotecommand.NewSPDYExecutor(s.RESTConfig, http.MethodPost, req.URL())
	if err != nil {
		return err
	}
	return executor.StreamWithContext(ctx, remotecommand.StreamOptions{
		Stdout: stdout,
		Stderr: stderr,
	})
}

func extractExitCode(err error) int {
	if err == nil {
		return 0
	}
	var exitErr utilexec.ExitError
	if errors.As(err, &exitErr) {
		return exitErr.ExitStatus()
	}
	if m := exitCodeRe.FindStringSubmatch(err.Error()); len(m) == 2 {
		if n, convErr := strconv.Atoi(m[1]); convErr == nil {
			return n
		}
	}
	return 1
}

func (s *Service) ExecInPod(ctx context.Context, req ExecRequest) (*ExecResponse, error) {
	if req.Namespace == "" || req.Pod == "" {
		return nil, validationError("namespace and pod are required")
	}
	if err := ValidateReadonlyCommand(req.Command); err != nil {
		return nil, err
	}

	timeoutSec := req.TimeoutSeconds
	if timeoutSec == 0 {
		timeoutSec = 5
	}
	if timeoutSec < 1 || timeoutSec > 15 {
		return nil, validationError("timeout_seconds must be between 1 and 15")
	}
	maxBytes := req.MaxOutputBytes
	if maxBytes == 0 {
		maxBytes = 65536
	}
	if maxBytes < 1024 || maxBytes > 262144 {
		return nil, validationError("max_output_bytes must be between 1024 and 262144")
	}

	sem := s.globalExecSemaphore()
	select {
	case sem <- struct{}{}:
		defer func() { <-sem }()
	default:
		return nil, execBusy("global exec concurrency limit reached")
	}

	pod, err := s.Clientset.CoreV1().Pods(req.Namespace).Get(ctx, req.Pod, metav1.GetOptions{})
	if err != nil {
		return nil, err
	}
	if pod.Status.Phase != corev1.PodRunning {
		return nil, validationError("pod is not Running")
	}
	containerName := req.Container
	if containerName == "" {
		if len(pod.Spec.Containers) == 0 {
			return nil, validationError("pod has no containers")
		}
		containerName = pod.Spec.Containers[0].Name
	} else {
		found := false
		for _, c := range pod.Spec.Containers {
			if c.Name == containerName {
				found = true
				break
			}
		}
		if !found {
			return nil, validationError("container not found in pod: " + containerName)
		}
	}

	node := pod.Spec.NodeName
	if !s.acquireNodeExec(node) {
		return nil, execBusy("per-node exec concurrency limit reached")
	}
	defer s.releaseNodeExec(node)

	execCtx, cancel := context.WithTimeout(ctx, time.Duration(timeoutSec)*time.Second)
	defer cancel()

	stdoutW := &cappedWriter{limit: maxBytes}
	stderrW := &cappedWriter{limit: maxBytes}
	start := time.Now()
	execErr := s.runPodExecutor(execCtx, req.Namespace, req.Pod, containerName, req.Command, stdoutW, stderrW)
	durationMS := time.Since(start).Milliseconds()

	timedOut := errors.Is(execCtx.Err(), context.DeadlineExceeded) || errors.Is(execErr, context.DeadlineExceeded)
	exitCode := 0
	if timedOut {
		exitCode = -1
	} else if execErr != nil {
		exitCode = extractExitCode(execErr)
		if exitCode == 0 {
			exitCode = 1
		}
		shortErr := strings.TrimSpace(execErr.Error())
		if len(shortErr) > 512 {
			shortErr = shortErr[:512]
		}
		if shortErr != "" {
			prefix := ""
			if s := stderrW.String(); s != "" && !strings.HasSuffix(s, "\n") {
				prefix = "\n"
			}
			_, _ = stderrW.Write([]byte(prefix + "exec error: " + shortErr))
		}
	}

	return &ExecResponse{
		PodUID:        string(pod.UID),
		Container:     containerName,
		Command:       req.Command,
		Stdout:        stdoutW.String(),
		Stderr:        stderrW.String(),
		ExitCode:      exitCode,
		TimedOut:      timedOut,
		Truncated:     stdoutW.Truncated() || stderrW.Truncated(),
		DurationMS:    durationMS,
		ExecTimestamp: time.Now().UTC().Format(time.RFC3339),
	}, nil
}
