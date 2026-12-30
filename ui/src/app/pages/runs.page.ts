import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { ApiService } from '../api.service';

interface RunRow {
  id: string;
  workflowId: string;
  status: string;
  startedAt: string;
  error?: string | null;
  failedStepId?: string | null;
}

@Component({
  imports: [FormsModule, RouterLink],
  template: `
    <section class="panel">
      <h2>Runs</h2>
      <div class="row" style="margin-bottom: 12px">
        <input [(ngModel)]="workflowId" name="workflowId" placeholder="Filter by workflow id" />
        <select [(ngModel)]="status" name="status">
          <option value="">Any status</option>
          <option value="running">running</option>
          <option value="paused">paused</option>
          <option value="failed">failed</option>
          <option value="succeeded">succeeded</option>
          <option value="cancelled">cancelled</option>
        </select>
        <button class="secondary" type="button" (click)="reload()">Apply filters</button>
      </div>
      @if (loading()) {
        <p class="muted">Loading runs.</p>
      } @else if (rows().length === 0) {
        <p class="muted">No runs match these filters.</p>
      } @else {
        <table>
          <thead><tr><th>Run</th><th>Workflow</th><th>Status</th><th>Failed step</th><th>Error</th><th>Started</th></tr></thead>
          <tbody>
            @for (run of rows(); track run.id) {
              <tr>
                <td data-label="Run"><a [routerLink]="['/runs', run.id]">{{ run.id }}</a></td>
                <td data-label="Workflow">{{ run.workflowId }}</td>
                <td data-label="Status"><span class="status" [class]="run.status">{{ run.status }}</span></td>
                <td data-label="Failed step">{{ run.failedStepId || '—' }}</td>
                <td data-label="Error">{{ run.error || '—' }}</td>
                <td data-label="Started">{{ run.startedAt }}</td>
              </tr>
            }
          </tbody>
        </table>
      }
    </section>
  `,
})
export class RunsPage implements OnInit {
  private readonly api = inject(ApiService);
  readonly rows = signal<RunRow[]>([]);
  readonly loading = signal(true);
  workflowId = '';
  status = '';

  ngOnInit(): void {
    this.reload();
  }

  reload(): void {
    this.loading.set(true);
    const params = new URLSearchParams();
    if (this.workflowId.trim()) params.set('workflowId', this.workflowId.trim());
    if (this.status) params.set('status', this.status);
    const query = params.toString();
    this.api.get<RunRow[]>(`/api/runs${query ? `?${query}` : ''}`).subscribe({
      next: (rows) => {
        this.rows.set(rows);
        this.loading.set(false);
      },
      error: () => this.loading.set(false),
    });
  }
}
