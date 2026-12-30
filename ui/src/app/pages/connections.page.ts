import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ApiService } from '../api.service';

interface ConnectionRow {
  id: string;
  name: string;
  kind: string;
  config: unknown;
}

@Component({
  imports: [FormsModule],
  template: `
    <section class="panel">
      <h2>Connections</h2>
      @if (loading()) {
        <p class="muted">Loading connections.</p>
      } @else if (rows().length === 0) {
        <p class="muted">No connections are saved yet.</p>
      } @else {
        <table>
          <thead><tr><th>Id</th><th>Name</th><th>Kind</th><th></th></tr></thead>
          <tbody>
            @for (row of rows(); track row.id) {
              <tr>
                <td data-label="Id">{{ row.id }}</td>
                <td data-label="Name">{{ row.name }}</td>
                <td data-label="Kind">{{ row.kind }}</td>
                <td class="row" data-label="Actions">
                  <button class="secondary" type="button" (click)="edit(row)">Edit</button>
                  <button class="secondary" type="button" (click)="test(row.id)">Test</button>
                  <button class="secondary" type="button" (click)="dryRun(row.id)">Dry run</button>
                  <button class="danger" type="button" (click)="remove(row.id)">Delete</button>
                </td>
              </tr>
            }
          </tbody>
        </table>
      }
      @if (testResult()) {
        <pre>{{ testResult() }}</pre>
      }
    </section>

    <section class="panel stack">
      <h2>{{ editing() ? 'Update connection' : 'Create connection' }}</h2>
      <label>Id <input [(ngModel)]="form.id" name="id" [disabled]="editing()" /></label>
      <label>Name <input [(ngModel)]="form.name" name="name" /></label>
      <label>Kind
        <select [(ngModel)]="form.kind" name="kind">
          @for (kind of kinds; track kind) {
            <option [value]="kind">{{ kind }}</option>
          }
        </select>
      </label>
      <label>Config JSON <textarea [(ngModel)]="form.config" name="config"></textarea></label>
      <div class="row">
        <button type="button" (click)="save()">{{ editing() ? 'Save changes' : 'Create connection' }}</button>
        <button class="secondary" type="button" (click)="testDraft()">Test config</button>
        <button class="secondary" type="button" (click)="dryRunDraft()">Dry run config</button>
        @if (editing()) {
          <button class="secondary" type="button" (click)="reset()">Cancel</button>
        }
      </div>
    </section>
  `,
})
export class ConnectionsPage implements OnInit {
  private readonly api = inject(ApiService);
  readonly kinds = ['rest', 'mysql', 'sqlserver', 'snowflake', 'oracle', 'h2', 'script', 'ad', 'file', 'sftp', 'storage'];
  readonly rows = signal<ConnectionRow[]>([]);
  readonly loading = signal(true);
  readonly editing = signal(false);
  readonly testResult = signal('');
  form = { id: '', name: '', kind: 'rest', config: '{\n  "baseUrl": "http://127.0.0.1:43147",\n  "auth": { "type": "none" }\n}' };

  ngOnInit(): void {
    this.reload();
  }

  edit(row: ConnectionRow): void {
    this.editing.set(true);
    this.form = {
      id: row.id,
      name: row.name,
      kind: row.kind,
      config: JSON.stringify(row.config, null, 2),
    };
  }

  reset(): void {
    this.editing.set(false);
    this.form = { id: '', name: '', kind: 'rest', config: '{\n  "baseUrl": "http://127.0.0.1:43147",\n  "auth": { "type": "none" }\n}' };
  }

  save(): void {
    const body = {
      id: this.form.id,
      name: this.form.name,
      kind: this.form.kind,
      config: JSON.parse(this.form.config),
    };
    const request = this.editing()
      ? this.api.put(`/api/connections/${this.form.id}`, body)
      : this.api.post('/api/connections', body);
    request.subscribe({ next: () => { this.reset(); this.reload(); } });
  }

  test(id: string): void {
    this.api.post(`/api/connections/${id}/test`, {}).subscribe({
      next: (result) => this.testResult.set(JSON.stringify(result, null, 2)),
      error: () => this.testResult.set(this.api.lastError()),
    });
  }

  dryRun(id: string): void {
    this.api.post(`/api/connections/${id}/dry-run`, {}).subscribe({
      next: (result) => this.testResult.set(JSON.stringify(result, null, 2)),
      error: () => this.testResult.set(this.api.lastError()),
    });
  }

  testDraft(): void {
    this.api.post('/api/connections/test', this.draft()).subscribe({
      next: (result) => this.testResult.set(JSON.stringify(result, null, 2)),
      error: () => this.testResult.set(this.api.lastError()),
    });
  }

  dryRunDraft(): void {
    this.api.post('/api/connections/dry-run', this.draft()).subscribe({
      next: (result) => this.testResult.set(JSON.stringify(result, null, 2)),
      error: () => this.testResult.set(this.api.lastError()),
    });
  }

  private draft(): unknown {
    return {
      id: this.form.id,
      name: this.form.name,
      kind: this.form.kind,
      config: JSON.parse(this.form.config),
    };
  }

  remove(id: string): void {
    this.api.delete(`/api/connections/${id}`).subscribe({ next: () => this.reload() });
  }

  private reload(): void {
    this.loading.set(true);
    this.api.get<ConnectionRow[]>('/api/connections').subscribe({
      next: (rows) => {
        this.rows.set(rows);
        this.loading.set(false);
      },
      error: () => this.loading.set(false),
    });
  }
}
