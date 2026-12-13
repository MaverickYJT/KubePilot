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
      ],
    },
  ],
})
