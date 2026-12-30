import { Component, OnInit, inject, signal } from '@angular/core';
import { ApiService } from '../api.service';

interface AuditRow {
  id: string;
  at: string;
  actor: string;
  action: string;
  entityType: string;
  entityId: string;
  runId?: string | null;
}

@Component({
  template: `
    <section class="panel">
      <h2>Audit</h2>
      @if (loading()) {
        <p class="muted">Loading audit events.</p>
      } @else if (rows().length === 0) {
        <p class="muted">No audit events yet.</p>
      } @else {
        <table>
          <thead><tr><th>Time</th><th>Actor</th><th>Action</th><th>Entity</th><th>Run</th></tr></thead>
          <tbody>
            @for (row of rows(); track row.id) {
              <tr>
                <td data-label="Time">{{ row.at }}</td>
                <td data-label="Actor">{{ row.actor }}</td>
                <td data-label="Action">{{ row.action }}</td>
                <td data-label="Entity">{{ row.entityType }} {{ row.entityId }}</td>
                <td data-label="Run">{{ row.runId || '—' }}</td>
              </tr>
            }
          </tbody>
        </table>
      }
    </section>
  `,
})
export class AuditPage implements OnInit {
  private readonly api = inject(ApiService);
  readonly rows = signal<AuditRow[]>([]);
  readonly loading = signal(true);

  ngOnInit(): void {
    this.api.get<AuditRow[]>('/api/audit').subscribe({
      next: (rows) => {
        this.rows.set(rows);
        this.loading.set(false);
      },
      error: () => this.loading.set(false),
    });
  }
}
