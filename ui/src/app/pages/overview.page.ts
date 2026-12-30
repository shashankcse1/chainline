import { Component, OnInit, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { ApiService } from '../api.service';

interface RunRow {
  id: string;
  workflowId: string;
  status: string;
  startedAt: string;
}

@Component({
  imports: [RouterLink],
  template: `
    <section class="panel">
      <h2>Service</h2>
      @if (loading()) {
        <p class="muted">Loading the catalog and recent runs.</p>
      } @else if (loadError()) {
        <p>{{ loadError() }}</p>
      } @else {
        <div class="grid">
          <div class="stat"><span class="muted">Health</span><strong>{{ health() }}</strong></div>
          <div class="stat"><span class="muted">Connections</span><strong>{{ connections() }}</strong></div>
          <div class="stat"><span class="muted">Workflows</span><strong>{{ workflows() }}</strong></div>
          <div class="stat"><span class="muted">Recent runs</span><strong>{{ runs().length }}</strong></div>
          <div class="stat"><span class="muted">Failures today</span><strong>{{ failuresToday() }}</strong></div>
        </div>
      }
    </section>

    <section class="panel">
      <div class="row" style="justify-content: space-between">
        <h2>Latest runs</h2>
        <span class="row">
          <a routerLink="/failures">Open failures</a>
          <a routerLink="/runs">Open runs</a>
        </span>
      </div>
      @if (loadError()) {
        <p class="muted">Recent runs stay hidden until the management API accepts the key.</p>
      } @else if (!loading() && runs().length === 0) {
        <p class="muted">No runs yet. Start a workflow to see checkpoints here.</p>
      } @else {
        <table>
          <thead><tr><th>Run</th><th>Workflow</th><th>Status</th><th>Started</th></tr></thead>
          <tbody>
            @for (run of runs(); track run.id) {
              <tr>
                <td data-label="Run"><a [routerLink]="['/runs', run.id]">{{ run.id }}</a></td>
                <td data-label="Workflow">{{ run.workflowId }}</td>
                <td data-label="Status"><span class="status" [class]="run.status">{{ run.status }}</span></td>
                <td data-label="Started">{{ run.startedAt }}</td>
              </tr>
            }
          </tbody>
        </table>
      }
    </section>
  `,
})
export class OverviewPage implements OnInit {
  private readonly api = inject(ApiService);
  readonly loading = signal(true);
  readonly loadError = signal('');
  readonly health = signal('unknown');
  readonly connections = signal(0);
  readonly workflows = signal(0);
  readonly runs = signal<RunRow[]>([]);
  readonly failuresToday = signal(0);

  ngOnInit(): void {
    this.api.get<{ status: string }>('/health').subscribe({
      next: (body) => this.health.set(body.status),
      error: () => this.health.set('unreachable'),
    });
    this.api.get<unknown[]>('/api/connections').subscribe({
      next: (rows) => this.connections.set(rows.length),
      error: (err: Error) => this.fail(err),
    });
    this.api.get<unknown[]>('/api/workflows').subscribe({
      next: (rows) => this.workflows.set(rows.length),
      error: (err: Error) => this.fail(err),
    });
    const zone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
    this.api.get<{ daily: Array<{ date: string; failures: number }> }>(
      `/api/dashboard/daily-failures?days=1&zone=${encodeURIComponent(zone)}`,
    ).subscribe({
      next: (body) => this.failuresToday.set(body.daily?.[0]?.failures ?? 0),
      error: () => this.failuresToday.set(0),
    });
    this.api.get<RunRow[]>('/api/runs').subscribe({
      next: (rows) => {
        this.runs.set(rows.slice(0, 8));
        this.loading.set(false);
      },
      error: (err: Error) => this.fail(err),
    });
  }

  private fail(err: Error): void {
    this.loadError.set(err.message);
    this.loading.set(false);
  }
}
