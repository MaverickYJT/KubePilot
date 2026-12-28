package k8s

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"sync"

	"k8s.io/client-go/discovery"
	"k8s.io/client-go/kubernetes"
	"k8s.io/client-go/rest"
	"k8s.io/client-go/tools/clientcmd"

	"kubepilot/collector/internal/config"
)

type Service struct {
	Clientset      kubernetes.Interface
	Discovery      discovery.DiscoveryInterface
	CurrentContext string
}

func NewService(clientset kubernetes.Interface, disc discovery.DiscoveryInterface, currentContext string) *Service {
	return &Service{Clientset: clientset, Discovery: disc, CurrentContext: currentContext}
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
	p.cached = svc
	p.lastSignature = sig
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
	return NewService(clientset, disc, contextName), nil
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
