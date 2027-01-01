package k8s

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"kubepilot/collector/internal/config"
)

func TestProviderInjectsDynamicAndClosesReplacedService(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "kubeconfig")
	kc1 := `apiVersion: v1
kind: Config
current-context: ctx-one
clusters:
- name: c1
  cluster:
    server: https://127.0.0.1:6443
contexts:
- name: ctx-one
  context:
    cluster: c1
    user: u1
- name: ctx-two-longer
  context:
    cluster: c1
    user: u1
users:
- name: u1
  user:
    token: tok
`
	if err := os.WriteFile(path, []byte(kc1), 0o600); err != nil {
		t.Fatal(err)
	}
	p := NewProvider(config.Config{Kubeconfig: path})
	s1, err := p.Get(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if s1.RESTConfig == nil || s1.DynamicClient == nil {
		t.Fatal("Provider.build must inject RESTConfig and DynamicClient")
	}
	if s1.CurrentContext != "ctx-one" || s1.ctx == nil {
		t.Fatalf("unexpected service fields: %+v", s1)
	}

	// change current-context -> signature changes -> rebuilds and closes s1
	kc2 := strings.Replace(kc1, "current-context: ctx-one", "current-context: ctx-two-longer", 1)
	if err := os.WriteFile(path, []byte(kc2), 0o600); err != nil {
		t.Fatal(err)
	}
	s2, err := p.Get(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if s2 == s1 {
		t.Fatal("expected a new Service instance after kubeconfig signature change")
	}
	if s1.ctx.Err() != context.Canceled {
		t.Fatal("Provider must call Close() on replaced cached Service")
	}
	if s2.CurrentContext != "ctx-two-longer" || s2.ctx.Err() != nil {
		t.Fatalf("new service should be live with new context: %+v", s2)
	}
}
