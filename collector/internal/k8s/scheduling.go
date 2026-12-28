package k8s

import (
	corev1 "k8s.io/api/core/v1"
)

func requirementsFromCore(items []corev1.NodeSelectorRequirement) []NodeSelectorRequirement {
	out := make([]NodeSelectorRequirement, 0, len(items))
	for _, r := range items {
		values := make([]string, len(r.Values))
		copy(values, r.Values)
		out = append(out, NodeSelectorRequirement{Key: r.Key, Operator: string(r.Operator), Values: values})
	}
	return out
}

func termFromCore(term corev1.NodeSelectorTerm) NodeSelectorTerm {
	return NodeSelectorTerm{
		MatchExpressions: requirementsFromCore(term.MatchExpressions),
		MatchFields:      requirementsFromCore(term.MatchFields),
	}
}

func tolerationsFromCore(items []corev1.Toleration) []Toleration {
	out := make([]Toleration, 0, len(items))
	for _, t := range items {
		op := string(t.Operator)
		if op == "" {
			op = "Equal"
		}
		out = append(out, Toleration{
			Key:               t.Key,
			Operator:          op,
			Value:             t.Value,
			Effect:            string(t.Effect),
			TolerationSeconds: t.TolerationSeconds,
		})
	}
	return out
}

func schedulingFromPodSpec(spec *corev1.PodSpec) Scheduling {
	out := Scheduling{
		NodeSelector: map[string]string{},
		NodeAffinity: nil,
		Tolerations:  []Toleration{},
	}
	if spec == nil {
		return out
	}
	out.NodeSelector = stringMap(spec.NodeSelector)
	out.Tolerations = tolerationsFromCore(spec.Tolerations)

	if spec.Affinity != nil && spec.Affinity.NodeAffinity != nil {
		node := spec.Affinity.NodeAffinity
		na := &NodeAffinity{
			Required:  nil,
			Preferred: make([]PreferredNodeSelectorTerm, 0, len(node.PreferredDuringSchedulingIgnoredDuringExecution)),
		}
		if node.RequiredDuringSchedulingIgnoredDuringExecution != nil {
			terms := node.RequiredDuringSchedulingIgnoredDuringExecution.NodeSelectorTerms
			na.Required = make([]NodeSelectorTerm, 0, len(terms))
			for _, t := range terms {
				na.Required = append(na.Required, termFromCore(t))
			}
		}
		for _, p := range node.PreferredDuringSchedulingIgnoredDuringExecution {
			na.Preferred = append(na.Preferred, PreferredNodeSelectorTerm{
				Weight:     p.Weight,
				Preference: termFromCore(p.Preference),
			})
		}
		out.NodeAffinity = na
	}
	return out
}

func requirementsToCore(items []NodeSelectorRequirement) []corev1.NodeSelectorRequirement {
	if len(items) == 0 {
		return nil
	}
	out := make([]corev1.NodeSelectorRequirement, 0, len(items))
	for _, r := range items {
		var values []string
		if len(r.Values) > 0 {
			values = append([]string(nil), r.Values...)
		}
		out = append(out, corev1.NodeSelectorRequirement{
			Key:      r.Key,
			Operator: corev1.NodeSelectorOperator(r.Operator),
			Values:   values,
		})
	}
	return out
}

func termToCore(term NodeSelectorTerm) corev1.NodeSelectorTerm {
	return corev1.NodeSelectorTerm{
		MatchExpressions: requirementsToCore(term.MatchExpressions),
		MatchFields:      requirementsToCore(term.MatchFields),
	}
}

func schedulingToPodSpec(s *Scheduling) (map[string]string, *corev1.Affinity, []corev1.Toleration) {
	if s == nil {
		return nil, nil, nil
	}
	var nodeSelector map[string]string
	if len(s.NodeSelector) > 0 {
		nodeSelector = stringMap(s.NodeSelector)
	}

	var affinity *corev1.Affinity
	if s.NodeAffinity != nil {
		na := &corev1.NodeAffinity{}
		if s.NodeAffinity.Required != nil {
			terms := make([]corev1.NodeSelectorTerm, 0, len(s.NodeAffinity.Required))
			for _, t := range s.NodeAffinity.Required {
				terms = append(terms, termToCore(t))
			}
			na.RequiredDuringSchedulingIgnoredDuringExecution = &corev1.NodeSelector{NodeSelectorTerms: terms}
		}
		if len(s.NodeAffinity.Preferred) > 0 {
			preferred := make([]corev1.PreferredSchedulingTerm, 0, len(s.NodeAffinity.Preferred))
			for _, p := range s.NodeAffinity.Preferred {
				preferred = append(preferred, corev1.PreferredSchedulingTerm{
					Weight:     p.Weight,
					Preference: termToCore(p.Preference),
				})
			}
			na.PreferredDuringSchedulingIgnoredDuringExecution = preferred
		}
		affinity = &corev1.Affinity{NodeAffinity: na}
	}

	var tolerations []corev1.Toleration
	if len(s.Tolerations) > 0 {
		tolerations = make([]corev1.Toleration, 0, len(s.Tolerations))
		for _, t := range s.Tolerations {
			op := t.Operator
			if op == "" {
				op = "Equal"
			}
			tolerations = append(tolerations, corev1.Toleration{
				Key:               t.Key,
				Operator:          corev1.TolerationOperator(op),
				Value:             t.Value,
				Effect:            corev1.TaintEffect(t.Effect),
				TolerationSeconds: t.TolerationSeconds,
			})
		}
	}
	return nodeSelector, affinity, tolerations
}
