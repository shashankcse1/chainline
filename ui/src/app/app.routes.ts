import { Routes } from '@angular/router';
import { AuditPage } from './pages/audit.page';
import { FailuresPage } from './pages/failures.page';
import { ConnectionsPage } from './pages/connections.page';
import { OverviewPage } from './pages/overview.page';
import { RunDetailPage } from './pages/run-detail.page';
import { RunsPage } from './pages/runs.page';
import { ScriptsPage } from './pages/scripts.page';
import { WorkflowDetailPage } from './pages/workflow-detail.page';
import { WorkflowsPage } from './pages/workflows.page';

export const routes: Routes = [
  { path: '', component: OverviewPage },
  { path: 'connections', component: ConnectionsPage },
  { path: 'scripts', component: ScriptsPage },
  { path: 'workflows', component: WorkflowsPage },
  { path: 'workflows/:id', component: WorkflowDetailPage },
  { path: 'runs', component: RunsPage },
  { path: 'runs/:id', component: RunDetailPage },
  { path: 'failures', component: FailuresPage },
  { path: 'audit', component: AuditPage },
  { path: '**', redirectTo: '' },
];
