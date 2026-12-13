from typing import Any

from kubernetes import client

from app.schemas.deployment import (
    NodeAffinity,
    NodeSelectorRequirement,
    Scheduling,
    Toleration,
)


def node_selector_requirement(value: NodeSelectorRequirement) -> client.V1NodeSelectorRequirement:
    return client.V1NodeSelectorRequirement(
        key=value.key,
        operator=value.operator,
        values=value.values or None,
    )


def node_selector_term(value) -> client.V1NodeSelectorTerm:
    return client.V1NodeSelectorTerm(
        match_expressions=[node_selector_requirement(item) for item in value.match_expressions] or None,
        match_fields=[node_selector_requirement(item) for item in value.match_fields] or None,
    )


def node_selector(value) -> client.V1NodeSelector:
    return client.V1NodeSelector(node_selector_terms=[node_selector_term(term) for term in value])


def preferred_scheduling_term(value) -> client.V1PreferredSchedulingTerm:
    return client.V1PreferredSchedulingTerm(weight=value.weight, preference=node_selector_term(value.preference))


def node_affinity(value: NodeAffinity | None) -> client.V1NodeAffinity | None:
    if value is None:
        return None
    required = value.required
    return client.V1NodeAffinity(
        required_during_scheduling_ignored_during_execution=(
            node_selector(required)
            if required is not None
            else None
        ),
        preferred_during_scheduling_ignored_during_execution=[
            preferred_scheduling_term(item)
            for item in value.preferred
        ] or None,
    )


def toleration(value: Toleration) -> client.V1Toleration:
    return client.V1Toleration(
        key=value.key or None,
        operator=value.operator,
        value=value.value or None,
        effect=value.effect or None,
        toleration_seconds=value.toleration_seconds,
    )


def scheduling_to_pod_spec(value: Scheduling) -> dict[str, Any]:
    affinity_value = value.node_affinity
    affinity = None
    if affinity_value is not None:
        converted = node_affinity(affinity_value)
        affinity = client.V1Affinity(node_affinity=converted)
    return {
        "node_selector": value.node_selector or None,
        "affinity": affinity,
        "tolerations": [toleration(item) for item in value.tolerations] or None,
    }


def scheduling_from_pod_spec(pod_spec: Any) -> Scheduling:
    selector = getattr(pod_spec, "node_selector", None) or {}
    tolerations = getattr(pod_spec, "tolerations", None) or []
    affinity = getattr(pod_spec, "affinity", None)
    node = getattr(affinity, "node_affinity", None) if affinity else None
    required_selector = getattr(node, "required_during_scheduling_ignored_during_execution", None) if node else None
    required = None
    if required_selector is not None:
        required = [
            {
                "match_expressions": [
                    {"key": item.key, "operator": item.operator, "values": item.values or []}
                    for item in (getattr(term, "match_expressions", None) or [])
                ],
                "match_fields": [
                    {"key": item.key, "operator": item.operator, "values": item.values or []}
                    for item in (getattr(term, "match_fields", None) or [])
                ],
            }
            for term in (getattr(required_selector, "node_selector_terms", None) or [])
        ]
    preferred = [
        {
            "weight": item.weight,
            "preference": {
                "match_expressions": [
                    {"key": expr.key, "operator": expr.operator, "values": expr.values or []}
                    for expr in (getattr(item.preference, "match_expressions", None) or [])
                ],
                "match_fields": [
                    {"key": expr.key, "operator": expr.operator, "values": expr.values or []}
                    for expr in (getattr(item.preference, "match_fields", None) or [])
                ],
            },
        }
        for item in (getattr(node, "preferred_during_scheduling_ignored_during_execution", None) or [])
    ] if node else []
    return Scheduling.model_validate({
        "node_selector": selector,
        "node_affinity": {"required": required, "preferred": preferred} if node else None,
        "tolerations": [
            {
                "key": item.key or "",
                "operator": item.operator or "Equal",
                "value": item.value or "",
                "effect": item.effect or "",
                "toleration_seconds": item.toleration_seconds,
            }
            for item in tolerations
        ],
    })


def _requirement_patch(item: NodeSelectorRequirement) -> dict[str, Any]:
    return {"key": item.key, "operator": item.operator, "values": item.values or None}


def _term_patch(term) -> dict[str, Any]:
    return {
        "matchExpressions": [_requirement_patch(item) for item in term.match_expressions] or None,
        "matchFields": [_requirement_patch(item) for item in term.match_fields] or None,
    }


def scheduling_patch(value: Scheduling, current_pod_spec: Any = None) -> dict[str, Any]:
    """Return a JSON merge fragment for explicitly supplied scheduling fields."""
    fields = value.model_fields_set
    patch: dict[str, Any] = {}
    if "node_selector" in fields:
        patch["nodeSelector"] = value.node_selector or None
    if "tolerations" in fields:
        patch["tolerations"] = [{"$patch": "replace"}]
        patch["tolerations"].extend(
            {
                "key": item.key,
                "operator": item.operator,
                "value": item.value,
                "effect": item.effect,
                **({"tolerationSeconds": item.toleration_seconds} if item.toleration_seconds is not None else {}),
            }
            for item in value.tolerations
        )
    if "node_affinity" in fields:
        affinity = value.node_affinity
        if affinity is None or not affinity.model_fields_set:
            patch["affinity"] = {"nodeAffinity": None}
        else:
            node_affinity_patch: dict[str, Any] = {}
            if "required" in affinity.model_fields_set:
                required = affinity.required
                node_affinity_patch["requiredDuringSchedulingIgnoredDuringExecution"] = (
                    None if not required else {"nodeSelectorTerms": [_term_patch(term) for term in required]}
                )
            if "preferred" in affinity.model_fields_set:
                node_affinity_patch["preferredDuringSchedulingIgnoredDuringExecution"] = [
                    {"weight": item.weight, "preference": _term_patch(item.preference)}
                    for item in affinity.preferred
                ]
            patch["affinity"] = {"nodeAffinity": node_affinity_patch}
    return patch
