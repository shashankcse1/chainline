import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ApiService } from '../api.service';

interface ScriptRow {
  id: string;
  name: string;
  runtime: string;
  source: string;
  timeoutMs?: number | null;
}

@Component({
  imports: [FormsModule],
  template: `
    <section class="panel">
      <h2>Scripts</h2>
      @if (loading()) {
        <p class="muted">Loading scripts.</p>
      } @else if (rows().length === 0) {
        <p class="muted">No scripts are saved yet.</p>
      } @else {
        <table>
          <thead><tr><th>Id</th><th>Name</th><th>Runtime</th><th></th></tr></thead>
          <tbody>
            @for (row of rows(); track row.id) {
              <tr>
                <td data-label="Id">{{ row.id }}</td>
                <td data-label="Name">{{ row.name }}</td>
                <td data-label="Runtime">{{ row.runtime }}</td>
                <td class="row" data-label="Actions">
                  <button class="secondary" type="button" (click)="edit(row)">Edit</button>
                  <button class="danger" type="button" (click)="remove(row.id)">Delete</button>
                </td>
              </tr>
            }
          </tbody>
        </table>
      }
    </section>

    <section class="panel stack">
      <h2>{{ editing() ? 'Update script' : 'Create script' }}</h2>
      <label>Id <input [(ngModel)]="form.id" name="id" [disabled]="editing()" /></label>
      <label>Name <input [(ngModel)]="form.name" name="name" /></label>
      <label>Runtime
        <select [(ngModel)]="form.runtime" name="runtime">
          <option value="bash">bash</option>
          <option value="powershell">powershell</option>
        </select>
      </label>
      <label>Source <textarea [(ngModel)]="form.source" name="source"></textarea></label>
      <div class="row">
        <button type="button" (click)="save()">{{ editing() ? 'Save changes' : 'Create script' }}</button>
        @if (editing()) {
          <button class="secondary" type="button" (click)="reset()">Cancel</button>
        }
      </div>
    </section>
  `,
})
export class ScriptsPage implements OnInit {
  private readonly api = inject(ApiService);
  readonly rows = signal<ScriptRow[]>([]);
  readonly loading = signal(true);
  readonly editing = signal(false);
  form = { id: '', name: '', runtime: 'bash', source: 'echo \'{"ok":true}\'' };

  ngOnInit(): void {
    this.reload();
  }

  edit(row: ScriptRow): void {
    this.editing.set(true);
    this.form = { id: row.id, name: row.name, runtime: row.runtime, source: row.source };
  }

  reset(): void {
    this.editing.set(false);
    this.form = { id: '', name: '', runtime: 'bash', source: 'echo \'{"ok":true}\'' };
  }

  save(): void {
    const request = this.editing()
      ? this.api.put(`/api/scripts/${this.form.id}`, this.form)
      : this.api.post('/api/scripts', this.form);
    request.subscribe({ next: () => { this.reset(); this.reload(); } });
  }

  remove(id: string): void {
    this.api.delete(`/api/scripts/${id}`).subscribe({ next: () => this.reload() });
  }

  private reload(): void {
    this.loading.set(true);
    this.api.get<ScriptRow[]>('/api/scripts').subscribe({
      next: (rows) => {
        this.rows.set(rows);
        this.loading.set(false);
      },
      error: () => this.loading.set(false),
    });
  }
}
