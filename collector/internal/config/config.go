package config

import (
	"bufio"
	"os"
	"strings"
)

type Config struct {
	Host       string
	Port       string
	Kubeconfig string
	K8SContext string
}

func Load() Config {
	dotenv := loadDotenv()
	return Config{
		Host:       lookup("COLLECTOR_HOST", "0.0.0.0", dotenv),
		Port:       lookup("COLLECTOR_PORT", "8001", dotenv),
		Kubeconfig: lookup("KUBECONFIG", "", dotenv),
		K8SContext: lookup("K8S_CONTEXT", "", dotenv),
	}
}

func lookup(key, fallback string, dotenv map[string]string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	if v := dotenv[key]; v != "" {
		return v
	}
	return fallback
}

func loadDotenv() map[string]string {
	values := map[string]string{}
	for _, path := range []string{"../.env", ".env"} {
		f, err := os.Open(path)
		if err != nil {
			continue
		}
		scanner := bufio.NewScanner(f)
		for scanner.Scan() {
			line := strings.TrimSpace(scanner.Text())
			if line == "" || strings.HasPrefix(line, "#") {
				continue
			}
			line = strings.TrimPrefix(line, "export ")
			key, value, ok := strings.Cut(line, "=")
			if !ok {
				continue
			}
			key = strings.TrimSpace(key)
			value = strings.TrimSpace(value)
			if len(value) >= 2 && ((value[0] == '"' && value[len(value)-1] == '"') || (value[0] == '\'' && value[len(value)-1] == '\'')) {
				value = value[1 : len(value)-1]
			}
			values[key] = value
		}
		_ = f.Close()
	}
	return values
}
