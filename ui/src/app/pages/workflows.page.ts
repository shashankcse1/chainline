import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { ApiService } from '../api.service';

interface WorkflowRow {
  id: string;
  name: string;
  description: string;
  enabled: boolean;
}

@Component({
  imports: [FormsModule, RouterLink],
  template: `
    <section class="panel">
      <h2>Workflows</h2>
      @if (loading()) {
        <p class="muted">Loading workflows.</p>
      } @else if (rows().length === 0) {
        <p class="muted">No workflows are saved yet.</p>
      } @else {
        <table>
          <thead><tr><th>Id</th><th>Name</th><th>Enabled</th><th></th></tr></thead>
          <tbody>
            @for (row of rows(); track row.id) {
              <tr>
                <td data-label="Id"><a [routerLink]="['/workflows', row.id]">{{ row.id }}</a></td>
                <td data-label="Name">{{ row.name }}</td>
                <td data-label="Enabled">{{ row.enabled ? 'yes' : 'no' }}</td>
                <td data-label="Open"><a [routerLink]="['/workflows', row.id]">Open</a></td>
              </tr>
            }
          </tbody>
        </table>
      }
    </section>

    <section class="panel stack">
      <h2>Create workflow</h2>
      <label>Id <input [(ngModel)]="id" name="id" /></label>
      <label>Name <input [(ngModel)]="name" name="name" /></label>
      <label>Definition JSON <textarea [(ngModel)]="definition" name="definition"></textarea></label>
      <div class="row">
        <button class="secondary" type="button" (click)="validate()">Validate</button>
        <button type="button" (click)="save()">Create workflow</button>
      </div>
      @if (report()) {
        <pre>{{ report() }}</pre>
      }
    </section>
  `,
})
export class WorkflowsPage implements OnInit {
  private readonly api = inject(ApiService);
  readonly rows = signal<WorkflowRow[]>([]);
  readonly loading = signal(true);
  readonly report = signal('');
  id = '';
  name = '';
  definition = '{\n  "steps": [\n    {\n      "id": "fetchOrder",\n      "type": "rest",\n      "connectionId": "local-mock",\n      "method": "GET",\n      "path": "/mock/orders/{{input.orderId}}"\n    }\n  ]\n}';

  ngOnInit(): void {
    this.api.get<WorkflowRow[]>('/api/workflows').subscribe({
      next: (rows) => {
        this.rows.set(rows);
        this.loading.set(false);
      },
      error: () => this.loading.set(false),
    });
  }

  validate(): void {
    this.api.post('/api/workflows/validate', { definition: JSON.parse(this.definition) }).subscribe({
      next: (result) => this.report.set(JSON.stringify(result, null, 2)),
    });
  }

  save(): void {
    this.api.post('/api/workflows', {
      id: this.id,
      name: this.name || this.id,
      definition: JSON.parse(this.definition),
    }).subscribe({
      next: () => window.location.assign(`/workflows/${this.id}`),
    });
  }
}
