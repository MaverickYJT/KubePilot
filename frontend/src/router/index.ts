import { createRouter, createWebHistory } from 'vue-router'
import AppLayout from '../layouts/AppLayout.vue'
import OverviewView from '../views/OverviewView.vue'
import NodesView from '../views/NodesView.vue'
import PodsView from '../views/PodsView.vue'
import DeploymentsView from '../views/DeploymentsView.vue'
import AuditsView from '../views/AuditsView.vue'

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/',
      component: AppLayout,
      children: [
        { path: '', name: 'overview', component: OverviewView, meta: { title: '总览' } },
        { path: 'nodes', name: 'nodes', component: NodesView, meta: { title: '节点' } },
        { path: 'pods', name: 'pods', component: PodsView, meta: { title: '工作负载' } },
        { path: 'deployments', name: 'deployments', component: DeploymentsView, meta: { title: '部署管理' } },
        { path: 'deployments/:namespace/:name/tracking', name: 'deployment-tracking', component: () => import('../views/WorkloadTrackingView.vue'), meta: { title: '跟踪诊断' } },
        { path: 'audits', name: 'audits', component: AuditsView, meta: { title: '操作审计' } },
        { path: 'monitoring', name: 'monitoring', component: () => import('../views/monitoring/Overview.vue'), meta: { title: '监控概览' } },
        { path: 'monitoring/nodes', name: 'monitoring-nodes', component: () => import('../views/monitoring/Nodes.vue'), meta: { title: '节点监控' } },
        { path: 'monitoring/nodes/:nodeName', name: 'monitoring-node-detail', component: () => import('../views/monitoring/NodeDetail.vue'), meta: { title: '节点监控详情' } },
        { path: 'monitoring/pods', name: 'monitoring-pods', component: () => import('../views/monitoring/Pods.vue'), meta: { title: 'Pod 监控' } },
        { path: 'monitoring/pods/:namespace/:podName', name: 'monitoring-pod-detail', component: () => import('../views/monitoring/PodDetail.vue'), meta: { title: 'Pod 监控详情' } },
        { path: 'monitoring/deployments', name: 'monitoring-deployments', component: () => import('../views/monitoring/Deployments.vue'), meta: { title: 'Deployment 监控' } },
        { path: 'monitoring/deployments/:namespace/:deploymentName', name: 'monitoring-deployment-detail', component: () => import('../views/monitoring/DeploymentDetail.vue'), meta: { title: 'Deployment 监控详情' } },
        { path: 'monitoring/components', name: 'monitoring-components', component: () => import('../views/monitoring/ComponentMonitoringView.vue'), meta: { title: '控制面监控' } },
        { path: 'service-discovery', name: 'service-discovery', component: () => import('../views/ServiceDiscoveryView.vue'), meta: { title: '服务发现' } },
        { path: 'events', name: 'events', component: () => import('../views/EventCenterView.vue'), meta: { title: '事件中心' } },
        { path: 'alerts', name: 'alerts', component: () => import('../views/EventCenterView.vue'), meta: { title: '告警管理' } },
      ],
    },
  ],
})
