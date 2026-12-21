import { createRouter, createWebHistory } from 'vue-router'

const routes = [
  {
    path: '/login',
    name: 'Login',
    component: () => import('../views/LoginView.vue')
  },
  {
    path: '/',
    component: () => import('../views/LayoutView.vue'),
    redirect: '/dashboard',
    children: [
      { path: 'dashboard', name: 'Dashboard', component: () => import('../views/DashboardView.vue') },
      { path: 'predict', name: 'Predict', component: () => import('../views/PredictView.vue') },
      { path: 'alerts', name: 'Alerts', component: () => import('../views/AlertsView.vue') },
      { path: 'stations', name: 'Stations', component: () => import('../views/StationsView.vue') },
      {
        path: 'audit-logs',
        name: 'AuditLogs',
        component: () => import('../views/AuditLogsView.vue'),
        meta: { requiresAdmin: true }
      },
      {
        path: 'users',
        name: 'Users',
        component: () => import('../views/UsersView.vue'),
        meta: { requiresAdmin: true }
      }
    ]
  }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

router.beforeEach((to) => {
  const token = localStorage.getItem('utfp_token')
  if (to.path !== '/login' && !token) {
    return '/login'
  }
  if (to.meta?.requiresAdmin) {
    let role = ''
    try {
      const user = JSON.parse(localStorage.getItem('utfp_user') || 'null')
      role = user?.role || ''
    } catch {
      role = ''
    }
    if (role !== 'ADMIN') {
      return '/dashboard'
    }
  }
})

export default router
