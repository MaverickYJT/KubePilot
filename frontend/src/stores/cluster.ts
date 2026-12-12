import { defineStore } from 'pinia'
import { reactive, ref } from 'vue'
import { errorMessage } from '../api/http'
import { fetchCluster, fetchNodes, fetchPods, fetchReadiness } from '../api/kubernetes'
import type { Cluster, NodeRecord, PodRecord, Readiness } from '../types/api'

export const useClusterStore = defineStore('cluster', () => {
  const readiness = ref<Readiness | null>(null)
  const cluster = ref<Cluster | null>(null)
  const nodes = ref<NodeRecord[]>([])
  const pods = ref<PodRecord[]>([])
  const loading = reactive({ overview: false, nodes: false, pods: false })
  const errors = reactive<Record<string, string>>({})

  async function loadOverview() {
    loading.overview = true
    const results = await Promise.allSettled([fetchReadiness(), fetchCluster(), fetchNodes(), fetchPods({ limit: 500 })])
    const keys = ['readiness', 'cluster', 'nodes', 'pods'] as const
    results.forEach((result, index) => {
      const key = keys[index]
      if (result.status === 'fulfilled') {
        errors[key] = ''
        if (key === 'readiness') readiness.value = result.value as Readiness
        if (key === 'cluster') cluster.value = result.value as Cluster
        if (key === 'nodes') nodes.value = result.value as NodeRecord[]
        if (key === 'pods') pods.value = (result.value as { items: PodRecord[] }).items
      } else {
        errors[key] = errorMessage(result.reason)
        if (key === 'readiness') readiness.value = null
        if (key === 'cluster') cluster.value = null
        if (key === 'nodes') nodes.value = []
        if (key === 'pods') pods.value = []
      }
    })
    loading.overview = false
  }

  async function loadNodes() {
    loading.nodes = true
    try {
      nodes.value = await fetchNodes()
      errors.nodes = ''
    } catch (error) {
      errors.nodes = errorMessage(error)
      nodes.value = []
    } finally {
      loading.nodes = false
    }
  }

  async function loadPods(filters: { namespace?: string; phase?: string } = {}) {
    loading.pods = true
    try {
      pods.value = (await fetchPods({ ...filters, limit: 500 })).items
      errors.pods = ''
    } catch (error) {
      errors.pods = errorMessage(error)
      pods.value = []
    } finally {
      loading.pods = false
    }
  }

  return { readiness, cluster, nodes, pods, loading, errors, loadOverview, loadNodes, loadPods }
})
