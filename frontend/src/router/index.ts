import { createRouter, createWebHistory } from 'vue-router'
import AppLayout from '../layouts/AppLayout.vue'
import OverviewView from '../views/OverviewView.vue'
import NodesView from '../views/NodesView.vue'
import PodsView from '../views/PodsView.vue'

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
      ],
    },
  ],
})
