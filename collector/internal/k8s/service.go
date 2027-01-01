package k8s

import (
	"context"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sync"

	"k8s.io/client-go/discovery"
	"k8s.io/client-go/dynamic"
	"k8s.io/client-go/kubernetes"
	"k8s.io/client-go/rest"
	"k8s.io/client-go/tools/clientcmd"

	"kubepilot/collector/internal/config"
)

type PodExecFunc func(ctx context.Context, namespace, pod, container string, command []string, stdout, stderr io.Writer) error

type TCPProbeFunc func(ctx context.Context, address string) bool

type Service struct {
	Clientset      kubernetes.Interface
	Discovery      discovery.DiscoveryInterface
	CurrentContext string

	RESTConfig        *rest.Config
	DynamicClient     dynamic.Interface
	PodExecutor       PodExecFunc
	TCPProbe          TCPProbeFunc
	ExecGlobalLimit   int
	ExecNodeLimit     int
	EventRingCapacity int

	ctx    context.Context
	cancel context.CancelFunc

	execSemOnce   sync.Once
	execGlobalSem chan struct{}

	execNodeMu    sync.Mutex
	execNodeCount map[string]int

	eventMu    sync.Mutex
	eventCache *eventCache
}

func NewService(clientset kubernetes.Interface, disc discovery.DiscoveryInterface, currentContext string) *Service {
	ctx, cancel := context.WithCancel(context.Background())
	return &Service{
		Clientset:      clientset,
		Discovery:      disc,
		CurrentContext: currentContext,
		ctx:            ctx,
		cancel:         cancel,
		execNodeCount:  make(map[string]int),
	}
}

func (s *Service) context() context.Context {
	if s.ctx != nil {
		return s.ctx
	}
	return context.Background()
}

func (s *Service) Close() {
	if s == nil {
		return
	}
	if s.cancel != nil {
		s.cancel()
	}
	s.eventMu.Lock()
	c := s.eventCache
	s.eventMu.Unlock()
	if c != nil {
		c.setWatchConnected(false)
	}
}

type Provider struct {
	mu            sync.Mutex
	kubeconfig    string
	context       string
	lastSignature string
	cached        *Service
}

func NewProvider(cfg config.Config) *Provider {
	return &Provider{kubeconfig: cfg.Kubeconfig, context: cfg.K8SContext}
}

func (p *Provider) Get(_ context.Context) (*Service, error) {
	p.mu.Lock()
	defer p.mu.Unlock()

	sig := p.computeSignature()
	if p.cached != nil && p.lastSignature != "" && sig == p.lastSignature {
		return p.cached, nil
	}
	svc, err := p.build()
	if err != nil {
		return nil, err
	}
	old := p.cached
	p.cached = svc
	p.lastSignature = sig
	if old != nil {
		old.Close()
	}
	return svc, nil
}

func (p *Provider) computeSignature() string {
	path := p.kubeconfig
	if path == "" {
		path = defaultKubeconfigPath()
	}
	if st, err := os.Stat(path); err == nil {
		return fmt.Sprintf("%s|%s|%d|%d", path, p.context, st.ModTime().UnixNano(), st.Size())
	}
	return fmt.Sprintf("%s|%s|missing", path, p.context)
}

func (p *Provider) build() (*Service, error) {
	var (
		restCfg     *rest.Config
		contextName string
		err         error
	)

	if p.kubeconfig != "" || p.context != "" {
		restCfg, contextName, err = loadKubeconfig(p.kubeconfig, p.context)
		if err != nil {
			return nil, fmt.Errorf("kubeconfig load failed: %w", err)
		}
	} else {
		restCfg, err = rest.InClusterConfig()
		if err != nil {
			restCfg, contextName, err = loadKubeconfig("", "")
			if err != nil {
				return nil, fmt.Errorf("in-cluster and kubeconfig load failed: %w", err)
			}
		} else {
			_, rawCtx := kubeconfigCurrentContext("")
			contextName = rawCtx
		}
	}

	clientset, err := kubernetes.NewForConfig(restCfg)
	if err != nil {
		return nil, fmt.Errorf("clientset init failed: %w", err)
	}
	disc, err := discovery.NewDiscoveryClientForConfig(restCfg)
	if err != nil {
		return nil, fmt.Errorf("discovery init failed: %w", err)
	}
	dynClient, err := dynamic.NewForConfig(restCfg)
	if err != nil {
		return nil, fmt.Errorf("dynamic client init failed: %w", err)
	}
	svc := NewService(clientset, disc, contextName)
	svc.RESTConfig = rest.CopyConfig(restCfg)
	svc.DynamicClient = dynClient
	return svc, nil
}

func loadKubeconfig(path, contextName string) (*rest.Config, string, error) {
	rules := clientcmd.NewDefaultClientConfigLoadingRules()
	if path != "" {
		rules.ExplicitPath = path
	}
	overrides := &clientcmd.ConfigOverrides{}
	if contextName != "" {
		overrides.CurrentContext = contextName
	}
	loader := clientcmd.NewNonInteractiveDeferredLoadingClientConfig(rules, overrides)
	restCfg, err := loader.ClientConfig()
	if err != nil {
		return nil, "", err
	}
	rawCfg, err := loader.RawConfig()
	if err != nil {
		return nil, "", err
	}
	if contextName != "" {
		return restCfg, contextName, nil
	}
	return restCfg, rawCfg.CurrentContext, nil
}

func kubeconfigCurrentContext(path string) (bool, string) {
	rules := clientcmd.NewDefaultClientConfigLoadingRules()
	if path != "" {
		rules.ExplicitPath = path
	}
	rawCfg, err := rules.Load()
	if err != nil || rawCfg.CurrentContext == "" {
		return false, ""
	}
	return true, rawCfg.CurrentContext
}

func defaultKubeconfigPath() string {
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		return filepath.Join(".kube", "config")
	}
	return filepath.Join(home, ".kube", "config")
}
